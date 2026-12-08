package osu.mps.osu

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GetMatchSchemaMetadataTest {
    private fun response(source: String) = """
        {
          "match": {"id": 1, "name": "test", "start_time": "2025-01-01T00:00:00Z", "end_time": null},
          "events": [{
            "id": 10, "timestamp": "2025-01-01T00:00:01Z", "detail": {"type": "player-joined"},
            "game": {"id": 11, "match_id": 1, "start_time": "2025-01-01T00:00:01Z", "end_time": null,
              "beatmap_id": 12, "mode": "osu", "mode_int": 0, "mods": [], "scoring_type": "score", "team_type": "head-to-head", "scores": [],
              "beatmap": {"id":12,"beatmapset_id":13,"difficulty_rating":3,"mode":"osu","status":"ranked","total_length":100,"user_id":14,"version":"Hard",
                "beatmapset":{"id":13,"anime_cover":false,$source "spotlight":false,"nsfw":false,"status":"ranked","track_id":null,"video":false}}
            }
          }],
          "users": [], "first_event_id": 10, "latest_event_id": 10, "current_game_id": null
        }
    """.trimIndent()

    @Test
    fun `validator rejects missing or null required beatmapset metadata`() {
        val valid = StableGetMatchResponseSchemaValidator.validate(response("\"source\":\"\","))
        assertTrue(valid.isValid, valid.errors.toString())
        assertTrue(valid.warnings.isEmpty(), valid.warnings.toString())

        val missing = StableGetMatchResponseSchemaValidator.validate(response(""))
        assertFalse(missing.isValid)
        assertTrue(missing.errors.any { it.message.contains("source") })

        val nullSource = StableGetMatchResponseSchemaValidator.validate(response("\"source\":null,"))
        assertFalse(nullSource.isValid)
        assertTrue(nullSource.errors.any { it.path.contains("source") })

        val missingCover = StableGetMatchResponseSchemaValidator.validate(response("\"source\":\"\",").replace("\"anime_cover\":false,", ""))
        assertFalse(missingCover.isValid)
        assertTrue(missingCover.errors.any { it.message.contains("anime_cover") })
    }

    @Test
    fun `validator requires profile fields but allows null values`() {
        val user = """{"id":1,"default_group":null,"profile_colour":null,"profile_hue":null}"""
        val json = response("\"source\":\"\",").replace("\"users\": []", "\"users\": [$user]")
        assertTrue(StableGetMatchResponseSchemaValidator.validate(json).isValid)

        for (field in listOf("default_group", "profile_colour", "profile_hue")) {
            val missing = json.replace(",\"$field\":null", "")
            val validation = StableGetMatchResponseSchemaValidator.validate(missing)
            assertFalse(validation.isValid, "$field should be required")
            assertTrue(validation.errors.any { it.message.contains(field) })
        }
    }
}
