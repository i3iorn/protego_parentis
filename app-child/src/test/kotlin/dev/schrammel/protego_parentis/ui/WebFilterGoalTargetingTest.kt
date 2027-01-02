package dev.schrammel.protego_parentis.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.content.edit
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.rules.DnsProfile
import dev.schrammel.protego_parentis.rules.GoalStore
import dev.schrammel.protego_parentis.rules.LocalPolicyStore
import dev.schrammel.protego_parentis.rules.WebFilterStore
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.LocalDeviceId
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.ReplicatedStateStore
import dev.schrammel.protego_parentis.sync.RosterStore
import dev.schrammel.protego_parentis.sync.SyncConfigStore
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class WebFilterGoalTargetingTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        cleanAll()
        RoleStore(context).choose(DeviceRole.PARENT)
        LocalDeviceId.useInTests("parent-device-519")
        ParentSession.unlock()
        val signer = object : dev.schrammel.protego_parentis.sync.core.Signer {
            override val publicKey: ByteArray = "pub".toByteArray()
            override fun sign(payload: ByteArray): ByteArray = byteArrayOf(1, 2, 3)
        }
        SyncGraph.useCoordinatorForTests(
            dev.schrammel.protego_parentis.sync.SyncCoordinator(context, signer),
        )
    }

    @After
    fun tearDown() {
        SyncGraph.useCoordinatorForTests(null)
        cleanAll()
        LocalDeviceId.useInTests(null)
        ParentSession.lock()
        RoleStore(context).choose(DeviceRole.CHILD)
    }

    private fun cleanAll() {
        RosterStore(context).forgetAll()
        ReplicatedStateStore(context).forgetAll()
        WebFilterStore(context).profile = DnsProfile.OFF
        WebFilterStore(context).customHost = ""
        context.getSharedPreferences("policy_replication", Context.MODE_PRIVATE).edit { clear() }
        context.getSharedPreferences(SyncConfigStore.FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    private fun enrolChild(id: String, name: String = "Kid") {
        RosterStore(context).enrol(Vouch(DeviceId(id), name, SyncRole.CHILD, "pk-$id"))
    }

    private fun childrenViews(root: View): List<View> {
        val out = mutableListOf<View>()
        fun walk(v: View) {
            out.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun findButton(root: View, label: String): Button? =
        childrenViews(root).filterIsInstance<Button>().firstOrNull { it.text.toString() == label }

    private fun findCheckBoxByText(root: View, label: String): CheckBox? =
        childrenViews(root).filterIsInstance<CheckBox>().firstOrNull { it.text.toString() == label }

    @Test
    fun `RulesEntry carries childId for WEB_FILTER and GOAL control intents`() {
        enrolChild("C519", "Maja")
        val wf = RulesEntry.controlIntentFor(context, HomeDestination.WEB_FILTER, DeviceId("C519"))
        assertEquals(WebFilterActivity::class.java.name, wf.component?.className)
        assertEquals("C519", wf.getStringExtra("ruleTargetChildId"))

        val goal = RulesEntry.controlIntentFor(context, HomeDestination.GOAL, DeviceId("C519"))
        assertEquals(GoalActivity::class.java.name, goal.component?.className)
        assertEquals("C519", goal.getStringExtra("ruleTargetChildId"))

        // launchControl with one child also passes childId:
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        RulesEntry.launchControl(activity, HomeDestination.WEB_FILTER)
        assertEquals("C519", shadowOf(activity).nextStartedActivity.getStringExtra("ruleTargetChildId"))
        RulesEntry.launchControl(activity, HomeDestination.GOAL)
        assertEquals("C519", shadowOf(activity).nextStartedActivity.getStringExtra("ruleTargetChildId"))
    }

    @Test
    fun `parent remote web filter save writes child replica only and leaves parent local WebFilterStore unchanged`() {
        enrolChild("C519", "Maja")
        val localWfBefore = WebFilterStore(context).profile
        val localHostBefore = WebFilterStore(context).customHost

        val intent = RulesEntry.controlIntentFor(context, HomeDestination.WEB_FILTER, DeviceId("C519"))
        val activity = Robolectric.buildActivity(WebFilterActivity::class.java, intent).setup().get()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val root = activity.window.decorView
        val group = requireNotNull(childrenViews(root).filterIsInstance<RadioGroup>().firstOrNull())
        group.check(DnsProfile.ADULT.ordinal + 1)
        findButton(root, activity.getString(R.string.web_dns_save))!!.performClick()

        assertEquals(localWfBefore, WebFilterStore(context).profile)
        assertEquals(localHostBefore, WebFilterStore(context).customHost)
        val state = ReplicatedStateStore(context)
        assertEquals(DnsProfile.ADULT.name, state.value("policy/C519/webFilter/profile"))
        assertTrue(state.pending.any { it.path == "policy/C519/webFilter/profile" && it.value == DnsProfile.ADULT.name })
    }

    @Test
    fun `parent remote goal save queues goal replica ops and leaves parent local GoalStore unchanged`() {
        enrolChild("C519", "Maja")
        val localGoalBefore = GoalStore(context).load(LocalDate.now())

        val intent = RulesEntry.controlIntentFor(context, HomeDestination.GOAL, DeviceId("C519"))
        val activity = Robolectric.buildActivity(GoalActivity::class.java, intent).setup().get()
        val root = activity.window.decorView

        val box = requireNotNull(findCheckBoxByText(root, activity.getString(R.string.rules_goal_enable)))
        box.isChecked = true
        val prize = requireNotNull(childrenViews(root).filterIsInstance<EditText>().firstOrNull {
            it.hint.toString() == activity.getString(R.string.rules_goal_prize_hint)
        })
        prize.setText("Ice cream")
        findButton(root, activity.getString(R.string.rules_goal_save))!!.performClick()

        val localGoalAfter = GoalStore(context).load(LocalDate.now())
        assertEquals(localGoalBefore.prize, localGoalAfter.prize)
        assertEquals(localGoalBefore.enabled, localGoalAfter.enabled)

        val state = ReplicatedStateStore(context)
        assertEquals("true", state.value("policy/C519/goal/enabled"))
        assertEquals("Ice cream", state.value("policy/C519/goal/prize"))
        assertTrue(state.value("policy/C519/goal/maxMinutes")?.toIntOrNull()?.let { it > 0 } == true)
        // Never clobbered unrelated policy keys on child:
        assertTrue(
            state.entries.keys.filter { it.startsWith("policy/C519/") }.all { it.startsWith("policy/C519/goal/") },
        )
    }

    @Test
    fun `child local web filter and goal saves bump LocalPolicyStore version and queue replica ops immediately`() {
        RoleStore(context).choose(DeviceRole.CHILD)
        LocalDeviceId.useInTests("childSelf519")

        val policyStore = LocalPolicyStore(context)
        val versionBefore = policyStore.version

        val wfActivity = Robolectric.buildActivity(WebFilterActivity::class.java, WebFilterActivity.intent(context)).setup().get()
        val group = requireNotNull(childrenViews(wfActivity.window.decorView).filterIsInstance<RadioGroup>().firstOrNull())
        group.check(DnsProfile.STRICT.ordinal + 1)
        findButton(wfActivity.window.decorView, wfActivity.getString(R.string.web_dns_save))!!.performClick()

        assertTrue("version must bump on local DNS save", policyStore.version > versionBefore)
        assertEquals(DnsProfile.STRICT, WebFilterStore(context).profile)
        assertEquals("STRICT", ReplicatedStateStore(context).value("policy/childSelf519/webFilter/profile"))

        val vAfterWf = policyStore.version
        val goalActivity = Robolectric.buildActivity(GoalActivity::class.java, GoalActivity.intent(context)).setup().get()
        val gRoot = goalActivity.window.decorView
        findCheckBoxByText(gRoot, goalActivity.getString(R.string.rules_goal_enable))!!.isChecked = true
        childrenViews(gRoot).filterIsInstance<EditText>().first {
            it.hint.toString() == goalActivity.getString(R.string.rules_goal_prize_hint)
        }.setText("Cycling trip")
        findButton(gRoot, goalActivity.getString(R.string.rules_goal_save))!!.performClick()

        assertTrue("version must bump on local goal save", policyStore.version > vAfterWf)
        assertEquals("Cycling trip", ReplicatedStateStore(context).value("policy/childSelf519/goal/prize"))
        assertEquals("Cycling trip", GoalStore(context).load(LocalDate.now()).prize)
    }

    @Test
    fun `parent remote web filter save without identity is refused honestly and writes nothing`() {
        enrolChild("C519", "Maja")
        LocalDeviceId.useInTests(null) // invalidated/unavailable identity
        val intent = RulesEntry.controlIntentFor(context, HomeDestination.WEB_FILTER, DeviceId("C519"))
        val activity = Robolectric.buildActivity(WebFilterActivity::class.java, intent).setup().get()
        val root = activity.window.decorView
        val group = requireNotNull(childrenViews(root).filterIsInstance<RadioGroup>().firstOrNull())
        group.check(DnsProfile.ADULT.ordinal + 1)
        findButton(root, activity.getString(R.string.web_dns_save))!!.performClick()

        assertNull(ReplicatedStateStore(context).value("policy/C519/webFilter/profile"))
        assertFalse(ReplicatedStateStore(context).pending.any { it.path.startsWith("policy/C519/") })
        assertEquals(
            activity.getString(R.string.app_limits_save_failed),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),
        )
    }
}
