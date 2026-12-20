package dev.schrammel.protego_parentis.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import java.util.concurrent.Executors

/**
 * Runs slow work off the main thread and delivers the result back on it.
 *
 * Reading preferences, walking the installed-app list and replaying usage events
 * are all fast enough to get away with on a developer's phone and slow enough to
 * freeze someone else's. Doing them during `onResume` was an ANR waiting for a
 * device with a few hundred apps on it.
 *
 * A plain executor rather than coroutines: this module has no coroutine
 * dependency, and what is needed here is one background thread and a way home.
 */
object Background {

    private const val TAG = "Background"

    /**
     * Single-threaded on purpose. The work queued here reads and writes the same
     * preference files, and running two of those at once would race.
     */
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dementor-background").apply { isDaemon = true }
    }

    private val workerDispatcher: (Runnable) -> Unit = { runnable -> worker.execute(runnable) }

    /**
     * How queued work is dispatched. Internal so a Robolectric test can swap
     * in a direct dispatcher and idle the main looper instead of polling with
     * Thread.sleep; production always uses [workerDispatcher].
     */
    internal var dispatcher: (Runnable) -> Unit = workerDispatcher

    internal fun useDirectDispatcherForTests() {
        dispatcher = { runnable -> runnable.run() }
    }

    internal fun restoreDispatcherForTests() {
        dispatcher = workerDispatcher
    }

    private val main = Handler(Looper.getMainLooper())

    /**
     * Computes [work] in the background and hands it to [onResult] on the main
     * thread — but only if [activity] is still alive. Delivering into a finished
     * activity is a crash at worst and a leak at best.
     */
    fun <T> load(
        activity: Activity,
        work: () -> T,
        onResult: (T) -> Unit,
        /**
         * Called on the main thread when [work] throws, so a screen that holds a
         * latch across [load] (a button that is disabled while checking) can
         * release it and tell the user what went wrong instead of being left
         * permanently unresponsive. Optional, and a no-op by default: the many
         * callers whose screens have no latch still just get the log line and
         * the diagnostic event.
         */
        onError: (Throwable) -> Unit = {},
    ) {
        dispatcher(Runnable {
            val result = runCatching(work)
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                result
                    .onSuccess(onResult)
                    // A failure used to end here in silence: the callback never
                    // ran, so the screen kept whatever it had — which on a first
                    // load is nothing at all. A blank screen with no message and
                    // no log line is the hardest kind of fault to be told about,
                    // because whoever is looking at it has nothing to report.
                    .onFailure { failure ->
                        onError(failure)
                        Log.w(TAG, "Background work failed", failure)
                        Diagnostics.record(activity, DiagnosticEvent.SCREEN_LOAD_FAILED)
                    }
            }
        })
    }
}
