package dev.schrammel.protego_parentis

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import androidx.core.content.edit

/**
 * Cross-package access to the provisioning disclosure gate without making the
 * `ui` package depend on `setup` (which already imports `ui`, so that edge
 * would create a second package cycle — see PackageGraphTest).
 */
object ProvisioningDisclosure {

    private const val KEY_ACKNOWLEDGED_AT = "acknowledged_at"
    private const val COMPLIANCE_ACTIVITY = "dev.schrammel.protego_parentis.setup.ComplianceActivity"

    @SuppressLint("ApplySharedPref")
    fun markAcknowledged(context: Context, at: Long = System.currentTimeMillis()) {
        prefs(context).edit(commit = true) { putLong(KEY_ACKNOWLEDGED_AT, at) }
    }

    fun acknowledgedAt(context: Context): Long? =
        prefs(context).getLong(KEY_ACKNOWLEDGED_AT, 0L).takeIf { it > 0L }

    fun complianceIntent(context: Context): Intent =
        Intent().setClassName(context.packageName, COMPLIANCE_ACTIVITY)

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences("disclosure", Context.MODE_PRIVATE)
}
