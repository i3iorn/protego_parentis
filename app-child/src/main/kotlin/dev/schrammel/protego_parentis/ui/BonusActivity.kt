package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.schrammel.protego_parentis.AppRegistry
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.audit.Audit
import dev.schrammel.protego_parentis.model.AuditAction
import dev.schrammel.protego_parentis.model.AuditActor
import dev.schrammel.protego_parentis.model.CategoryId
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.rules.GrantStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.TargetLabels
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.SyncCoordinator
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.sync.core.DeviceId
import java.time.Instant

/**
 * Granting extra time for today — one screen on either phone.
 *
 * The spec calls this the highest-frequency parent action in the whole
 * product, so it is deliberately two taps and nothing more. Bonus time
 * expires at the day boundary and never changes the underlying limit.
 *
 * What differs is only where the grant lands, and that follows from whose
 * phone this is:
 *
 * - On the managed phone the grant store is right here, so amounts apply
 *   immediately — device-wide and per category — behind the PIN, because
 *   whoever holds that phone must not be able to grant themselves time.
 * - On a parent's phone there is no budget to add to: the grant is a
 *   message addressed to one child (device-wide on that phone — a parent
 *   phone holds no copy of the child's installed apps or categories to
 *   offer a per-category choice between), and it arrives at the next poll,
 *   which is why the confirmation says "sent" rather than "granted". The
 *   address matters in a family with more than one managed phone: every
 *   one of them hears the family topic, so an unaddressed grant would land
 *   on all of them. No PIN either, for the same reason every
 *   [ParentRoleActivity] screen has none: the phone itself is already
 *   locked, and a second PIN in front of "approve 15 minutes" is friction
 *   with nothing on the other side of it. [requiresPin] carries exactly
 *   that split.
 *
 * These used to be two activities ([BonusTimeActivity] locally,
 * ParentBonusActivity remotely) with the same amount row built twice.
 */
class BonusActivity : ParentGatedActivity() {

    private lateinit var store: LocalPolicyStore
    private lateinit var grants: GrantStore
    private lateinit var sync: SyncCoordinator

    /** Whether this visit is on a parent's own phone — read once, lazily, for [requiresPin]. */
    private val isParentPhone: Boolean by lazy {
        RoleStore(this).roleOrChild == DeviceRole.PARENT
    }

    /**
     * On the managed phone a grant needs the PIN; on a parent's own phone it
     * does not — see the class comment for why the split is safe.
     */
    override fun requiresPin(): Boolean = !isParentPhone

