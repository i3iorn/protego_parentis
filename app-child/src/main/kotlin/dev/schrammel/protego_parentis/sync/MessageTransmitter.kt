package dev.schrammel.protego_parentis.sync

import android.content.Context
import android.util.Log
import dev.schrammel.protego_parentis.diagnostics.DiagnosticEvent
import dev.schrammel.protego_parentis.diagnostics.Diagnostics
import dev.schrammel.protego_parentis.security.RoleStore
import dev.schrammel.protego_parentis.sync.core.MessageCrypto
import dev.schrammel.protego_parentis.sync.core.MessageFragments
import dev.schrammel.protego_parentis.sync.core.MessageSignatures
import dev.schrammel.protego_parentis.sync.core.Signer
import dev.schrammel.protego_parentis.sync.core.SyncCodec
import dev.schrammel.protego_parentis.sync.core.SyncMessage
import dev.schrammel.protego_parentis.sync.core.SyncMessageType
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.TransportResult
import dev.schrammel.protego_parentis.sync.core.deviceId
import dev.schrammel.protego_parentis.sync.core.publicKeyBase64
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Outcome observed by the caller of a one-shot publish.
 * - SENT: the relay confirmed 2xx and stored the body as a message (no attachment conversion).
 * - QUEUED: the first attempt failed transiently and the command was persisted to
 *   the durable outbox for bounded retry.
 * - FAILED: not delivered and not durably queued.
 */
enum class PublishOutcome { SENT, QUEUED, FAILED }

/**
 * How a message physically leaves the phone: sign, seal, fragment, send, and
 * record the outcome — split out from [SyncPublisher], which decides *what*
 * goes out (one method per message type, formatting fields).
 *
 * `onSent` is invoked at most once with the first outcome. Once QUEUED, delivery
 * retries continue silently in the background via [OneShotOutbox] until the
 * command's TTL expires. All retries re-send byte-identical ciphertext chunks
 * with the original message id, so receiver replay dedup makes retries safe.
 */
