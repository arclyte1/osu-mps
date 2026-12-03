package osu.mps.data

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.statements.BatchUpsertStatement
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.time.Instant

internal fun String.withoutPostgresNul(): String = replace("\u0000", "")

internal fun String?.toInstantOrNull(): Instant? = this?.let(Instant::parse)

internal fun <T, K> Array<out T>.groupAdjacentBy(key: (T) -> K): List<List<T>> {
    val groups = mutableListOf<MutableList<T>>()
    var previous: K? = null
    for (item in this) {
        val current = key(item)
        if (groups.isEmpty() || current != previous) groups.add(mutableListOf())
        groups.last().add(item)
        previous = current
    }
    return groups
}

internal fun <E> Table.upsertCount(
    items: Array<out E>,
    onUpdateExclude: List<Column<*>>? = null,
    body: BatchUpsertStatement.(E) -> Unit,
): Int {
    if (items.isEmpty()) return 0

    val statement = BatchUpsertStatement(
        table = this,
        onUpdateExclude = onUpdateExclude,
        where = null,
        shouldReturnGeneratedValues = false,
    )
    items.forEach { item ->
        statement.addBatch()
        statement.body(item)
    }
    statement.execute(TransactionManager.current())
    return statement.insertedCount
}
