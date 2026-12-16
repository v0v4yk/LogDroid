package org.logdroid.app

internal class DragSelection(
    val page: EventPages,
    private val anchor: Int,
    anchorEvent: Event,
    private val initial: Map<Long, Event>
) {
    private val visited = mutableMapOf(anchor to anchorEvent)
    var endpoint = anchor
        private set

    fun extend(target: Int, load: (Int) -> Event?): Boolean {
        while (endpoint != target) {
            val next = endpoint + if (target > endpoint) 1 else -1
            if (next !in visited) visited[next] = load(next) ?: return false
            endpoint = next
        }
        return true
    }

    fun selection(): Map<Long, Event> = initial + (minOf(anchor, endpoint)..maxOf(anchor, endpoint))
        .associate { position -> visited.getValue(position).let { it.id to it } }
}
