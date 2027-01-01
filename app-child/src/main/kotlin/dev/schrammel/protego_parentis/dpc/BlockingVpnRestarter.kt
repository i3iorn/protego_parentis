package dev.schrammel.protego_parentis.dpc

/**
 * Rebuilds the per-app blocking tunnel (WF-4) so it re-reads the blocked app
 * list.
 *
 * A seam, wired through [dev.schrammel.protego_parentis.AppRegistry], because
 * the tunnel service lives in `enforcement`, which already imports this
 * package; `dpc` importing it back would close a package cycle the package
 * graph test rejects.
 */
fun interface BlockingVpnRestarter {
    /** Returns false when the tunnel service could not be started again. */
    fun restart(): Boolean
}
