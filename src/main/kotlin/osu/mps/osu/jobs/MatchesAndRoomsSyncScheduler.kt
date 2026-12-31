package osu.mps.osu.jobs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.slf4j.LoggerFactory
import osu.mps.osu.OsuApiService
import osu.mps.core.scheduler.SyncScheduler
import java.time.Instant
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.minutes

class MatchesAndRoomsSyncScheduler(
    private val stable: StableMatchesSyncWorker,
    private val lazer: LazerRoomsSyncWorker,
    private val osuService: OsuApiService,
) : SyncScheduler(1.minutes) {
    private val logger = LoggerFactory.getLogger(javaClass)
    // Blocking JDBC work shares a 16-connection pool with planning and maintenance.
    private val workers = Dispatchers.IO.limitedParallelism(12)
    private val allocator = ProportionalQuotaAllocator()

    override suspend fun runOnce() = supervisorScope {
        val capacity = ((osuService.totalRateLimitPerMinute * 1.5).toInt() - stable.inFlightCount - lazer.inFlightCount).coerceAtLeast(0)
        if (capacity == 0) return@supervisorScope
        val now = Instant.now()
        val stableWork = async {
            try { stable.availableWork(now) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                logger.error("Failed to plan stable matches", e); null
            }
        }
        val lazerWork = async {
            try { lazer.availableWork(now) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                logger.error("Failed to plan lazer rooms", e); null
            }
        }
        val stableAvailable = stableWork.await()
        val lazerAvailable = lazerWork.await()
        val (stableQuota, lazerQuota) = allocator.allocate(capacity, stableAvailable?.total ?: 0, lazerAvailable?.total ?: 0)
        val tasks = mutableListOf<suspend () -> Unit>()
        if (stableAvailable != null && stableQuota > 0) {
            try {
                tasks += stable.createTasks(stableAvailable, stableQuota).map { task -> suspend { stable.execute(task) } }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { logger.error("Failed to create stable tasks", e) }
        }
        if (lazerAvailable != null && lazerQuota > 0) {
            try {
                tasks += lazer.createTasks(lazerAvailable, lazerQuota).map { task -> suspend { lazer.execute(task) } }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { logger.error("Failed to create lazer tasks", e) }
        }
        tasks.shuffled().forEach { task -> scope.launch(workers) { task() } }
        logger.info("Parser work: stable ready={} new={}, lazer ready={} new={}, slots={}, allocated stable={} lazer={}, launched={}",
            stableAvailable?.readyCount, stableAvailable?.newCount, lazerAvailable?.readyCount, lazerAvailable?.newCount,
            capacity, stableQuota, lazerQuota, tasks.size)
    }
}

/** Allocates task slots, not API requests; the shared rate limiter controls actual requests. */
internal class ProportionalQuotaAllocator {
    private var stableRemainder = 0.0

    fun allocate(capacity: Int, stableDemand: Long, lazerDemand: Long): Pair<Int, Int> {
        require(capacity >= 0 && stableDemand >= 0 && lazerDemand >= 0)
        if (capacity == 0 || (stableDemand == 0L && lazerDemand == 0L)) return 0 to 0
        if (stableDemand == 0L) return 0 to minOf(capacity.toLong(), lazerDemand).toInt()
        if (lazerDemand == 0L) return minOf(capacity.toLong(), stableDemand).toInt() to 0

        // Keep live matches moving while the other parser backfills months of history.
        val ratio = (stableDemand.toDouble() / (stableDemand.toDouble() + lazerDemand.toDouble()))
            .coerceIn(0.10, 0.90)
        if (capacity == 1) {
            stableRemainder += ratio
            return if (stableRemainder >= 1.0) { stableRemainder -= 1.0; 1 to 0 } else 0 to 1
        }
        val stableShare = (capacity * ratio).roundToInt().coerceIn(1, capacity - 1)
        var stable = minOf(stableShare.toLong(), stableDemand).toInt()
        var lazer = minOf((capacity - stableShare).toLong(), lazerDemand).toInt()
        var unused = capacity - stable - lazer
        val extraStable = minOf(unused.toLong(), stableDemand - stable).toInt()
        stable += extraStable
        unused -= extraStable
        lazer += minOf(unused.toLong(), lazerDemand - lazer).toInt()
        return stable to lazer
    }
}
