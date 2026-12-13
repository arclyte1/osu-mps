package osu.mps.osu.jobs

import io.ktor.util.collections.ConcurrentSet
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import osu.mps.config.AppConfig
import osu.mps.data.LazerRoomMaxIds
import osu.mps.data.LazerRoomProgressRepository
import osu.mps.data.LazerRoomParserQueueDto
import osu.mps.data.ABORT_RECHECK_DELAY_SECONDS
import osu.mps.data.NORMAL_RECHECK_DELAY_SECONDS
import osu.mps.data.isFinishedRoomSnapshot
import osu.mps.data.LazerSyncRepository
import osu.mps.osu.GetLazerRoomResult
import osu.mps.osu.GetLazerSnapshotResult
import osu.mps.osu.OsuApiService
import osu.mps.osu.parser.LazerRoomPage
import java.time.Instant

class LazerRoomsSyncWorker(
    private val roomProgressRepository: LazerRoomProgressRepository,
    private val syncRepository: LazerSyncRepository,
    private val osuService: OsuApiService,
    private val parserVersion: Short,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val inFlight = ConcurrentSet<Long>()

    val inFlightCount: Int get() = inFlight.size

    suspend fun availableWork(now: Instant): LazerAvailableWork {
        val stored = roomProgressRepository.getMaxIds()
        val latestRoomId = try {
            osuService.getLastRealtimeRoomId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to get realtime room upper bound", e)
            null
        }
        val validUpperBound = if (latestRoomId != null && !isValidRoomUpperBound(latestRoomId, stored)) {
            null
        } else latestRoomId

        val next = if (validUpperBound != null) syncRepository.nextRoomId() ?: stored.maxId?.plus(1) ?: AppConfig.startRoomId() else null
        val newCount = if (validUpperBound != null && next != null && next <= validUpperBound) validUpperBound - next + 1 else 0L
        val before = now.minusSeconds(NORMAL_RECHECK_DELAY_SECONDS)
        val abortedBefore = now.minusSeconds(ABORT_RECHECK_DELAY_SECONDS)
        val ready = syncRepository.pendingCount(before, abortedBefore, inFlight.toList())
        return LazerAvailableWork(next, validUpperBound, before, abortedBefore, ready, newCount)
    }

    fun createTasks(work: LazerAvailableWork, capacity: Int): List<LazerRoomParserQueueDto> {
        if (capacity <= 0) return emptyList()
        val next = work.nextId
        val validUpperBound = work.upperBound
        if (validUpperBound != null && next != null && next <= validUpperBound) {
            // Reserve half for retries when available; fill unused retry slots with new rooms.
            val count = maxOf((capacity / 2).coerceAtLeast(1).toLong(), (capacity.toLong() - work.readyCount).coerceAtLeast(0))
            val end = minOf(validUpperBound, next + count - 1L)
            syncRepository.reserve(next, end)
        }
        return syncRepository.pending(capacity, work.before, work.abortedBefore, inFlight.toList())
            .filter { inFlight.add(it.roomId) }
    }

    suspend fun execute(entry: LazerRoomParserQueueDto) {
        var rawJson: String? = null
        try {
            if (syncRepository.removePreviouslyFinished(entry)) return
            val after = syncRepository.requestCursor(entry)
            when (val result = osuService.getLazerRoomEvents(entry.roomId, after, parserVersion)) {
                is GetLazerRoomResult.Success -> {
                    rawJson = result.rawJson
                    if (!needsFinalSnapshot(entry, result.page, Instant.now())) {
                        syncRepository.savePage(entry, result.page)
                        logger.debug("Room {}: processed response with {} events, {} playlist items and {} scores", entry.roomId,
                            result.page.events.size, result.page.items.size, result.page.scores.size)
                    } else {
                        when (val snapshot = osuService.getLazerRoomSnapshot(result.page.room)) {
                            is GetLazerSnapshotResult.Success -> {
                                syncRepository.savePage(entry, result.page, snapshot.snapshot)
                                logger.debug("Room {}: processed response with {} events, {} playlist items and {} scores", entry.roomId,
                                    result.page.events.size, snapshot.snapshot.items.size, result.page.scores.size)
                            }
                            is GetLazerSnapshotResult.Failure -> {
                                logger.error("Room {}: {}", entry.roomId, snapshot.reason)
                                syncRepository.markError(entry, snapshot.reason, snapshot.rawJson)
                            }
                            GetLazerSnapshotResult.NotFound -> syncRepository.remove(entry.roomId)
                        }
                    }
                }
                is GetLazerRoomResult.Failure -> {
                    logger.error("Room {}: {}", entry.roomId, result.reason)
                    syncRepository.markError(entry, result.reason, result.rawJson)
                }
                GetLazerRoomResult.NotFound -> syncRepository.remove(entry.roomId)
                GetLazerRoomResult.NotRealtime -> syncRepository.deferNonRealtimeRoom(entry.roomId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to load room {}", entry.roomId, e)
            syncRepository.markError(entry, e.message ?: e.javaClass.simpleName, rawJson)
        } finally {
            inFlight.remove(entry.roomId)
        }
    }

}

data class LazerAvailableWork(val nextId: Long?, val upperBound: Long?, val before: Instant, val abortedBefore: Instant,
                              val readyCount: Long, val newCount: Long) {
    val total: Long get() = readyCount + newCount
}

internal fun isValidRoomUpperBound(latestRoomId: Long, stored: LazerRoomMaxIds): Boolean =
    stored.maxId?.let { latestRoomId >= it } ?: true

internal fun needsFinalSnapshot(entry: LazerRoomParserQueueDto, page: LazerRoomPage, now: Instant): Boolean {
    val room = page.room
    val caughtUp = maxOf(entry.lastParsedEventId, page.lastEventId ?: entry.lastParsedEventId) >= room.lastEventId
    val recentAbort = page.events.any {
        it.eventType == "game_aborted" && Instant.parse(it.createdAt).plusSeconds(ABORT_RECHECK_DELAY_SECONDS).isAfter(now)
    }
    return caughtUp && !recentAbort && isFinishedRoomSnapshot(room.active, room.endsAt?.let(Instant::parse), now)
}
