package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.model.BrowserPolicy
import dev.schrammel.protego_parentis.rules.DnsProfile
import dev.schrammel.protego_parentis.rules.WebFilterStore
import dev.schrammel.protego_parentis.rules.isPlausibleHost
import dev.schrammel.protego_parentis.sync.PolicyReplication
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.ui.rules.LocalPolicyRuleStore
import dev.schrammel.protego_parentis.ui.rules.RuleScope
import dev.schrammel.protego_parentis.ui.rules.RuleTargets

/**
 * Web filtering (WF-1, WF-2).
 *
 * Two mechanisms with very different reach, presented separately because
 * conflating them would over-promise. Pointing the device at a filtering resolver
 * covers every app including WebViews and costs nothing in battery, but only
 * blocks whole domains. Browser policy is finer but reaches exactly one browser,
 * and the screen says so.
 *
 * Neither touches what happens *inside* an app: a filtered resolver does nothing
 * about a video recommended in a feed, and the copy here does not pretend
 * otherwise. Over-promising on filtering is how a family stops checking.
 */
class WebFilterActivity : ParentGatedActivity() {
    /**
     * Rule editing is a run of small changes: one PIN, then the whole visit.
     */
    override val keepsSessionPinned: Boolean = true


    private lateinit var store: WebFilterStore
    private lateinit var policyRules: LocalPolicyRuleStore
    private lateinit var policyReplica: PolicyReplication
    private lateinit var target: RuleScope
    private lateinit var column: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = RuleTargets.resolve(this) ?: return finish()
        store = AppRegistry.childStores.webFilter
        policyRules = LocalPolicyRuleStore(this)
        policyReplica = PolicyReplication(this)
        column = contentColumn()
        showColumn(column)
    }

    override fun onGatedContentVisible() {
        if (::column.isInitialized) render()
    }

    /**
     * What the web filter *is* is fine to read without the PIN; what it points
     * at is the parent's call. A read-only visit gets the summary, not the
     * controls — same shape as the backend screen.
     */
    override fun supportsReadOnly() = true

    override fun onGatedContentHidden() {
        column.removeAllViews()
    }

    private fun currentView(): Triple<DnsProfile, String, BrowserPolicy> {
        if (target.isOwnDevice) return Triple(store.profile, store.customHost, store.browserPolicy)
        val snap = policyReplica.read(target.childId)
        if (snap == null) return Triple(store.profile, store.customHost, store.browserPolicy)
        val profile = runCatching { DnsProfile.valueOf(snap.webFilterProfile) }.getOrDefault(DnsProfile.OFF)
        val browser = BrowserPolicy(
            forceSafeSearch = snap.webFilterSafeSearch,
            restrictYouTube = snap.webFilterYoutube,
            blockIncognito = snap.webFilterIncognito,
            blockedUrls = snap.webFilterBlockedUrls.toList(),
            allowedUrls = snap.webFilterAllowedUrls.toList(),
            suspendUnmanagedBrowsers = snap.webFilterSuspendBrowsers,
        )
        return Triple(profile, snap.webFilterCustomHost, browser)
    }

    private fun render() {
        column.removeAllViews()
        column.addView(screenTitle(getString(R.string.web_title)))
        if (!target.isOwnDevice) {
            val name = RosterStore(this).children().firstOrNull { it.id == target.childId }?.name
                ?: target.childId.value
            column.addView(captionText(getString(R.string.rules_editing_whose, name)))
        }
        column.addView(bodyText(getString(R.string.web_intro)))
        if (!canEdit) {
            column.addView(readOnlyBanner { requestUnlock { onGatedContentVisible() } })
            val viewState = currentView()
            val currentBrowser = viewState.third
            column.addView(
                card {
                    addView(statRow(getString(R.string.web_dns_header), viewState.first.name))
                    addView(
                        statRow(
                            getString(R.string.web_browser_header),
                            getString(
                                R.string.web_browser_summary,
                                currentBrowser.blockedUrls.size,
                                currentBrowser.allowedUrls.size,
                                if (currentBrowser.suspendUnmanagedBrowsers) {
                                    getString(R.string.rules_state_on)
                                } else {
                                    getString(R.string.rules_state_off)
                                },
                            ),
                        ),
                    )
                },
            )
            return
        }

        column.addView(sectionHeader(getString(R.string.web_dns_header)))
        column.addView(
            card {
                addView(captionText(getString(R.string.web_dns_hint)))
                addView(profiles())
            },
        )

        column.addView(sectionHeader(getString(R.string.web_browser_header)))
        column.addView(
            card {
                addView(captionText(getString(R.string.web_browser_hint)))
                addView(browserSwitches())
            },
        )

        column.addView(captionText(getString(R.string.web_limits_note)))
    }

    private fun profiles(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL

        val viewState = currentView()
        val custom = EditText(this@WebFilterActivity).apply {
            hint = getString(R.string.web_dns_custom_hint)
            setText(viewState.second)
        }

        val group = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            DnsProfile.entries.forEachIndexed { index, profile ->
                addView(
                    RadioButton(context).apply {
                        id = index + 1
                        setText(labelFor(profile))
                        isChecked = viewState.first == profile
                    },
                )
            }
        }
        addView(group)
        addView(captionText(getString(R.string.web_dns_custom_label)))
        addView(custom)

        addView(
            Button(context).apply {
                setText(R.string.web_dns_save)
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    topMargin = dimen(R.dimen.space_sm)
                }
                setOnClickListener {
                    val chosen = DnsProfile.entries[group.checkedRadioButtonId - 1]
                    saveDns(chosen, custom.text.toString())
                }
            },
        )
    }

    private fun saveDns(profile: DnsProfile, host: String) {
        if (profile == DnsProfile.CUSTOM && !isPlausibleHost(host)) {
            toast(R.string.web_dns_bad_host, Toast.LENGTH_LONG)
            return
        }

        if (target.isOwnDevice) {
            // Local child edit: one atomic LocalPolicyStore transaction bumps
            // KEY_VERSION and kicks enforcement once, then pushes ops to replica
            // immediately so a pull cannot clobber it (#519, #474).
            val base = policyRules.read()
            policyRules.write(
                base.copy(webFilterProfile = profile.name, webFilterCustomHost = host),
            )
            Audit.record(
                context = this,
                actor = AuditActor.PARENT,
                action = AuditAction.WEB_FILTER_CHANGED,
                after = profile.name,
            )
            toast(R.string.web_dns_saved)
        } else {
            val ok = policyReplica.patchWebFilter(
                childId = target.childId,
                profile = profile,
                customHost = host,
            )
            if (!ok) {
                toast(R.string.app_limits_save_failed, Toast.LENGTH_LONG)
                return
            }
            SyncGraph.get(this).publishPendingOps()
            Audit.record(
                context = this,
                actor = AuditActor.PARENT,
                action = AuditAction.WEB_FILTER_CHANGED,
                after = profile.name,
            )
            toast(R.string.context_save_sent_remote)
        }
        render()
    }

    private fun browserSwitches(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val policy = currentView().third

        fun commit(labelRes: Int, value: Boolean, apply: (BrowserPolicy, Boolean) -> BrowserPolicy) {
            val ok: Boolean
            if (target.isOwnDevice) {
                val base = policyRules.read()
                val updated = apply(policy, value)
                policyRules.write(
                    base.copy(
                        webFilterSafeSearch = updated.forceSafeSearch,
                        webFilterYoutube = updated.restrictYouTube,
                        webFilterIncognito = updated.blockIncognito,
                        webFilterSuspendBrowsers = updated.suspendUnmanagedBrowsers,
                    ),
                )
                ok = true
            } else {
                ok = when (labelRes) {
                    R.string.web_safe_search -> policyReplica.patchWebFilter(target.childId, safeSearch = value)
                    R.string.web_youtube -> policyReplica.patchWebFilter(target.childId, youtube = value)
                    R.string.web_incognito -> policyReplica.patchWebFilter(target.childId, incognito = value)
                    else -> policyReplica.patchWebFilter(target.childId, suspendBrowsers = value)
                }
            }
            if (!ok) {
                toast(R.string.app_limits_save_failed, Toast.LENGTH_LONG)
                render()
                return
            }
            if (!target.isOwnDevice) SyncGraph.get(this@WebFilterActivity).publishPendingOps()
            Audit.record(
                context = this@WebFilterActivity,
                actor = AuditActor.PARENT,
                action = AuditAction.BROWSER_POLICY_CHANGED,
                subject = getString(labelRes),
                after = Audit.flag(value),
            )
            if (!target.isOwnDevice) toast(R.string.context_save_sent_remote)
        }

        fun switch(labelRes: Int, checked: Boolean, apply: (BrowserPolicy, Boolean) -> BrowserPolicy) {
            addView(
                CheckBox(context).apply {
                    setText(labelRes)
                    isChecked = checked
                    setOnCheckedChangeListener { _, value -> commit(labelRes, value, apply) }
                },
            )
        }

        /**
         * As [switch], but checking it on suspends every unmanaged browser on
         * the phone the instant it's checked — a real, visible, disruptive
         * change, the same kind of stakes [FamilyDevicesActivity] already
         * gates behind a restated-fact confirmation before approving a
         * device. Unchecking needs no confirmation: nothing is lost by
         * turning suspension back off.
         */
        fun confirmedSwitch(labelRes: Int, checked: Boolean, apply: (BrowserPolicy, Boolean) -> BrowserPolicy) {
            addView(
                CheckBox(context).apply {
                    setText(labelRes)
                    isChecked = checked
                    var reverting = false
                    setOnCheckedChangeListener { box, value ->
                        if (reverting) {
                            reverting = false
                            return@setOnCheckedChangeListener
                        }
                        if (!value) {
                            commit(labelRes, false, apply)
                            return@setOnCheckedChangeListener
                        }
                        reverting = true
                        box.isChecked = false
                        confirmDialog(
                            R.string.web_suspend_browsers,
                            R.string.web_suspend_browsers_confirm,
                            R.string.web_suspend_browsers,
                        ) {
                            reverting = true
                            box.isChecked = true
                            commit(labelRes, true, apply)
                        }
                    }
                },
            )
        }

        switch(R.string.web_safe_search, policy.forceSafeSearch) { p, v -> p.copy(forceSafeSearch = v) }
        switch(R.string.web_youtube, policy.restrictYouTube) { p, v -> p.copy(restrictYouTube = v) }
        switch(R.string.web_incognito, policy.blockIncognito) { p, v -> p.copy(blockIncognito = v) }
        confirmedSwitch(R.string.web_suspend_browsers, policy.suspendUnmanagedBrowsers) { p, v -> p.copy(suspendUnmanagedBrowsers = v) }
        addView(captionText(getString(R.string.web_suspend_browsers_hint)))
    }

    private fun labelFor(profile: DnsProfile): Int = when (profile) {
        DnsProfile.OFF -> R.string.web_dns_off
        DnsProfile.MALWARE -> R.string.web_dns_malware
        DnsProfile.ADULT -> R.string.web_dns_adult
        DnsProfile.STRICT -> R.string.web_dns_strict
        DnsProfile.CUSTOM -> R.string.web_dns_custom
    }

    companion object {
        fun intent(context: Context, childId: dev.schrammel.protego_parentis.sync.core.DeviceId? = null) =
            RuleTargets.putExtra(Intent(context, WebFilterActivity::class.java), childId)
    }
}