    /**
     * Nothing here disables the tapped button — the row can hold several
     * amounts, and disabling only one still leaves the others tappable. A
     * short debounce catches the actual failure mode instead: none of these
     * buttons round-trips through a server that could reject a duplicate, so
     * a double-tap from a slow screen or a fast thumb becomes two real
     * grants, two audit entries, and double the minutes — silently, since
     * [GrantStore.add] has no reason to refuse a second grant that looks
     * exactly like a deliberate one. (On the parent's phone the same applies
     * to two identical sent messages.)
     *
     * A null means "no grant yet", not "granted at boot": both 0 and
     * [Long.MIN_VALUE] as the start value swallow the very first tap, because
     * `elapsedRealtime` starts near 0 (and `0 - Long.MIN_VALUE` even wraps
     * around) — so the first tap must bypass the comparison entirely.
     */
    private var lastGrantAt: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isParentPhone) {
            sync = SyncGraph.get(this)
            showColumn(remoteLayout())
        } else {
            store = AppRegistry.childStores.policy
            grants = AppRegistry.childStores.grants
            showColumn(localLayout())
        }
    }

    // ---------- on the managed phone: grants apply here, now ----------

    private fun localLayout(): LinearLayout {
        val content = contentColumn()

        content.addView(screenTitle(getString(R.string.bonus_title)))
        content.addView(
            TextView(this).apply {
                setText(R.string.bonus_hint)
                styleAs(R.style.TextAppearance_Dementor_Caption)
                setPadding(0, dimen(R.dimen.space_xxs), 0, dimen(R.dimen.space_sm))
            },
        )

        content.addView(subHeading(getString(R.string.bonus_device_header), R.style.TextAppearance_Dementor_Subtitle))
        content.addView(
            amountRow(TAG_DEVICE) { minutes -> grant(GrantTarget.Device, minutes) },
        )

        val categories = store.categories
        content.addView(subHeading(getString(R.string.bonus_category_header), R.style.TextAppearance_Dementor_Subtitle))
        if (categories.isEmpty()) {
            content.addView(captionText(getString(R.string.bonus_no_categories)))
        } else {
            categories.sortedBy { it.name.lowercase() }.forEach { category ->
                content.addView(
                    TextView(this).apply {
                        text = category.name
                        styleAs(R.style.TextAppearance_Dementor_ListItem)
                        setPadding(0, dimen(R.dimen.space_md), 0, dimen(R.dimen.space_hairline))
                    },
                )
                content.addView(
                    amountRow("$TAG_CATEGORY${category.id}") { minutes ->
                        grant(GrantTarget.Category(CategoryId(category.id)), minutes)
                    },
                )
            }
        }

        content.addView(
            Button(this).apply {
                setText(R.string.bonus_clear)
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
                    .apply { topMargin = dimen(R.dimen.space_lg) }
                setOnClickListener {
                    grants.clearAll()
                    AppRegistry.ruleMutationSink.rulesChanged()
                    toast(getString(R.string.bonus_cleared))
                }
            },
        )

        return content
    }

    private fun grant(target: GrantTarget, minutes: Int) {
        if (!debounced()) return

        grants.add(
            target = target,
            minutes = minutes,
            now = Instant.now(),
            zone = store.timeZone,
            dayBoundaryHour = store.dayBoundaryHour,
        )
        Audit.record(
            context = this,
            actor = AuditActor.PARENT,
            action = AuditAction.BONUS_GRANTED,
            subject = TargetLabels.describe(this, target),
            after = Audit.minutes(minutes),
        )
        // Apply immediately: the point of bonus time is that it unblocks now.
        AppRegistry.ruleMutationSink.rulesChanged()
        toast(resources.getQuantityString(R.plurals.bonus_granted, minutes, minutes))
    }

    // ---------- on a parent's phone: the grant is a sent message ----------

    private fun remoteLayout(): LinearLayout {
        val column = contentColumn()
        column.addView(screenTitle(getString(R.string.parent_bonus_title)))

        if (!sync.settings().isUsable) {
            column.addView(bodyText(getString(R.string.parent_not_connected_hint)))
            return column
        }

        column.addView(bodyText(getString(R.string.parent_bonus_body)))
        targetChild
            ?.let { id -> RosterStore(this).children().firstOrNull { it.id == id }?.name }
            ?.let { name -> column.addView(subtitleText(getString(R.string.parent_bonus_recipient, name))) }
        column.addView(amountRow(TAG_DEVICE) { minutes -> send(minutes) })
        column.addView(captionText(getString(R.string.parent_bonus_note)))
        return column
    }

    /**
     * Which child this visit is about: the picker choice when there was one,
     * else the family's only managed phone. Null only when the roster holds
     * no single answer, in which case the grant goes out unaddressed (the
     * legacy form every managed phone would apply).
     *
     * An explicit target is only honoured while that phone is still in the
     * roster — a child removed while the picker result was in flight must not
     * receive a grant.
     */
    internal val targetChild: DeviceId? by lazy {
        val children = RosterStore(this).children()
        val explicit = intent.getStringExtra(EXTRA_TARGET_CHILD)?.let(::DeviceId)
        if (explicit != null) {
            children.firstOrNull { it.id == explicit }?.id
        } else {
            children.singleOrNull()?.id
        }
    }

    private fun send(minutes: Int) {
        if (!debounced()) return

        val explicit = intent.getStringExtra(EXTRA_TARGET_CHILD)?.let(::DeviceId)
        val recipient = targetChild
        if (explicit != null && recipient == null) {
            toast(R.string.rules_target_gone)
            finish()
            return
        }
        sync.publishBonus(minutes, recipient) { outcome ->
            runOnUiThread {
                when (outcome) {
                    dev.schrammel.protego_parentis.sync.PublishOutcome.SENT -> {
                        Audit.record(
                            context = this,
                            actor = AuditActor.PARENT,
                            action = AuditAction.BONUS_GRANTED,
                            subject = recipient
                                ?.let { id -> RosterStore(this).children().firstOrNull { it.id == id }?.name }
                                ?: getString(R.string.requests_target_device),
                            after = Audit.minutes(minutes),
                        )
                        toast(resources.getQuantityString(R.plurals.parent_bonus_sent, minutes, minutes))
                        finish()
                    }

                    dev.schrammel.protego_parentis.sync.PublishOutcome.QUEUED ->
                        toast(R.string.sync_command_queued)

                    dev.schrammel.protego_parentis.sync.PublishOutcome.FAILED ->
                        toast(R.string.sync_command_not_sent)
                }
            }
        }
    }

    // ---------- shared ----------

    /** True if this tap is new; records it either way. See [lastGrantAt]. */
    private fun debounced(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val last = lastGrantAt
        lastGrantAt = now
        return last == null || now - last >= GRANT_DEBOUNCE_MS
    }

    private fun amountRow(targetTag: String, onPick: (Int) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
                .apply { topMargin = dimen(R.dimen.space_md) }
            bonusOptions().forEach { minutes ->
                addView(
                    Button(context).apply {
                        text = getString(R.string.bonus_add_minutes, minutes)
                        tag = "$targetTag:$minutes"
                        layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
                            .apply { marginEnd = dimen(R.dimen.space_xs) }
                        setOnClickListener { onPick(minutes) }
                    },
                )
            }
        }

    /** See `res/values/config.xml`. */
    private fun bonusOptions(): List<Int> =
        resources.getIntArray(R.array.bonus_minute_options).toList()

    companion object {
        /** The managed phone a parent picked this grant for; absent means "this phone" or "the only child". */
        internal const val EXTRA_TARGET_CHILD = "bonusTargetChild"

        /** Stable tags so tests address a grant row by its target, not construction order. */
        internal const val TAG_DEVICE = "bonus:device"
        internal const val TAG_CATEGORY = "bonus:category:"

        fun intent(context: Context, childId: DeviceId? = null) =
            Intent(context, BonusActivity::class.java).apply {
                childId?.let { putExtra(EXTRA_TARGET_CHILD, it.value) }
            }

        /** Comfortably longer than any accidental double-tap, short enough no real second tap ever waits on it. */
        private const val GRANT_DEBOUNCE_MS = 750L
    }
}