internal class MessageTransmitter(
    context: Context,
    private val config: SyncConfigStore,
    private val roles: RoleStore,
    private val signer: Signer,
    private val now: () -> Instant = { Instant.now() },
    private val outbox: OneShotOutbox = OneShotOutbox(context),
    private val scheduleRetry: (Long, () -> Unit) -> Unit = { delayMs, action ->
        RETRY_SCHEDULER.schedule(action, delayMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
    },
) {

    private val appContext = context.applicationContext
    private val health = SyncHealthCheck(appContext)

    internal fun syncRole(): SyncRole = roles.roleOrChild.toSyncRole()

    fun send(
        type: SyncMessageType,
        fields: Map<String, String>,
        id: String = UUID.randomUUID().toString(),
        onSent: (PublishOutcome) -> Unit = {},
    ) {
        val settings = config.load()
        val familyGen = config.familyGeneration()
        if (!settings.isUsable) {
            onSent(PublishOutcome.FAILED)
            return
        }

        SyncKeying.execute {
            // SYNC-61 defect B: leave()/join()/move() may have run between enqueue
            // and this task's turn on the executor. The settings captured above are
            // already stale, so re-check what the family is now and abort rather
            // than POST pre-leave traffic to the old family with the old key — and
            // never call onSent (which clears pending) for work that belongs to a
            // family this phone has left.
            val current = config.load()
            val currentGen = config.familyGeneration()
            if (current.topic != settings.topic ||
                current.passphrase != settings.passphrase ||
                currentGen != familyGen ||
                !current.isUsable
            ) {
                onSent(PublishOutcome.FAILED)
                return@execute
            }

            val key = SyncKeying.keyFor(current)
            if (key == null) {
                Diagnostics.record(appContext, DiagnosticEvent.SYNC_KEY_UNAVAILABLE)
                onSent(PublishOutcome.FAILED)
                return@execute
            }

            val createdAt = now()
            val signed = runCatching {
                val message = SyncMessage(
                    id = id,
                    type = type,
                    sender = signer.deviceId.value,
                    sentAt = createdAt,
                    fields = fields,
                    senderKey = signer.publicKeyBase64,
                    senderRole = syncRole(),
                    senderName = current.deviceName,
                )
                MessageSignatures.sign(signer, SyncCodec.encode(message))
            }.getOrElse {
                Log.w(TAG, "Could not sign; nothing published", it)
                Diagnostics.record(appContext, DiagnosticEvent.SYNC_PUBLISH_FAILED)
                health.record(SyncHealthCheck.Stage.PUBLISH, success = false)
                onSent(PublishOutcome.FAILED)
                return@execute
            }

            val sealed = MessageCrypto.seal(key, signed)
            val transport = Transports.of(current)
            val chunks = MessageFragments.split(id, sealed, transport.maxEnvelopeChars)

            // Honour an existing rate-limit window without touching the relay.
            val limitedUntil = config.rateLimitedUntil(createdAt)
            if (limitedUntil != null) {
                val queued = enqueueOutboxIfEligible(
                    id = id,
                    type = type,
                    chunks = chunks,
                    createdAtMs = createdAt.toEpochMilli(),
                    nextAttemptMs = maxOf(limitedUntil.toEpochMilli(), createdAt.plusSeconds(5).toEpochMilli()),
                    attempts = 1,
                )
                onSent(if (queued) PublishOutcome.QUEUED else PublishOutcome.FAILED)
                return@execute
            }

            // One failure stops the remaining chunks of this attempt (never upload
            // tail chunks of a group whose head failed). Retry re-sends ALL chunks
            // of the same group id so FragmentAssembler can complete the group.
            var sent: TransportResult<Unit> = TransportResult.Ok(Unit)
            for (chunk in chunks) {
                sent = transport.publish(chunk)
                if (sent is TransportResult.Failed) break
            }

            if (sent is TransportResult.Ok) {
                config.clearRateLimit()
                outbox.remove(id)
                health.record(SyncHealthCheck.Stage.PUBLISH, success = true)
                Diagnostics.record(
                    appContext,
                    DiagnosticEvent.SYNC_PUBLISHED,
                    buildMap {
                        put("type", type.ordinal.toLong())
                        if (chunks.size > 1) put("chunks", chunks.size.toLong())
                    },
                )
                onSent(PublishOutcome.SENT)
            } else {
                val failure = sent as TransportResult.Failed
                health.record(SyncHealthCheck.Stage.PUBLISH, success = false)
                Diagnostics.record(
                    appContext,
                    DiagnosticEvent.SYNC_PUBLISH_FAILED,
                    buildMap {
                        put("type", type.ordinal.toLong())
                        if (chunks.size > 1) put("chunks", chunks.size.toLong())
                        put("kind", failure.kind.ordinal.toLong())
                        failure.httpStatus?.let { put("httpStatus", it.toLong()) }
                    },
                )
                if (failure.httpStatus == 429) {
                    config.recordRateLimit(failure.retryAfterSeconds, now())
                }
                val queued = if (isRetryable(failure)) {
                    val backoffMs = backoffDelayMs(1, failure.retryAfterSeconds)
                    val limitedNext = config.rateLimitedUntil(now())?.toEpochMilli()
                    val nextAt = maxOf(now().toEpochMilli() + backoffMs, limitedNext ?: 0L)
                    enqueueOutboxIfEligible(
                        id = id,
                        type = type,
                        chunks = chunks,
                        createdAtMs = createdAt.toEpochMilli(),
                        nextAttemptMs = nextAt,
                        attempts = 1,
                    )
                } else {
                    false
                }
                if (queued) {
                    val delay = (outbox.allEntries(now().toEpochMilli()).firstOrNull { it.id == id }?.nextAttemptEpochMs
                        ?: (now().toEpochMilli() + 5_000L)) - now().toEpochMilli()
                    scheduleRetry(delay.coerceAtLeast(1_000L)) { flushDueOutbox() }
                    onSent(PublishOutcome.QUEUED)
                } else {
                    onSent(PublishOutcome.FAILED)
                }
            }
        }
    }

    /** Re-publishes due outbox entries on the sync executor, preserving ciphertext and message id. */
    fun flushDueOutbox() {
        SyncKeying.execute {
            // SYNC-61: re-validate that we are still on the same family before
            // dispatching any outbox retry. If leave()/join()/move() ran since
            // the original enqueue, we abort rather than sending to the old topic
            // with an old key / clearing new-family pending ops.
            val current = config.load()
            val currentGen = config.familyGeneration()
            if (current.topic.isBlank() || current.passphrase.isBlank() || currentGen != config.familyGeneration() || !current.isUsable) return@execute

            val currentNow = now()
            val limitedUntil = config.rateLimitedUntil(currentNow)
            if (limitedUntil != null) {
                val delay = (limitedUntil.toEpochMilli() - currentNow.toEpochMilli()).coerceAtLeast(1_000L)
                scheduleRetry(delay) { flushDueOutbox() }
                return@execute
            }
            val settings = current
            if (!settings.isUsable) return@execute
            val transport = Transports.of(settings)
            val due = outbox.dueEntries(currentNow.toEpochMilli())

            for (entry in due) {
                var allOk = true
                var failure: TransportResult.Failed? = null
                for (chunk in entry.chunks) {
                    val r = transport.publish(chunk)
                    if (r is TransportResult.Failed) {
                        allOk = false
                        failure = r
                        break
                    }
                }
                if (allOk) {
                    outbox.remove(entry.id)
                    config.clearRateLimit()
                    health.record(SyncHealthCheck.Stage.PUBLISH, success = true)
                    Diagnostics.record(
                        appContext,
                        DiagnosticEvent.SYNC_PUBLISHED,
                        buildMap {
                            put("type", entry.type.ordinal.toLong())
                            if (entry.chunks.size > 1) put("chunks", entry.chunks.size.toLong())
                        },
                    )
                } else {
                    val f = failure ?: TransportResult.Failed("publish failed")
                    if (f.httpStatus == 429) config.recordRateLimit(f.retryAfterSeconds, now())
                    health.record(SyncHealthCheck.Stage.PUBLISH, success = false)
                    Diagnostics.record(
                        appContext,
                        DiagnosticEvent.SYNC_PUBLISH_FAILED,
                        buildMap {
                            put("type", entry.type.ordinal.toLong())
                            if (entry.chunks.size > 1) put("chunks", entry.chunks.size.toLong())
                            put("kind", f.kind.ordinal.toLong())
                            f.httpStatus?.let { put("httpStatus", it.toLong()) }
                        },
                    )
                    val nextAttemptNum = entry.attempts + 1
                    val delayMs = backoffDelayMs(nextAttemptNum, f.retryAfterSeconds)
                    val nowMs = now().toEpochMilli()
                    outbox.reschedule(entry.id, nowMs + delayMs, nextAttemptNum, nowMs)
                    scheduleRetry(delayMs.coerceAtLeast(1_000L)) { flushDueOutbox() }
                    // Stop this pass on failure (especially 429) instead of hammering.
                    break
                }
            }
        }
    }

    private fun enqueueOutboxIfEligible(
        id: String,
        type: SyncMessageType,
        chunks: List<String>,
        createdAtMs: Long,
        nextAttemptMs: Long,
        attempts: Int,
    ): Boolean {
        val ttl = OneShotOutbox.ttlMillisFor(type) ?: return false
        return outbox.put(
            OneShotOutbox.OutboxEntry(
                id = id,
                type = type,
                chunks = chunks,
                createdAtEpochMs = createdAtMs,
                expiresAtEpochMs = createdAtMs + ttl,
                nextAttemptEpochMs = nextAttemptMs,
                attempts = attempts,
            ),
            nowMs = now().toEpochMilli(),
        )
    }

    private fun isRetryable(failure: TransportResult.Failed): Boolean {
        val status = failure.httpStatus ?: return true // timeout / connection failure
        return status == 429 || status in 500..599
    }

    private fun backoffDelayMs(attempt: Int, retryAfterSeconds: Long?): Long {
        retryAfterSeconds?.takeIf { it > 0L }?.let { return it.coerceIn(1L, 3600L) * 1000L }
        val shift = (attempt - 1).coerceIn(0, 6)
        return (5_000L shl shift).coerceAtMost(120_000L)
    }

    private companion object {
        const val TAG = "DementorSync"
        val RETRY_SCHEDULER = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "SyncOutboxRetry").apply { isDaemon = true }
        }
    }
}
