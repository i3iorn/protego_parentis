package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.schrammel.protego_parentis.R
import dev.schrammel.protego_parentis.sync.SyncGraph
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.ui.rules.RuleScope
import dev.schrammel.protego_parentis.ui.rules.RuleTargets
import dev.schrammel.protego_parentis.ui.rules.appCatalog
import dev.schrammel.protego_parentis.usage.AppInfo

/**
 * Multi-select list of installed apps.
 *
 * Shared by "apps with no limit", category membership and rule targets, because
 * all three are the same question — pick some apps.
 *
 * Parent-gated even though it is only ever launched from screens that are already
 * gated. Relying on the caller was not enough: left on top of the task it could be
 * resumed straight from recents, and the result is delivered to the caller before
 * the caller re-checks the PIN, so a selection changed here would already have
 * been applied by the time anything asked who was holding the phone.
 */
class AppPickerActivity : ParentGatedActivity() {

    private val selected = linkedSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        selected.clear()
        selected += savedInstanceState?.getStringArrayList(EXTRA_SELECTED)
            ?: intent.getStringArrayListExtra(EXTRA_SELECTED).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()

        content = contentColumn()
        content.addView(screenTitle(title))
        content.addView(searchField(hint = getString(R.string.app_search_hint)) { query = it; renderRows() })
        content.addView(rows)
        content.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(
                    actionButton().apply {
                        setText(android.R.string.cancel)
                        setOnClickListener { cancelAndExit() }
                    },
                )
                doneButton = primaryActionButton().apply {
                    setText(android.R.string.ok)
                    isEnabled = authenticated
                    setOnClickListener {
                        if (!authenticated) return@setOnClickListener
                        setResult(
                            Activity.RESULT_OK,
                            Intent().putStringArrayListExtra(EXTRA_SELECTED, ArrayList(selected)),
                        )
                        this@AppPickerActivity.finish()
                    }
                }
                addView(doneButton)
            },
        )
        showColumn(content)

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancelAndExit()
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(EXTRA_SELECTED, ArrayList(selected))
    }

    private var doneButton: android.widget.Button? = null

    private fun cancelAndExit() {
        setResult(Activity.RESULT_CANCELED)
        super.finish()
    }

    override fun onGatedContentVisible() {
        authenticated = true
        doneButton?.isEnabled = true
        if (loaded) return
        loaded = true
        target = RuleTargets.resolve(this) ?: return finish()
        reloadCatalog()
    }

    /**
     * Loading every launchable app's label and icon is the slowest thing this
     * screen does, so the list arrives after the frame rather than blocking
     * it. Shared between the ordinary first load and [pollForFreshInventory],
     * which needs to know once a reload has actually landed rather than
     * firing it and guessing.
     */
    private fun reloadCatalog(onLoaded: () -> Unit = {}) {
        Background.load(
            this,
            { appCatalog(this, target).launchable() },
            onResult = { loadedApps ->
                apps = loadedApps
                renderRows()
                onLoaded()
            },
        )
    }

    /**
     * Rebuilds only the rows, never [selected].
     *
     * That distinction is the whole point. An app ticked and then filtered out of
     * view is still chosen; rebuilding the selection from whatever happens to be
     * on screen would quietly discard a parent's choices.
     */
    private fun renderRows() {
        rows.removeAllViews()
        if (apps.isEmpty() && !target.isOwnDevice) {
            rows.addView(requestAppListHint())
            return
        }
        val visible = AppSearch.filter(apps, query, { it.label }, { it.pkg.value })
        if (visible.isEmpty() && apps.isNotEmpty()) {
            rows.addView(noSearchResults())
            return
        }
        visible.forEach { app -> rows.addView(row(app.pkg.value, app.label, app.icon)) }
    }

    /**
     * The managed phone's *first* full list arrives only when asked for —
     * nothing on this screen requests it automatically, since a parent
     * opening a picker that already has a cached list should not re-trigger
     * a sync every time. Before #85, nothing anywhere ever asked either, so
     * a family that enrolled after this screen last ran a request saw a
     * permanently empty list with no way to explain or fix it.
     *
     * Once that first list exists, it no longer goes stale on its own: an
     * app the child installs afterwards arrives on its own, via the same
     * new-app notice [dev.schrammel.protego_parentis.ui.AppControlActivity]'s
     * "new arrivals" section shows — see [dev.schrammel.protego_parentis.sync.AppInventoryStore.upsert].
     */
    private fun requestAppListHint(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(bodyText(getString(R.string.app_picker_empty_remote_hint)))
        addView(
            actionButton().apply {
                setText(R.string.app_picker_request_list)
                setOnClickListener {
                    SyncGraph.get(this@AppPickerActivity).publishAppInventoryRequest()
                    toast(getString(R.string.app_picker_request_list_sent))
                    pollForFreshInventory()
                }
            },
        )
    }

    /**
     * Checks back for the answer to the request just sent, a few times over
     * the next minute.
     *
     * The reply arrives asynchronously over sync with nothing to call back
     * into this screen when it lands, and [onGatedContentVisible]'s [loaded]
     * guard means an ordinary resume would not pick it up either — without
     * this, a parent who tapped the button and sat on the screen watching it
     * saw exactly the same empty hint no matter how long they waited, with
     * the list only ever appearing if they happened to fully back out and
     * reopen this exact picker afterwards.
     */
    private fun pollForFreshInventory(attempt: Int = 0) {
        if (attempt >= MAX_INVENTORY_POLL_ATTEMPTS) return
        handler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            reloadCatalog {
                if (apps.isEmpty()) pollForFreshInventory(attempt + 1)
            }
        }, INVENTORY_POLL_INTERVAL_MILLIS)
    }

    private lateinit var content: LinearLayout
    private lateinit var target: RuleScope
    private val rows: LinearLayout by lazy {
        LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    }
    private var apps: List<AppInfo> = emptyList()
    private var query = ""
    private var loaded = false
    private var authenticated = false
    private val handler = Handler(Looper.getMainLooper())

    private fun row(
        pkg: String,
        label: String,
        icon: android.graphics.drawable.Drawable?,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dimen(R.dimen.space_xs), 0, dimen(R.dimen.space_xs))

        addView(
            ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dimen(R.dimen.row_icon), dimen(R.dimen.row_icon))
                    .apply { marginEnd = dimen(R.dimen.space_md) }
                setImageDrawable(icon)
                // Decorative: the label beside it already says the same thing.
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
        )
        addView(
            TextView(context).apply {
                text = label
                styleAs(R.style.TextAppearance_Dementor_ListItem)
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            },
        )
        addView(
            CheckBox(context).apply {
                isChecked = pkg in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected += pkg else selected -= pkg
                }
            },
        )

        setOnClickListener {
            // Tapping the row toggles too — the checkbox alone is a small target.
            (getChildAt(2) as CheckBox).toggle()
        }
    }

    // Deliberately no override of finish(): a plain finish()/Back must never
    // imply RESULT_OK. Only the explicit OK button sets RESULT_OK; Cancel, the
    // header chevron and system Back all deliver RESULT_CANCELED (#435).

    companion object {
        const val EXTRA_SELECTED = "selected"
        private const val EXTRA_TITLE = "title"

        /** How often [pollForFreshInventory] checks back after a request. */
        private const val INVENTORY_POLL_INTERVAL_MILLIS = 5_000L

        /** ~a minute of checking — long enough for realtime sync's usual case, not forever. */
        private const val MAX_INVENTORY_POLL_ATTEMPTS = 12

        fun intent(context: Context, title: String, selected: Collection<String>, childId: DeviceId? = null): Intent =
            RuleTargets.putExtra(
                Intent(context, AppPickerActivity::class.java)
                    .putExtra(EXTRA_TITLE, title)
                    .putStringArrayListExtra(EXTRA_SELECTED, ArrayList(selected)),
                childId,
            )

        fun resultFrom(data: Intent?): List<String> =
            data?.getStringArrayListExtra(EXTRA_SELECTED).orEmpty()
    }
}
