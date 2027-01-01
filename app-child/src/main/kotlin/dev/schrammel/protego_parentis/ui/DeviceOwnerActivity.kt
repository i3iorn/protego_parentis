package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.ProvisioningDisclosure
import dev.schrammel.protego_parentis.dpc.AndroidDevicePolicyPort

/**
 * First-time setup's device-owner step, for the phone being limited.
 *
 * Device owner is what turns this app from a watchdog into an enforcer: without
 * it, `DevicePolicyPort`'s whole surface — suspending apps, blocking uninstall,
 * lockdown — refuses to run and the app can only ask nicely. Every mechanism on
 * the managed phone assumes it, so setup walks the person configuring the phone
 * through granting it rather than leaving them to discover the gap after the
 * first rule quietly does nothing.
 *
 * Android does not let an app appoint itself device owner — the grant must come
 * from outside the app, over adb — so this screen cannot do the granting. What
 * it can do is everything else: say plainly whether the phone has it yet, show
 * the exact command with a copy button, warn that it must happen before a
 * Google account is added, and re-check on a tap. The step is skippable: a
 * phone set up without it still works as a family member, it just cannot
 * enforce, and the banner says so every time this screen is revisited.
 */
open class DeviceOwnerActivity : DementorActivity() {

    private var onboarding = false

    /**
     * The compliance disclosure, shown on the adb onboarding path too — the
     * QR provisioning flow opens ComplianceActivity automatically, but adb
     * onboarding goes RoleSetup → DeviceOwner → JoinFamily and used to skip
     * the monitored person's acknowledgement entirely. The activity is reached
     * by class name through the root-package helper so `ui` does not import
     * `setup` (which would form a second package cycle).
     */
    private val compliance = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) proceedToJoin()
    }

    /**
     * Overridable so a Robolectric test can place the phone on either side of
     * the gate — the real `DevicePolicyManager` in an emulator environment
     * always answers no.
     */
    protected open fun isDeviceOwner(): Boolean = AndroidDevicePolicyPort(this).isDeviceOwner()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onboarding = intent.getBooleanExtra(EXTRA_ONBOARDING, false)
        render()
    }

    private fun render() {
        val column = contentColumn()
        if (onboarding) column.addView(stepIndicator(OWNER_STEP))

        val owner = isDeviceOwner()
        column.addView(screenTitle(getString(R.string.owner_title)))
        column.addView(
            infoBanner(
                if (owner) getString(R.string.owner_status_yes) else getString(R.string.owner_status_no),
                ok = owner,
            ),
        )

        if (!owner) {
            column.addView(bodyText(getString(R.string.owner_why)))
            column.addView(bodyText(getString(R.string.owner_how)))
            column.addView(commandLine())
            column.addView(captionText(getString(R.string.owner_recheck_hint)))
            column.addView(
                Button(this).apply {
                    setText(R.string.owner_recheck)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dimen(R.dimen.space_sm) }
                    setOnClickListener { render() }
                },
            )
        }

        column.addView(
            Button(this).apply {
                setText(R.string.owner_continue)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dimen(R.dimen.space_sm) }
                setOnClickListener { continueSetup() }
            },
        )
        column.addView(captionText(getString(R.string.owner_later)))
        showColumn(column)
    }

    /** The exact grant command, selectable and copyable — nobody types this. */
    private fun commandLine(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        addView(
            TextView(this@DeviceOwnerActivity).apply {
                text = adbCommand()
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                val pad = dimen(R.dimen.screen_padding)
                setPadding(pad, pad, pad, pad)
            },
        )
        addView(
            Button(this@DeviceOwnerActivity).apply {
                setText(R.string.owner_copy)
                setOnClickListener {
                    val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as? android.content.ClipboardManager
                    clipboard?.setPrimaryClip(
                        android.content.ClipData.newPlainText(
                            getString(R.string.owner_title),
                            adbCommand(),
                        ),
                    )
                    toast(getString(R.string.owner_copied))
                }
            },
        )
    }

    private fun continueSetup() {
        if (onboarding && ProvisioningDisclosure.acknowledgedAt(this) == null) {
            compliance.launch(ProvisioningDisclosure.complianceIntent(this))
            return
        }
        proceedToJoin()
    }

    private fun proceedToJoin() {
        startActivity(
            JoinFamilyActivity.intent(this, onboarding = onboarding)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }

    private fun adbCommand(): String =
        "adb shell dpm set-device-owner $packageName/.dpc.DementorDeviceAdminReceiver"

    companion object {
        private const val EXTRA_ONBOARDING = "onboarding"
        private const val OWNER_STEP = 3

        fun intent(context: Context, onboarding: Boolean = false): Intent =
            Intent(context, DeviceOwnerActivity::class.java)
                .putExtra(EXTRA_ONBOARDING, onboarding)
    }
}
