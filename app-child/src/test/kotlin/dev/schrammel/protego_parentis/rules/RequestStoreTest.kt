package dev.schrammel.protego_parentis.rules

import android.content.Context
import dev.schrammel.protego_parentis.model.CategoryId
import dev.schrammel.protego_parentis.model.GrantTarget
import dev.schrammel.protego_parentis.model.Request
import dev.schrammel.protego_parentis.model.RequestId
import dev.schrammel.protego_parentis.model.RequestState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

/** Round-trip persistence of [Request.autoApprovedBy] — without it the standing-rule cap never binds. */
@RunWith(RobolectricTestRunner::class)
class RequestStoreTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val now = Instant.parse("2026-08-26T18:00:00Z")
    private val decidedAt = Instant.parse("2026-08-26T18:00:30Z")

    private fun approvedByRule(
        ruleId: String = "evenings",
        autoApprovedBy: String? = "evenings",
    ): Request {
        return Request(
            id = RequestId("r1"),
            target = GrantTarget.Device,
            amount = 15.minutes,
            reason = "homework",
            state = RequestState.APPROVED,
            createdAt = now,
            expiresAt = now.plusSeconds(7200),
            decidedAt = decidedAt,
            decidedBy = "auto:$ruleId",
            autoApprovedBy = autoApprovedBy,
        )
    }

    @Test
    fun `an auto-approved request keeps autoApprovedBy across save and all`() {
        val store = RequestStore(context)
        store.save(approvedByRule())

        val rows = store.all(now)
        assertEquals(1, rows.size)

        val saved = rows.first()
        assertNotNull(saved.decidedAt)
        assertEquals("evenings", saved.autoApprovedBy)
    }

    @Test
    fun `a person-approved request keeps a null autoApprovedBy across save and all`() {
        val store = RequestStore(context)
        store.save(
            Request(
                id = RequestId("r2"),
                target = GrantTarget.Category(CategoryId("games")),
                amount = 10.minutes,
                reason = "please",
                state = RequestState.APPROVED,
                createdAt = now,
                expiresAt = now.plusSeconds(7200),
                decidedAt = decidedAt,
                decidedBy = "parent",
                autoApprovedBy = null,
            ),
        )

        val saved = store.all(now).first()
        assertNull(saved.autoApprovedBy)
        assertEquals("parent", saved.decidedBy)
    }

    @Test
    fun `a pending request keeps null autoApprovedBy across save and all`() {
        val store = RequestStore(context)
        store.save(
            Request(
                id = RequestId("r3"),
                target = GrantTarget.Device,
                amount = 15.minutes,
                reason = "please",
                state = RequestState.PENDING,
                createdAt = now,
                expiresAt = now.plusSeconds(7200),
            ),
        )

        val saved = store.all(now).first()
        assertNull(saved.autoApprovedBy)
    }

    @Test
    fun `a malformed minutes overflow is skipped and sibling requests survive`() {
        val store = RequestStore(context)
        store.save(approvedByRule())
        val prefs = context.getSharedPreferences("requests", Context.MODE_PRIVATE)
        val rows = org.json.JSONArray(prefs.getString("requests", "[]"))
        val corrupt = org.json.JSONObject(rows.getJSONObject(0).toString())
            .put("minutes", 4_294_967_296L)
        rows.put(corrupt)
        prefs.edit().putString("requests", rows.toString()).commit()

        val decoded = store.all(now)
        assertEquals(1, decoded.size)
        assertEquals(RequestId("r1"), decoded.single().id)
    }
}
