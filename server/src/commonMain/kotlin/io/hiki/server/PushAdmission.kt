package io.hiki.server

import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.links.AnonymousPushLimiter
import io.hiki.server.workspaces.StorageQuotas
import kotlin.time.Duration

/** What [PushAdmission.admit] decided about one push. */
sealed interface PushVerdict {
    /** The push may go to the writer. */
    data object Admitted : PushVerdict

    /** Refused with [error] (a [SyncErrors] constant or [io.hiki.core.sync.LiveProtocol.TOO_MANY_OPERATIONS]); nothing applied. */
    data class Refused(val error: String, val retryAfter: Duration? = null) : PushVerdict
}

/**
 * **The checks every push passes before the writer** (A35, A25, deploy.md D2), shared by the HTTP push
 * (`POST …/operations`) and the socket's `{"op"}` (RTC R3, docs/rtc.md §4.1): the operation count, the link holder's
 * anonymous budget, the signed-in session's push budget and the storage quota, in that order. Authorization is the
 * writer's (per change, A19), the same for both paths.
 *
 * One difference, for live typing only: an `{"op"}` whose operations are all `block.textDelta` takes from the session's
 * live text budget ([DosLimits.takeLiveText], 1,500 a minute) instead of the push budget, so typing at 10 batches a
 * second never starves the other pushes and a link guest can type live (the anonymous budget allows 120 a minute).
 */
class PushAdmission(
    private val dosLimits: DosLimits?,
    private val anonymousLimiter: () -> AnonymousPushLimiter?,
    private val quotas: () -> StorageQuotas?,
) {
    /**
     * Decides [operations] of [principal] (null: local mode's owner, never limited) for [service]. [overSocket]: the
     * push came as `{"op"}`, whose all-delta batches use the live text budget.
     */
    suspend fun admit(principal: Principal?, service: SyncService, operations: List<Operation>, overSocket: Boolean): PushVerdict {
        if (operations.size > SyncApi.MAX_OPERATIONS_PER_PUSH) return PushVerdict.Refused(TOO_MANY_OPERATIONS)
        val liveText = overSocket && operations.isNotEmpty() && operations.all(::onlyTextDeltas)
        val sessionKey = principal?.limitSessionKey
        if (liveText && sessionKey != null) {
            dosLimits?.takeLiveText(sessionKey, operations.size)?.let { wait -> return PushVerdict.Refused(SyncErrors.RATE_LIMITED, wait) }
        } else {
            // M8.5 (A25): anonymous link holders push at most 120 operations a minute per session and 1,000 per link.
            if (principal is Principal.LinkHolder) {
                anonymousLimiter()?.tryTake(principal.sessionId, principal.linkId.value, operations.size)
                    ?.let { wait -> return PushVerdict.Refused(SyncErrors.RATE_LIMITED, wait) }
            }
            // A35 / D2: signed-in sessions push at most 600 operations a minute (link holders have their own buckets above).
            if (principal is Principal.User && dosLimits != null) {
                dosLimits.takePush("s:${principal.sessionId}", operations.size)?.let { wait -> return PushVerdict.Refused(SyncErrors.RATE_LIMITED, wait) }
            }
        }
        // A35: a workspace at its storage quota takes only operations that can't grow it (deletes, FullWorkspaceRules).
        val storage = quotas()
        if (storage != null && operations.isNotEmpty() && !storage.admitsPush(service, operations)) {
            return PushVerdict.Refused(SyncErrors.QUOTA_EXCEEDED)
        }
        return PushVerdict.Admitted
    }

    // Typing in block text and, docs/rtc-r5.md §6, in titles.
    private fun onlyTextDeltas(operation: Operation): Boolean = operation.changes.all(io.hiki.core.operations.TextChanges::isTextDelta)

    companion object {
        /** The HTTP push's error for too many operations (unchanged since M3). */
        const val TOO_MANY_OPERATIONS: String = "tooManyOperations"
    }
}

/** The [PushAdmission] of [application]: its DoS limits, link service and storage quotas (hosted; none in local mode). */
internal fun pushAdmissionOf(application: io.ktor.server.application.Application): PushAdmission = PushAdmission(
    dosLimits = application.attributes.getOrNull(DosLimitsKey),
    anonymousLimiter = { application.attributes.getOrNull(LinkServiceKey)?.pushLimiter },
    quotas = { application.attributes.getOrNull(io.hiki.server.workspaces.StorageQuotasKey) },
)
