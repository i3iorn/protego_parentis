package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.security.DeviceRole
import dev.schrammel.protego_parentis.security.ParentSession
import dev.schrammel.protego_parentis.security.RoleStore

/**
 * Base class for every screen only a parent may see.
 *
 * Each gated screen checks the session itself rather than trusting whoever
 * launched it. Relying on the entry point alone left the recents list as a way
 * straight into an already-unlocked settings screen.
 *
 * Subclasses build their UI as normal and override [onParentAuthenticated] for
 * anything that must wait until the parent is confirmed.
 *
 * Every gated screen also carries an explicit **Lock** button, pinned in the
 * corner regardless of what the subclass draws underneath. The five-minute
 * session exists so a parent can move between several rules screens without
 * retyping the PIN, which is also exactly the situation where walking away
 * mid-errand leaves the phone unlocked for those five minutes with nothing to
 * say so. A tap here ends the session immediately rather than waiting it out.
 */
abstract class ParentGatedActivity : DementorActivity() {

    // Every gated screen is a sub-screen — reached by tapping a row on a
    // dashboard — so it always offers a visible way back, not just the gesture
    // bar (rules-UX phase F's navigation pass).
    override val showsBackButton: Boolean = true

    private var awaitingPin = false
    private var lockButton: View? = null

    /**
     * Whether an authenticated visit here keeps the session alive until this
     * screen closes, instead of expiring after five minutes — for rule
     * editing, where the work is a run of small changes and a PIN every
     * second one is friction with nothing on the other side of it.
     */
    protected open val keepsSessionPinned: Boolean = false

    /** Whether this instance is the one holding the pin open. */
    private var pinnedHere = false

    companion object {
        /** How many pinned screens are currently alive; the pin ends with the last one. */
        private var pinnedActivities = 0
    }

    /** Set only by [requestUnlock] — an explicit, screen-triggered ask rather than the automatic one. */
    private var pendingUnlock: (() -> Unit)? = null

    private val unlock = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        awaitingPin = false
        val explicit = pendingUnlock
        pendingUnlock = null
        if (result.resultCode == Activity.RESULT_OK) {
            ParentSession.unlock()
            showGatedContent()
            explicit?.invoke()
        } else if (explicit == null) {
            // Cancelled the automatic prompt: there is nothing here for a
            // non-parent to see. Cancelling an explicit requestUnlock is not
            // this branch — the screen was already showing something, read-only,
            // and stays exactly as it was.
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keeps rules and PIN entry out of the recents thumbnail and screenshots.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
    }

    /**
     * Wraps whatever a subclass sets as its content in a floating **Lock**
     * button, so every gated screen carries one without each subclass having to
     * remember to add it.
     */
    override fun setContentView(view: View) {
        val button = Button(this).apply {
            setText(R.string.session_lock)
            contentDescription = getString(R.string.session_lock_description)
            visibility = View.GONE
            setOnClickListener { lockAndGoHome() }
        }
        lockButton = button

        super.setContentView(
            FrameLayout(this).apply {
                layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
                addView(view, ViewGroup.LayoutParams(MATCH, MATCH))
                addView(
                    button,
                    FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply {
                        val margin = dimen(R.dimen.screen_padding)
                        setMargins(margin, margin, margin, margin)
                    },
                )
            },
        )
    }

    /** Ends the session right away and leaves nothing gated on screen behind it. */
    private fun lockAndGoHome() {
        ParentSession.lock()
        pinnedHere = false // prevent onDestroy from calling unpin() and re-unlocking
        val home = when (RoleStore(this).roleOrChild) {
            DeviceRole.CHILD -> Intent(this, HomeActivity::class.java)
            DeviceRole.PARENT -> ParentHomeActivity.intent(this)
        }
        startActivity(home.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    override fun onResume() {
        super.onResume()
        when {
            !requiresPin() || ParentSession.isUnlocked -> {
                if (requiresPin()) ParentSession.touch()
                showGatedContent()
            }

            awaitingPin -> Unit

            // Shows the screen's content unauthenticated rather than the PIN
            // prompt — the screen itself is responsible for checking [canEdit]
            // and offering [requestUnlock] rather than any write affordance.
            supportsReadOnly() -> onGatedContentVisible()

            else -> {
                hideGatedContent()
                awaitingPin = true
                unlock.launch(PinActivity.intent(this))
            }
        }
    }

    /**
     * Whether this particular visit needs the PIN at all.
     *
     * Unconditional for almost every gated screen — `true` by default. The one
     * exception ([JoinFamilyActivity]) has a state where there is nothing yet to
     * protect (a parent phone with no family configured), and demanding a PIN to
     * guard something that does not exist yet is a step for its own sake.
     */
    protected open fun requiresPin(): Boolean = true

    /**
     * Whether this screen may render before the PIN is entered — showing what
     * it governs but offering no way to change it — rather than the ordinary
     * all-or-nothing PIN-or-nothing gate.
     *
     * `false` by default: every screen that does not override this keeps its
     * exact current behaviour. #43 (M5) needs this for the rule screens, which
     * a managed phone must show read-only to whoever has not entered the PIN
     * rather than hide entirely — see the decision recorded on #43.
     */
    protected open fun supportsReadOnly(): Boolean = false

    /** Whether this visit may act on what it shows — the PIN has been entered, or none was ever required. */
    protected val canEdit: Boolean get() = !requiresPin() || ParentSession.isUnlocked

    /**
     * Explicit, screen-triggered unlock for a [supportsReadOnly] screen.
     * Never called from [onResume] — only from a screen's own "Unlock to
     * edit" affordance. Cancelling leaves the screen exactly as it was: read
     * only, not finished, since there was already something here for a
     * non-parent to see.
     */
    protected fun requestUnlock(onUnlocked: () -> Unit = {}) {
        pendingUnlock = onUnlocked
        awaitingPin = true
        unlock.launch(PinActivity.intent(this))
    }

    /** Called whenever the parent is confirmed, including after re-authenticating. */
    protected open fun onParentAuthenticated() = Unit

    /** Override to reveal the screen's content. */
    protected open fun onGatedContentVisible() = Unit

    /** Override to blank the screen while the parent is unverified. */
    protected open fun onGatedContentHidden() = Unit

    private fun showGatedContent() {
        onGatedContentVisible()
        onParentAuthenticated()
        if (keepsSessionPinned && ParentSession.isUnlocked && !pinnedHere) {
            ParentSession.pinForThisVisit()
            pinnedHere = true
            pinnedActivities++
        }
        // Nothing to lock on a screen requiresPin() left unguarded — there is no
        // session here to end early.
        lockButton?.visibility = if (requiresPin()) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        if (pinnedHere) {
            pinnedHere = false
            pinnedActivities--
            if (pinnedActivities <= 0) ParentSession.unpin()
        }
        super.onDestroy()
    }

    private fun hideGatedContent() {
        onGatedContentHidden()
        lockButton?.visibility = View.GONE
    }
}
