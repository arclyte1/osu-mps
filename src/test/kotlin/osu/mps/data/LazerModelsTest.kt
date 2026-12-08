package osu.mps.data

import kotlinx.serialization.json.Json
import org.postgresql.util.PGobject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith

class LazerModelsTest {
    @Test
    fun `uint2 preserves both halves and rejects overflow`() {
        val column = UInt2AsIntColumnType()
        for (value in listOf(0, 32767, 32768, 65535)) {
            assertEquals(value, column.valueFromDB(column.notNullValueToDB(value)))
        }
        assertFailsWith<IllegalArgumentException> { column.notNullValueToDB(65536) }
        assertFailsWith<IllegalArgumentException> { column.notNullValueToDB(-1) }
    }
    @Test
    fun `jsonb preserves mod settings and statistics`() {
        val json = Json.parseToJsonElement("""{"speed_change":1.2,"adjust_pitch":true,"other":{"value":3}}""")
        val column = JsonbColumnType()
        val databaseValue = assertIs<PGobject>(column.notNullValueToDB(json))

        assertEquals("JSONB", column.sqlType())
        assertEquals("jsonb", databaseValue.type)
        assertEquals(json, column.valueFromDB(databaseValue))
        assertEquals(json, column.valueFromDB(json.toString()))
    }

    @Test
    fun `score and mod keys preserve distinct attempts and array positions`() {
        assertEquals(
            listOf(LazerScoreTable.roomId, LazerScoreTable.playlistItemId, LazerScoreTable.id),
            LazerScoreTable.primaryKey.columns.toList(),
        )
        assertEquals(
            listOf(LazerScoreModTable.roomId, LazerScoreModTable.playlistItemId, LazerScoreModTable.scoreId, LazerScoreModTable.position),
            LazerScoreModTable.primaryKey.columns.toList(),
        )
        assertEquals(
            listOf(LazerPlaylistItemModTable.playlistItemId, LazerPlaylistItemModTable.kind, LazerPlaylistItemModTable.position),
            LazerPlaylistItemModTable.primaryKey.columns.toList(),
        )
    }
}
