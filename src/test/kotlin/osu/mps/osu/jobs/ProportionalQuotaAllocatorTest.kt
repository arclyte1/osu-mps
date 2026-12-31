package osu.mps.osu.jobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.random.Random

class ProportionalQuotaAllocatorTest {
    @Test
    fun `allocates proportionally and uses spare capacity`() {
        val allocator = ProportionalQuotaAllocator()
        assertEquals(30 to 60, allocator.allocate(90, 100, 200))
        assertEquals(5 to 85, allocator.allocate(90, 5, 200))
        assertEquals(72 to 648, allocator.allocate(720, 764, 350_868))
        assertEquals(40 to 2, allocator.allocate(90, 40, 2))
        assertEquals(0 to 20, allocator.allocate(90, 0, 20))
        assertEquals(0 to 0, allocator.allocate(0, 10, 10))
    }

    @Test
    fun `both sides make progress and single slots follow the ratio over time`() {
        val allocator = ProportionalQuotaAllocator()
        assertEquals(89 to 1, allocator.allocate(90, 1_000_000, 1))
        val slots = List(100) { allocator.allocate(1, 1, 3) }
        assertEquals(25, slots.sumOf { it.first })
        assertEquals(75, slots.sumOf { it.second })
        assertTrue(slots.all { it.first + it.second == 1 })
    }

    @Test
    fun `never exceeds capacity or available work`() {
        val random = Random(42)
        val allocator = ProportionalQuotaAllocator()
        repeat(5_000) {
            val capacity = random.nextInt(0, 181)
            val stableDemand = random.nextLong(0, 10_000)
            val lazerDemand = random.nextLong(0, 10_000)
            val (stable, lazer) = allocator.allocate(capacity, stableDemand, lazerDemand)
            assertTrue(stable >= 0 && lazer >= 0)
            assertTrue(stable.toLong() <= stableDemand && lazer.toLong() <= lazerDemand)
            assertEquals(minOf(capacity.toLong(), stableDemand + lazerDemand), (stable + lazer).toLong())
            if (capacity >= 2 && stableDemand > 0 && lazerDemand > 0) assertTrue(stable > 0 && lazer > 0)
        }
    }
}
