package osu.mps.osu

import kotlinx.serialization.json.*
import osu.mps.osu.parser.LazerRoomParser
import osu.mps.osu.parser.LazerRoomSnapshotParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LazerRoomParserTest {
    private val body = checkNotNull(javaClass.getResource("/osu/lazer-room-events.json")).readText()
    private val parser = LazerRoomParser(1)

    @Test
    fun `historical details may omit slots and teams while other fields stay strict`() {
        val root = Json.parseToJsonElement(body).jsonObject
        val item = root.getValue("playlist_items").jsonArray.first().jsonObject
        val details = item.getValue("details").jsonObject
        fun withDetails(value: JsonObject): String {
            val updatedItem = JsonObject(item + ("details" to value))
            return JsonObject(root + ("playlist_items" to JsonArray(listOf(updatedItem)))).toString()
        }
        for (missing in listOf(setOf("slots"), setOf("teams"), setOf("slots", "teams"))) {
            val response = withDetails(JsonObject(details - missing))
            val result = GetRoomEventsResponseSchemaValidator.validate(response)
            assertTrue(result.isValid && result.warnings.isEmpty(), (result.errors + result.warnings).toString())
            val parsed = parser.parse(response, 100, 0).items.single()
            if ("slots" in missing) assertNull(parsed.slots)
            if ("teams" in missing) assertNull(parsed.teams)
        }
        for ((key, invalid) in listOf("slots" to JsonPrimitive(1), "teams" to JsonPrimitive("red"))) {
            assertFalse(GetRoomEventsResponseSchemaValidator.validate(withDetails(JsonObject(details + (key to invalid)))).isValid)
        }
        assertFalse(GetRoomEventsResponseSchemaValidator.validate(withDetails(JsonObject(details - "room_type"))).isValid)
        val unknown = withDetails(JsonObject(details + ("unknown_field" to JsonPrimitive(true))))
        val result = GetRoomEventsResponseSchemaValidator.validate(unknown)
        assertTrue(!result.isValid || result.warnings.isNotEmpty())
    }

    @Test
    fun `discarded score fields and rank remain strictly validated`() {
        val root = Json.parseToJsonElement(body).jsonObject
        val item = root.getValue("playlist_items").jsonArray.first().jsonObject
        val score = item.getValue("scores").jsonArray.first().jsonObject
        val variants = listOf(
            "legacy_total_score" to JsonPrimitive(1),
            "legacy_total_score" to JsonNull,
            "best_id" to JsonPrimitive(123),
            "legacy_score_id" to JsonPrimitive(123),
            "current_user_attributes" to buildJsonObject { put("pin", 1) },
            "rank" to JsonPrimitive("unexpected"),
            "type" to JsonPrimitive("unexpected"),
            "max_combo" to JsonPrimitive(2147483648L),
        )
        for ((name, value) in variants) {
            val changedScore = JsonObject(score + (name to value))
            val changedItem = JsonObject(item + ("scores" to JsonArray(listOf(changedScore))))
            val changedRoot = JsonObject(root + ("playlist_items" to JsonArray(listOf(changedItem))))
            val result = GetRoomEventsResponseSchemaValidator.validate(changedRoot.toString())
            assertTrue(!result.isValid || result.warnings.isNotEmpty(), "Expected validation failure for $name=$value")
        }
    }

    @Test
    fun `score id mismatch fails parsing`() {
        val root = Json.parseToJsonElement(body).jsonObject
        val item = root.getValue("playlist_items").jsonArray.first().jsonObject
        val score = item.getValue("scores").jsonArray.first().jsonObject
        val changedScore = JsonObject(score + ("solo_score_id" to JsonPrimitive(1)))
        val changedItem = JsonObject(item + ("scores" to JsonArray(listOf(changedScore))))
        val changedRoot = JsonObject(root + ("playlist_items" to JsonArray(listOf(changedItem))))
        assertFails { parser.parse(changedRoot.toString(), 100, 0) }
    }

    @Test
    fun `unknown keys fail validation in both score statistics objects`() {
        val root = Json.parseToJsonElement(body).jsonObject
        val item = root.getValue("playlist_items").jsonArray.first().jsonObject
        val score = item.getValue("scores").jsonArray.first().jsonObject
        for (key in listOf("statistics", "maximum_statistics")) {
            val changedStats = JsonObject(score.getValue(key).jsonObject + ("unknown_counter" to JsonPrimitive(1)))
            val changedScore = JsonObject(score + (key to changedStats))
            val changedItem = JsonObject(item + ("scores" to JsonArray(listOf(changedScore))))
            val changedRoot = JsonObject(root + ("playlist_items" to JsonArray(listOf(changedItem))))
            val result = GetRoomEventsResponseSchemaValidator.validate(changedRoot.toString())
            assertTrue(!result.isValid || result.warnings.isNotEmpty(), "Expected validation failure for $key")
        }
    }

    @Test
    fun `empty teams array validates and remains an array when parsed`() {
        val root = Json.parseToJsonElement(body).jsonObject
        val item = root.getValue("playlist_items").jsonArray.first().jsonObject
        val details = item.getValue("details").jsonObject
        fun withTeams(teams: JsonArray): String {
            val updatedDetails = JsonObject(details + ("teams" to teams))
            val updatedItem = JsonObject(item + ("details" to updatedDetails))
            return JsonObject(root + ("playlist_items" to JsonArray(listOf(updatedItem)))).toString()
        }
        val empty = withTeams(JsonArray(emptyList()))
        val result = GetRoomEventsResponseSchemaValidator.validate(empty)
        assertTrue(result.isValid && result.warnings.isEmpty(), (result.errors + result.warnings).toString())
        assertEquals(JsonArray(emptyList()), parser.parse(empty, 100, 0).items.single().teams)
        assertFalse(GetRoomEventsResponseSchemaValidator.validate(withTeams(JsonArray(listOf(JsonPrimitive("red"))))).isValid)
    }

    @Test
    fun `known mod settings validate in events and room snapshots`() {
        val mods = JsonArray(listOf(
            buildJsonObject { put("acronym", "DA"); putJsonObject("settings") { put("circle_size", 1.5); put("approach_rate", 10.5) } },
            buildJsonObject { put("acronym", "EZ"); putJsonObject("settings") { put("retries", 0) } },
            buildJsonObject { put("acronym", "RD"); putJsonObject("settings") { put("seed", 1152954338) } },
            buildJsonObject { put("acronym", "RD"); putJsonObject("settings") { put("seed", 10110); put("angle_sharpness", 8.9) } },
            buildJsonObject { put("acronym", "MG"); putJsonObject("settings") { put("attraction_strength", 0.8) } },
            buildJsonObject { put("acronym", "CO"); putJsonObject("settings") { put("coverage", 0.6) } },
            buildJsonObject { put("acronym", "BR"); putJsonObject("settings") { put("spin_speed", 7.5) } },
            buildJsonObject { put("acronym", "HD"); putJsonObject("settings") { put("only_fade_approach_circles", true) } },
            buildJsonObject { put("acronym", "NS"); putJsonObject("settings") { put("hidden_combo_count", 0) } },
            buildJsonObject { put("acronym", "FL"); putJsonObject("settings") { put("size_multiplier", 1.5) } },
            buildJsonObject { put("acronym", "WG"); putJsonObject("settings") { put("strength", 1.200000017881392) } },
            buildJsonObject { put("acronym", "AD"); putJsonObject("settings") { put("scale", 5.5); put("style", "4") } },
            buildJsonObject { put("acronym", "AD"); putJsonObject("settings") { put("style", 8) } },
            buildJsonObject { put("acronym", "MU"); putJsonObject("settings") { put("mute_combo_count", 0); put("affects_hit_sounds", false) } },
            buildJsonObject { put("acronym", "BM"); putJsonObject("settings") { put("max_cursor_size", 15); put("max_size_combo_count", 35) } },
            buildJsonObject { put("acronym", "GR"); putJsonObject("settings") { put("start_scale", 0.99) } },
            buildJsonObject { put("acronym", "FL"); putJsonObject("settings") { put("combo_based_size", false) } },
            buildJsonObject { put("acronym", "CL"); putJsonObject("settings") {
                put("fade_hit_circle_early", false); put("always_play_tail_sample", false); put("no_slider_head_accuracy", false); put("classic_health", false)
            } },
            buildJsonObject { put("acronym", "AC"); putJsonObject("settings") { put("minimum_accuracy", 0.95) } },
            buildJsonObject { put("acronym", "MU"); putJsonObject("settings") { put("inverse_muting", true); put("enable_metronome", false) } },
            buildJsonObject { put("acronym", "MU"); putJsonObject("settings") { put("inverse_muting", 1); put("enable_metronome", 0); put("affects_hit_sounds", 1) } },
            buildJsonObject { put("acronym", "TP"); putJsonObject("settings") { put("metronome", false) } },
            buildJsonObject { put("acronym", "SR"); putJsonObject("settings") {
                put("one_third_conversion", true); put("one_sixth_conversion", false); put("one_eighth_conversion", true)
            } },
            buildJsonObject { put("acronym", "CL"); putJsonObject("settings") { put("classic_note_lock", false) } },
            buildJsonObject { put("acronym", "MR"); putJsonObject("settings") { put("reflection", "1") } },
            buildJsonObject { put("acronym", "MR"); putJsonObject("settings") { put("reflection", 2) } },
            buildJsonObject { put("acronym", "BR"); putJsonObject("settings") { put("direction", 1) } },
            buildJsonObject { put("acronym", "BR"); putJsonObject("settings") { put("direction", "1") } },
            buildJsonObject { put("acronym", "AC"); putJsonObject("settings") { put("accuracy_judge_mode", 1) } },
            buildJsonObject { put("acronym", "AC"); putJsonObject("settings") { put("accuracy_judge_mode", "1") } },
            buildJsonObject { put("acronym", "FL"); putJsonObject("settings") { put("follow_delay", 240.5) } },
            buildJsonObject { put("acronym", "DP"); putJsonObject("settings") { put("show_approach_circles", false) } },
            buildJsonObject { put("acronym", "DP"); putJsonObject("settings") { put("show_approach_circles", 1) } },
            buildJsonObject { put("acronym", "DT"); putJsonObject("settings") { put("adjust_pitch", 0) } },
            buildJsonObject { put("acronym", "DT"); putJsonObject("settings") { put("adjust_pitch", 1) } },
            buildJsonObject { put("acronym", "GR"); putJsonObject("settings") { put("start_size", 1) } },
            buildJsonObject { put("acronym", "DA"); putJsonObject("settings") { put("hard_rock_offsets", true) } },
            buildJsonObject { put("acronym", "DA"); putJsonObject("settings") { put("scroll_speed", 0.35) } },
            buildJsonObject { put("acronym", "SD"); putJsonObject("settings") { put("fail_on_slider_tail", true) } },
            buildJsonObject { put("acronym", "PF"); putJsonObject("settings") { put("require_perfect_hits", true) } },
            buildJsonObject { put("acronym", "RP"); putJsonObject("settings") { put("repulsion_strength", 1) } },
            buildJsonObject { put("acronym", "RX"); putJsonObject("settings") { put("perfect_timing", true) } },
            buildJsonObject { put("acronym", "DP"); putJsonObject("settings") { put("max_depth", 70.5) } },
            buildJsonObject { put("acronym", "SD"); putJsonObject("settings") { put("restart", true) } },
        ))
        for ((resource, validate) in listOf(
            "/osu/lazer-room-events.json" to GetRoomEventsResponseSchemaValidator::validate,
            "/osu/lazer-room.json" to GetRoomResponseSchemaValidator::validate,
        )) {
            val root = Json.parseToJsonElement(checkNotNull(javaClass.getResource(resource)).readText()).jsonObject
            val playlistKey = if (resource.contains("events")) "playlist_items" else "playlist"
            val item = root.getValue(playlistKey).jsonArray.first().jsonObject
            val updatedItem = JsonObject(item + ("required_mods" to mods))
            val updatedRoot = JsonObject(root + (playlistKey to JsonArray(listOf(updatedItem))))
            val result = validate(updatedRoot.toString())
            assertTrue(result.isValid && result.warnings.isEmpty(), (result.errors + result.warnings).toString())
            for (invalidFlag in listOf(JsonPrimitive("true"), JsonPrimitive(2))) {
                val invalidMods = JsonArray(listOf(buildJsonObject {
                    put("acronym", "SR"); putJsonObject("settings") { put("one_third_conversion", invalidFlag) }
                }))
                val invalidItem = JsonObject(item + ("required_mods" to invalidMods))
                val invalidRoot = JsonObject(root + (playlistKey to JsonArray(listOf(invalidItem))))
                assertFalse(validate(invalidRoot.toString()).isValid)
            }
        }
    }

    @Test
    fun `captured response passes schema and parses linked scores and mods`() {
        val validation = GetRoomEventsResponseSchemaValidator.validate(body)
        assertTrue(validation.isValid && validation.warnings.isEmpty(), (validation.errors + validation.warnings).toString())
        val page = parser.parse(body, 100, 0)
        assertEquals(10, page.lastEventId)
        assertEquals(1001, page.events.single().playlistItemId)
        assertEquals(9_000_000_001, page.scores.single().id)
        assertEquals(page.scores.single().id, page.scoreMods.first().scoreId)
        assertTrue(page.scoreMods.any { it.settings != null })
        assertTrue(page.beatmaps.isNotEmpty())
    }

    @Test
    fun `unknown fields and missing required fields fail validation`() {
        val root = Json.parseToJsonElement(body).jsonObject
        val extra = JsonObject(root + ("unexpected" to JsonPrimitive(true))).toString()
        val extraResult = GetRoomEventsResponseSchemaValidator.validate(extra)
        assertTrue(extraResult.warnings.isNotEmpty() || !extraResult.isValid)
        val noEvents = JsonObject(root - "events").toString()
        assertFalse(GetRoomEventsResponseSchemaValidator.validate(noEvents).isValid)
        val score = root["playlist_items"]!!.jsonArray.first().jsonObject["scores"]!!.jsonArray.first().jsonObject
        val stats = score["statistics"]!!.jsonObject
        val unexpectedStats = JsonObject(stats + ("new_stat" to JsonPrimitive(1)))
        val updatedScore = JsonObject(score + ("statistics" to unexpectedStats))
        val item = root["playlist_items"]!!.jsonArray.first().jsonObject
        val updatedItem = JsonObject(item + ("scores" to JsonArray(listOf(updatedScore))))
        val updatedRoot = JsonObject(root + ("playlist_items" to JsonArray(listOf(updatedItem))))
        val result = GetRoomEventsResponseSchemaValidator.validate(updatedRoot.toString())
        assertTrue(result.warnings.isNotEmpty() || !result.isValid)
        val firstEvent = root["events"]!!.jsonArray.first().jsonObject
        val newEvent = JsonObject(firstEvent + ("event_type" to JsonPrimitive("new_event")))
        val newEventRoot = JsonObject(root + ("events" to JsonArray(listOf(newEvent))))
        assertFalse(GetRoomEventsResponseSchemaValidator.validate(newEventRoot.toString()).isValid)
    }

    @Test
    fun `parser rejects mismatched identity and non advancing cursor`() {
        assertFails { parser.parse(body, 101, 0) }
        assertFails { parser.parse(body, 100, 10) }
    }

    @Test
    fun `room snapshot validates and includes unplayed playlist items`() {
        val roomBody = checkNotNull(javaClass.getResource("/osu/lazer-room.json")).readText()
        val validation = GetRoomResponseSchemaValidator.validate(roomBody)
        assertTrue(validation.isValid && validation.warnings.isEmpty(), (validation.errors + validation.warnings).toString())
        val page = parser.parse(body, 100, 0)
        val snapshot = LazerRoomSnapshotParser().parse(roomBody, page.room)
        assertEquals(listOf(1001L, 1002L), snapshot.items.map { it.id })
        assertEquals(null, snapshot.items.last().roomType)
        val json = Json.parseToJsonElement(roomBody).jsonObject
        val changed = JsonObject(json + ("new_field" to JsonPrimitive(true)))
        val result = GetRoomResponseSchemaValidator.validate(changed.toString())
        assertTrue(result.warnings.isNotEmpty() || !result.isValid)
    }
}
