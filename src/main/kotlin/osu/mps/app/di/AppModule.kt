package osu.mps.app.di

import org.koin.dsl.module
import osu.mps.config.AppConfig
import osu.mps.data.BeatmapRepository
import osu.mps.data.BeatmapsetRepository
import osu.mps.data.CountryRepository
import osu.mps.data.StableEventRepository
import osu.mps.data.StableGameRepository
import osu.mps.data.StableMatchParserQueueRepository
import osu.mps.data.StableMatchRepository
import osu.mps.data.LazerRoomProgressRepository
import osu.mps.data.LazerSyncRepository
import osu.mps.data.StableMatchTitleChangeRepository
import osu.mps.data.PlayerRepository
import osu.mps.data.StableScoreRepository
import osu.mps.osu.OsuApiService
import osu.mps.osu.jobs.StableMatchesSyncWorker
import osu.mps.osu.jobs.LazerRoomsSyncWorker
import osu.mps.osu.jobs.MatchesAndRoomsSyncScheduler

fun appModule(parserVersion: Short) = module {
    single { StableMatchRepository(parserVersion) }
    single { LazerRoomProgressRepository() }
    single { LazerSyncRepository(players = get(), countries = get(), beatmaps = get(), beatmapsets = get()) }
    single { StableGameRepository() }
    single { StableScoreRepository() }
    single { StableEventRepository() }
    single { PlayerRepository() }
    single { CountryRepository() }
    single { BeatmapsetRepository() }
    single { BeatmapRepository() }
    single { StableMatchParserQueueRepository() }
    single { StableMatchTitleChangeRepository() }
    single {
        OsuApiService(
            clientId = AppConfig.osuClientId(),
            clientSecret = AppConfig.osuClientSecret(),
        )
    }
    single {
        StableMatchesSyncWorker(
            matchRepository = get(),
            gameRepository = get(),
            scoreRepository = get(),
            eventRepository = get(),
            playerRepository = get(),
            countryRepository = get(),
            beatmapsetRepository = get(),
            beatmapRepository = get(),
            matchParserQueueRepository = get(),
            matchTitleChangeRepository = get(),
            osuService = get(),
        )
    }
    single {
        LazerRoomsSyncWorker(
            roomProgressRepository = get(),
            syncRepository = get(),
            osuService = get(),
            parserVersion = parserVersion,
        )
    }
    single { MatchesAndRoomsSyncScheduler(stable = get(), lazer = get()) }
}
