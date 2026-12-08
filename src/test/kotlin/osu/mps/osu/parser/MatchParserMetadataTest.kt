package osu.mps.osu.parser

import osu.mps.osu.StableGetMatchResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MatchParserMetadataTest {
    private fun parseResult(beatmapset: String, lazerOnly: String = "", profile: String = ", \"default_group\": null, \"profile_colour\": null, \"profile_hue\": null"): StableGetMatchResult {
        val json = """
            {
              "match": {"id": 1, "name": "test", "start_time": "2025-01-01T00:00:00Z", "end_time": null},
              "events": [{"id": 10, "detail": {"type": "player-joined"}, "timestamp": "2025-01-01T00:00:01Z",
                "game": {"id": 11, "start_time": "2025-01-01T00:00:01Z", "end_time": null,
                  "beatmap_id": 12, "mode": "osu", "mods": [], "scoring_type": "score", "team_type": "head-to-head", "scores": [],
                  "beatmap": {"beatmapset_id": 13, "status": "ranked", "difficulty_rating": 3.0, "version": "Hard", "mode": "osu", "total_length": 100, "user_id": 14 $lazerOnly, "beatmapset": $beatmapset}
                }
              }],
              "users": [{"id": 20, "username": "player", "country_code": "RU", "avatar_url": "avatar",
                "country": {"code": "RU", "name": "Russian Federation"} $profile}],
              "first_event_id": 10, "latest_event_id": 10, "current_game_id": null
            }
        """.trimIndent()
        return StableMatchParser(json, null).parse()
    }

    private fun parse(beatmapset: String, lazerOnly: String = "", profile: String = ", \"default_group\": null, \"profile_colour\": null, \"profile_hue\": null"): StableGetMatchResult.Success {
        val result = parseResult(beatmapset, lazerOnly, profile)
        return assertIs<StableGetMatchResult.Success>(result, (result as? StableGetMatchResult.Failure)?.reason)
    }

    @Test
    fun `extracts metadata and country`() {
        val result = parse(
            """{"artist":"artist","artist_unicode":"artist","title":"title","title_unicode":"title","user_id":14,"creator":"mapper","genre_id":1,"language_id":2,"anime_cover":true,"source":"anime","spotlight":true,"nsfw":false,"status":"ranked","track_id":42,"video":true}""",
            lazerOnly = ", \"lazer_only\": true",
            profile = ", \"default_group\": \"default\", \"profile_colour\": \"#123456\", \"profile_hue\": 120",
        )
        assertTrue(result.beatmaps.single().lazerOnly)
        val beatmapset = result.beatmapsets.single()
        assertTrue(beatmapset.animeCover)
        assertEquals("anime", beatmapset.source)
        assertTrue(beatmapset.spotlight)
        assertFalse(beatmapset.nsfw)
        assertEquals("ranked", beatmapset.status)
        assertEquals(42, beatmapset.trackId)
        assertTrue(beatmapset.hasTrackId)
        assertTrue(beatmapset.video)
        val player = result.players.single()
        assertEquals("default", player.defaultGroup)
        assertEquals("#123456", player.profileColour)
        assertEquals(120, player.profileHue)
        val country = player.country!!
        assertEquals("RU", country.code)
        assertEquals("Russian Federation", country.name)
    }

    @Test
    fun `preserves nullable track`() {
        val result = parse("""{"artist":null,"artist_unicode":null,"title":null,"title_unicode":null,"user_id":null,"creator":null,"genre_id":null,"language_id":null,"anime_cover":false,"source":"","spotlight":false,"nsfw":false,"status":"pending","track_id":null,"video":false}""")
        assertFalse(result.beatmaps.single().lazerOnly)
        val beatmapset = result.beatmapsets.single()
        assertFalse(beatmapset.animeCover)
        assertNull(beatmapset.trackId)
        assertTrue(beatmapset.hasTrackId)
        assertNull(result.players.single().profileHue)
    }

    @Test
    fun `keeps beatmap reference when beatmapset is null`() {
        val result = parse("null")
        assertTrue(result.beatmapsets.isEmpty())
        assertEquals(13, result.beatmaps.single().beatmapsetId)
    }

    @Test
    fun `rejects incomplete beatmapset metadata`() {
        val result = parseResult("""{"artist":null,"artist_unicode":null,"title":null,"title_unicode":null,"user_id":null,"creator":null,"genre_id":null,"language_id":null,"anime_cover":false,"spotlight":false,"nsfw":false,"status":"pending","track_id":null,"video":false}""")
        val failure = assertIs<StableGetMatchResult.Failure>(result)
        assertTrue(failure.reason.contains("source"))
    }
}
