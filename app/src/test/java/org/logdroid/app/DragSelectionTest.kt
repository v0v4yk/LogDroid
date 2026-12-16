package org.logdroid.app

import org.junit.Assert.*
import org.junit.Test

class DragSelectionTest {
    private fun event(position: Int) = Event(position * 11L, 0, 0, 0, "", "INFO", "test")

    @Test
    fun reversingRangePreservesPreviouslySelectedRows() {
        val earlier = event(5)
        val initial = mapOf(earlier.id to earlier)
        val selected = initial.toMutableMap()
        val drag = DragSelection(3, event(3), selected, initial)
        assertTrue(drag.extend(6, ::event))
        assertEquals(setOf(33L, 44L, 55L, 66L), selected.keys)

        assertTrue(drag.extend(1, ::event))
        assertEquals(setOf(11L, 22L, 33L, 55L), selected.keys)
    }

    @Test
    fun rangeWaitsForUnloadedRowsAndUsesPreviouslyVisitedRows() {
        val selected = mutableMapOf<Long, Event>()
        val drag = DragSelection(2, event(2), selected, emptyMap())
        assertFalse(drag.extend(6) { index -> event(index).takeUnless { index == 4 } })
        assertEquals(setOf(22L, 33L), selected.keys)

        assertTrue(drag.extend(6, ::event))
        assertEquals(setOf(22L, 33L, 44L, 55L, 66L), selected.keys)
        assertTrue(drag.extend(3) { null })
        assertEquals(setOf(22L, 33L), selected.keys)
    }

    @Test
    fun changesOnlyTheRangeDeltaAcrossPageBoundaries() {
        val earlier = event(97)
        val initial = mapOf(earlier.id to earlier)
        val selected = initial.toMutableMap()
        val drag = DragSelection(47, event(47), selected, initial)
        val loaded = mutableListOf<Int>()

        assertTrue(drag.extend(100) { index -> loaded.add(index); event(index) })
        assertEquals((48..100).toList(), loaded)
        assertEquals(54, selected.size)

        assertTrue(drag.extend(46) { index -> loaded.add(index); event(index) })
        assertEquals(46, loaded.last())
        assertEquals(setOf(event(46).id, event(47).id, earlier.id), selected.keys)

        assertTrue(drag.extend(96) { error("Previously visited rows should stay available") })
        assertEquals((47..97).map { event(it).id }.toSet(), selected.keys)
    }
}
