package osu.mps.osu

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assume.assumeTrue
import osu.mps.osu.parser.LazerRoomParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Optional validation of locally captured queue responses; the capture is not committed. */
class CapturedRoomErrorsTest {
    @Test
    fun `captured error responses validate and parse`() {
        val path = System.getenv("OSU_MPS_CAPTURED_ROOM_ERRORS")
        assumeTrue("Set OSU_MPS_CAPTURED_ROOM_ERRORS to run against captured responses", path != null)
        val records = Json.parseToJsonElement(File(path!!).readText().trimStart('\uFEFF')).jsonArray
        assertTrue(records.isNotEmpty(), "No captured responses")
        for (record in records) {
            val obj = record.jsonObject
            val id = obj.getValue("room_id").jsonPrimitive.long
            val body = obj.getValue("response").toString()
            val validation = GetRoomEventsResponseSchemaValidator.validate(body)
            assertTrue(validation.isValid && validation.warnings.isEmpty(), "Room $id: ${(validation.errors + validation.warnings)}")
            LazerRoomParser(1).parse(body, id, 0)
        }
    }
}
