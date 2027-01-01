package dev.schrammel.protego_parentis.enforcement

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import dev.schrammel.protego_parentis.context.PlaceTransition
import dev.schrammel.protego_parentis.context.Position
import dev.schrammel.protego_parentis.context.PlaceWatcher
import dev.schrammel.protego_parentis.glucose.NightscoutStore
import dev.schrammel.protego_parentis.model.Condition
import dev.schrammel.protego_parentis.model.ContextRule
import dev.schrammel.protego_parentis.model.GlucoseReading
import dev.schrammel.protego_parentis.model.Heartbeat
import dev.schrammel.protego_parentis.model.PackageName
import dev.schrammel.protego_parentis.model.RuleEffect
import dev.schrammel.protego_parentis.model.RuleTarget
import dev.schrammel.protego_parentis.model.UsageSnapshot
import dev.schrammel.protego_parentis.policy.reconcile.DevicePolicyPort
import dev.schrammel.protego_parentis.policy.reconcile.SupportMessages
import dev.schrammel.protego_parentis.rules.AppReviewStore
import dev.schrammel.protego_parentis.rules.ContextRuleStore
import dev.schrammel.protego_parentis.rules.SosStore
import dev.schrammel.protego_parentis.sync.AppTime
import dev.schrammel.protego_parentis.usage.CollectedUsage
import dev.schrammel.protego_parentis.usage.InstalledApps
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * #308 step 3: the tick only starts a Nightscout refresh while an enabled rule
 * reads glucose, and EnforcementCoordinator copies the stored reading into the
 * DeviceContext the policy engine decides on.
 */
@RunWith(RobolectricTestRunner::class)
class GlucoseTickAndContextTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val contextRules: ContextRuleStore get() = ContextRuleStore(context)
    private val nightscout: NightscoutStore get() = NightscoutStore(context)

    @Before
    fun setUp() {
        grantUsageAccess()
        nightscout.clear()
        contextRules.rules.filter { it.id.startsWith(RULE_ID_PREFIX) }.forEach { contextRules.delete(it.id) }
    }

    @After
    fun tearDown() {
        nightscout.clear()
        contextRules.rules.filter { it.id.startsWith(RULE_ID_PREFIX) }.forEach { contextRules.delete(it.id) }
    }

    private fun grantUsageAccess() {
        val appOps = context.getSystemService(AppOpsManager::class.java)!!
        shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_ALLOWED,
        )
    }

    private fun glucoseRule(id: String, enabled: Boolean = true) = ContextRule(
        id = id,
        name = id,
        enabled = enabled,
        condition = Condition.GlucoseBelow(70),
        effect = RuleEffect.Block(),
        target = RuleTarget.Everything,
    )

    private fun nonGlucoseRule(id: String) = ContextRule(
        id = id,
        name = id,
        enabled = true,
        condition = Condition.Always,
        effect = RuleEffect.Block(),
        target = RuleTarget.Everything,
    )

    private fun coordinator(): EnforcementCoordinator {
        val port = Proxy.newProxyInstance(
            DevicePolicyPort::class.java.classLoader,
            arrayOf(DevicePolicyPort::class.java),
        ) { _, method, _ ->
            when {
                method.returnType == Boolean::class.javaPrimitiveType -> false
                method.returnType.name == "java.util.Set" -> LinkedHashSet<PackageName>()
                method.returnType == SupportMessages::class.java -> SupportMessages(null, null)
                else -> null
            }
        } as DevicePolicyPort

        return EnforcementCoordinator(
            context,
            port = port,
            readUsage = { policy, _ ->
                CollectedUsage(UsageSnapshot.empty(LocalDate.now()), null)
            },
        )
    }

    private fun tickWork(onGlucoseRefresh: () -> Unit): TickWork = TickWork(
        context = context,
        coordinator = coordinator(),
        sync = NoopSync,
        warnings = WarningNotifier(context),
        blocks = BlockNotifier(context),
        review = AppReviewStore(context),
        installedApps = InstalledApps(context),
        requestNotifier = RequestNotifier(context),
        sos = SosStore(context),
        places = PlaceWatcher(context),
        locator = java.util.concurrent.Executor { },
        onNotification = { },
        refreshGlucoseSource = { onGlucoseRefresh() },
    )

    @Test
    fun `the tick refreshes glucose while an enabled rule reads glucose`() {
        contextRules.upsert(glucoseRule("${RULE_ID_PREFIX}enabled", enabled = true))
        var refreshes = 0

        tickWork { refreshes++ }.run(Instant.now())

        assertTrue("an enabled glucose rule must trigger a refresh", refreshes >= 1)
    }

    @Test
    fun `the tick does not refresh glucose when no enabled rule reads it`() {
        contextRules.upsert(glucoseRule("${RULE_ID_PREFIX}disabled", enabled = false))
        contextRules.upsert(nonGlucoseRule("${RULE_ID_PREFIX}plain"))
        var refreshes = 0

        tickWork { refreshes++ }.run(Instant.now())

        assertTrue("neither a disabled glucose rule nor a non-glucose rule may refresh", refreshes == 0)
    }

    @Test
    fun `EnforcementCoordinator copies the stored glucose reading into DeviceContext and applies the rule`() {
        val rule = glucoseRule("${RULE_ID_PREFIX}low", enabled = true)
        contextRules.upsert(rule)
        val at = Instant.now()

        nightscout.latest = GlucoseReading(mgdl = 55, at = at)
        val lowSnapshot = coordinator().evaluate(at)
        assertNotNull(lowSnapshot)
        assertTrue(
            "a stored reading of 55 mg/dL must activate GlucoseBelow(70)",
            lowSnapshot!!.enforcement.activeContextRules.any { it.id == rule.id },
        )

        nightscout.latest = GlucoseReading(mgdl = 120, at = at)
        val normalSnapshot = coordinator().evaluate(at)
        assertNotNull(normalSnapshot)
        assertFalse(
            "a stored reading of 120 mg/dL must not activate GlucoseBelow(70)",
            normalSnapshot!!.enforcement.activeContextRules.any { it.id == rule.id },
        )
    }

    private object NoopSync : RealtimeSync {
        override fun connectRealtime() = Unit
        override fun publishStopping() = Unit
        override fun publishHeartbeat(heartbeat: Heartbeat, force: Boolean) = Unit
        override fun pollNow(minAgeMillis: Long, onFinished: (String) -> Unit) = Unit
        override fun announceSelf(force: Boolean) = Unit
        override fun publishAppInstalled(packageName: String, label: String) = Unit
        override fun publishDailySummary(
            usedMinutes: Int,
            allowedMinutes: Int,
            bonusMinutes: Int,
            remainingMinutes: Int,
            level: Int,
            topApps: List<AppTime>,
        ) = Unit
        override fun publishSosRaised() = Unit
        override fun publishLocation(position: Position, forEmergency: Boolean) = Unit
        override fun publishPlaceTransition(transition: PlaceTransition) = Unit
        override fun publishWebSummary(domains: List<Pair<String, Int>>, blocked: Int) = Unit
    }

    private companion object {
        const val RULE_ID_PREFIX = "test-glucose-308-"
    }
}
