package osu.mps.core.ratelimiter

/** Smooth weighted round-robin: sustained traffic follows each endpoint's configured capacity. */
internal class WeightedEndpointSelector<T>(private val endpoints: List<Pair<T, Int>>) {
    private val current = LongArray(endpoints.size)
    private val total = endpoints.sumOf { it.second.toLong() }

    init {
        require(endpoints.isNotEmpty() && endpoints.all { it.second > 0 })
    }

    @Synchronized
    fun next(): T {
        var best = 0
        for (index in endpoints.indices) {
            current[index] += endpoints[index].second
            if (current[index] > current[best]) best = index
        }
        current[best] -= total
        return endpoints[best].first
    }
}
