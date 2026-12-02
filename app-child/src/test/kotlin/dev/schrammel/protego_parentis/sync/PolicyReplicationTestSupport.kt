package dev.schrammel.protego_parentis.sync

/**
 * The fixed seed every replication test shuffles with.
 *
 * A run that fails only under one ordering is worth reproducing; a run that
 * uses a fresh seed each time is not. Kept here rather than copied into each
 * suite so the seed is the same wherever an ordering is exercised.
 */
internal fun seededRandom() = kotlin.random.Random(42)
