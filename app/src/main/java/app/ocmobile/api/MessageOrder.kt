package app.ocmobile.api

/** Chronological order from real V2 timestamps, with ids only as a stable tie-breaker. */
object MessageOrder {
    fun key(created: Long, id: String): Pair<Long, String> = created to id

    fun compare(a: Pair<Long, String>, b: Pair<Long, String>): Int {
        val byTime = a.first.compareTo(b.first)
        return if (byTime != 0) byTime else a.second.compareTo(b.second)
    }

    fun <T> sorted(items: List<T>, key: (T) -> Pair<Long, String>): List<T> =
        items.sortedWith { a, b -> compare(key(a), key(b)) }

    /** Optimistic messages keep their place; a server copy of the same message replaces the draft. */
    fun <T> merge(locals: Collection<T>, incoming: List<T>, key: (T) -> Pair<Long, String>, same: (T, T) -> Boolean): List<T> {
        val result = ArrayList<T>()
        sorted(incoming + locals, key).forEach { item ->
            if (result.none { kept -> same(kept, item) }) result.add(item)
        }
        return result
    }

    fun <T> mergeOne(local: T, incoming: List<T>, key: (T) -> Pair<Long, String>, same: (T, T) -> Boolean): List<T> =
        merge(listOf(local), incoming, key, same)
}
