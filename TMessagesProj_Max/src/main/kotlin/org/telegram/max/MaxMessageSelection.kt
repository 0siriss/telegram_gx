package org.telegram.max

/** Tracks selection of persisted server messages. Local/temporary IDs are not selectable. */
class MaxMessageSelection {
    private val selected = LinkedHashSet<Long>()

    val ids: List<Long>
        get() = selected.toList()

    val count: Int
        get() = selected.size

    fun contains(id: Long): Boolean = id > 0 && id in selected

    /** Returns the new selected state; invalid IDs and additions beyond the limit return false. */
    fun toggle(id: Long): Boolean {
        if (id <= 0) return false
        if (id in selected) {
            selected.remove(id)
            return false
        }
        if (selected.size >= MAX_SELECTED) return false
        selected.add(id)
        return true
    }

    fun clear() {
        selected.clear()
    }

    fun retainAvailable(ids: Collection<Long>) {
        val available = ids.asSequence().filter { it > 0 }.toHashSet()
        selected.retainAll(available)
    }

    private companion object {
        const val MAX_SELECTED = 100
    }
}
