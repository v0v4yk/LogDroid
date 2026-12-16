package org.logdroid.app

internal class DragSelection(
    private val anchor: Int,
    anchorEvent: Event,
    private val selected: MutableMap<Long, Event>,
    private val initial: Map<Long, Event>
) {
    private val visited = mutableMapOf(anchor to anchorEvent)
    private var endpoint = anchor

    init {
        selected[anchorEvent.id] = anchorEvent
    }

    fun extend(target: Int, load: (Int) -> Event?): Boolean {
        while (endpoint != target) {
            val next = endpoint + if (target > endpoint) 1 else -1
            if (kotlin.math.abs(next - anchor) < kotlin.math.abs(endpoint - anchor)) {
                val removed = visited.getValue(endpoint)
                if (removed.id !in initial) selected.remove(removed.id)
            } else {
                val event = visited[next] ?: load(next)?.also { visited[next] = it } ?: return false
                selected[event.id] = event
            }
            endpoint = next
        }
        return true
    }

}
