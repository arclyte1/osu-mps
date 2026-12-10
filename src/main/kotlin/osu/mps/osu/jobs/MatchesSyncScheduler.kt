package osu.mps.osu.jobs

import io.ktor.util.collections.*
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import osu.mps.config.AppConfig
import osu.mps.data.StableMatchParserQueueDto
import osu.mps.data.StableMatchParserQueueStatus
import osu.mps.osu.StableGetMatchResult
import osu.mps.data.BeatmapRepository
import osu.mps.data.BeatmapsetRepository
import osu.mps.data.CountryRepository
import osu.mps.data.StableEventRepository
import osu.mps.data.StableGameRepository
import osu.mps.data.StableMatchParserQueueRepository
import osu.mps.data.StableMatchRepository
import osu.mps.data.StableMatchTitleChangeRepository
import osu.mps.data.PlayerRepository
import osu.mps.data.StableScoreRepository
import osu.mps.osu.OsuApiService
import java.time.Instant

class StableMatchesSyncWorker(
    private val matchRepository: StableMatchRepository,
    private val gameRepository: StableGameRepository,
    private val scoreRepository: StableScoreRepository,
    private val eventRepository: StableEventRepository,
    private val playerRepository: PlayerRepository,
    private val countryRepository: CountryRepository,
    private val beatmapsetRepository: BeatmapsetRepository,
    private val beatmapRepository: BeatmapRepository,
    private val matchParserQueueRepository: StableMatchParserQueueRepository,
    private val matchTitleChangeRepository: StableMatchTitleChangeRepository,
    private val osuService: OsuApiService,
) {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val matchIdsInDownloadQueue = ConcurrentSet<Int>()
    private var retryOnSingleSlot = true

    val inFlightCount: Int get() = matchIdsInDownloadQueue.size

    suspend fun availableWork(now: Instant): StableAvailableWork {
        val maxMatchIdInDb = maxOf(
            matchRepository.maxId() ?: 0,
            matchParserQueueRepository.maxId() ?: 0,
        )
        val matchNewDownloadStartId = nextStableMatchId(matchParserQueueRepository.nextMatchId(), maxMatchIdInDb, AppConfig::startMatchId)
        val lastMatchId = try {
            AppConfig.endMatchId() ?: osuService.getLastMatchId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to get stable match upper bound", e)
            null
        }

        val before = now.minusSeconds(DOWNLOAD_SAME_MATCH_DELAY_SECONDS)
        val readyCount = matchParserQueueRepository.readyCount(before, matchIdsInDownloadQueue.toList())
        val newCount = lastMatchId?.let { (it.toLong() - matchNewDownloadStartId + 1).coerceAtLeast(0) } ?: 0L
        return StableAvailableWork(matchNewDownloadStartId, lastMatchId, before, readyCount, newCount)
    }

    fun createTasks(work: StableAvailableWork, newTasksMaxCount: Int): List<LoadMatchTask> {
        if (newTasksMaxCount <= 0) return emptyList()
        val matchNewDownloadStartId = work.nextId
        val lastMatchId = work.upperBound

        val mpsToDownload = emptySet<LoadMatchTask>().toMutableSet()
        val checkAgainMps = matchParserQueueRepository.ready(newTasksMaxCount, work.before, matchIdsInDownloadQueue.toList())

        fun addNewMatches(count: Int) {
            if (count <= 0 || lastMatchId == null || matchNewDownloadStartId > lastMatchId.toLong()) return
            val end = minOf(lastMatchId.toLong(), matchNewDownloadStartId + count - 1L)
            mpsToDownload.addAll((matchNewDownloadStartId.toInt()..end.toInt()).map(LoadMatchTask::New))
        }

        when {
            lastMatchId == null || lastMatchId < matchNewDownloadStartId -> {
                mpsToDownload.addAll(checkAgainMps.map(LoadMatchTask::Update))
            }
            newTasksMaxCount == 1 && checkAgainMps.isNotEmpty() -> {
                if (retryOnSingleSlot) mpsToDownload.add(LoadMatchTask.Update(checkAgainMps.first()))
                else addNewMatches(1)
                retryOnSingleSlot = !retryOnSingleSlot
            }
            lastMatchId.toLong() - matchNewDownloadStartId + 1 > (osuService.totalRateLimitPerMinute * 1.5).toInt() / 2 -> {
                mpsToDownload.addAll(checkAgainMps.take(newTasksMaxCount / 2).map(LoadMatchTask::Update))
                val added = mpsToDownload.size
                addNewMatches(newTasksMaxCount - added)
            }
            else -> {
                addNewMatches(newTasksMaxCount)
                val added = mpsToDownload.size
                mpsToDownload.addAll(checkAgainMps.take(newTasksMaxCount - added).map(LoadMatchTask::Update))
            }
        }

        // Reserve new tasks and the next scan position in one transaction.
        val newTasks = mpsToDownload.filterIsInstance<LoadMatchTask.New>()
        if (newTasks.isNotEmpty()) {
            matchParserQueueRepository.reserve(newTasks.minOf { it.matchId }, newTasks.maxOf { it.matchId })
        }

        return mpsToDownload.filter { matchIdsInDownloadQueue.add(it.matchId) }
    }

    suspend fun execute(task: LoadMatchTask) {
        try {
            val lastParsedEvent = (task as? LoadMatchTask.Update)?.dto?.lastParsedEventId ?: 0L
            val lastParsedMatchTitle = if (task is LoadMatchTask.Update) {
                matchTitleChangeRepository.getLastMatchTitleChange(task.matchId)?.title
            } else null
            val matchResult = osuService.getMatch(task.matchId, lastParsedEvent, lastParsedMatchTitle)

            val queueDto = when(task) {
                is LoadMatchTask.New -> StableMatchParserQueueDto(
                    matchId = task.matchId,
                    lastChecked = Instant.now().toString(),
                    matchStatus = StableMatchParserQueueStatus.UNCHECKED,
                    lastParsedEventId = 0,
                )
                is LoadMatchTask.Update -> task.dto.copy(lastChecked = Instant.now().toString())
            }

            when (matchResult) {
                is StableGetMatchResult.Failure -> {
                    logger.error(matchResult.reason)
                    val updatedQueueDto = queueDto.copy(
                        matchStatus = StableMatchParserQueueStatus.ERROR,
                        errorText = matchResult.reason,
                        rawJson = matchResult.rawJson,
                    )
                    matchParserQueueRepository.upsert(updatedQueueDto)
                }
                is StableGetMatchResult.Success -> {
                    matchRepository.upsert(matchResult.match)
                    eventRepository.upsert(*matchResult.events.toTypedArray())
                    gameRepository.upsert(*matchResult.games.toTypedArray())
                    scoreRepository.upsert(*matchResult.scores.toTypedArray())
                    beatmapsetRepository.upsert(*matchResult.beatmapsets.toTypedArray())
                    val knownBeatmapsets = matchResult.beatmapsets.mapTo(mutableSetOf()) { it.id }
                    beatmapsetRepository.insertPlaceholders(
                        matchResult.beatmaps.map { it.beatmapsetId }.filter { it !in knownBeatmapsets }
                    )
                    beatmapRepository.upsert(*matchResult.beatmaps.toTypedArray())
                    playerRepository.upsert(*matchResult.players.toTypedArray())
                    countryRepository.upsert(*matchResult.players.mapNotNull { it.country }.toTypedArray())
                    matchTitleChangeRepository.upsert(*matchResult.matchTitleChanges.toTypedArray())

                    if (matchResult.isReachedEnd) {
                        matchParserQueueRepository.remove(task.matchId)
                    } else {
                        val updatedQueueDto = queueDto.copy(
                            matchStatus = StableMatchParserQueueStatus.ONGOING,
                            lastParsedEventId = matchResult.lastParsedEventId,
                            errorText = null,
                            rawJson = null,
                        )
                        matchParserQueueRepository.upsert(updatedQueueDto)
                    }
                }
                StableGetMatchResult.Private, StableGetMatchResult.NotFound -> {
                    matchParserQueueRepository.remove(task.matchId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to load match $task", e)
        } finally {
            matchIdsInDownloadQueue.remove(task.matchId)
        }
    }

    sealed class LoadMatchTask(open val matchId: Int) {
        data class New(override val matchId: Int) : LoadMatchTask(matchId)
        data class Update(val dto: StableMatchParserQueueDto) : LoadMatchTask(dto.matchId)
    }

    companion object {
        const val DOWNLOAD_SAME_MATCH_DELAY_SECONDS = 300L
    }
}

data class StableAvailableWork(val nextId: Long, val upperBound: Int?, val before: Instant, val readyCount: Long, val newCount: Long) {
    val total: Long get() = readyCount + newCount
}

internal fun nextStableMatchId(savedNextId: Long?, existingMaxId: Int, initialId: () -> Int): Long =
    savedNextId ?: if (existingMaxId > 0) existingMaxId.toLong() + 1 else initialId().toLong()
