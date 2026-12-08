package osu.mps.data

import org.jetbrains.exposed.sql.max
import org.jetbrains.exposed.sql.transactions.transaction

data class LazerRoomMaxIds(val roomId: Long?, val queueRoomId: Long?) {
    val maxId: Long? get() = listOfNotNull(roomId, queueRoomId).maxOrNull()
}

class LazerRoomProgressRepository {
    fun getMaxIds(): LazerRoomMaxIds = transaction {
        val roomMax = LazerRoomTable.id.max()
        val queueMax = LazerRoomParserQueueTable.roomId.max()
        LazerRoomMaxIds(
            roomId = LazerRoomTable.select(roomMax).single()[roomMax],
            queueRoomId = LazerRoomParserQueueTable.select(queueMax).single()[queueMax],
        )
    }
}
