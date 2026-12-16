package org.logdroid.app

import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Test

class DragSelectionTest {
    private val page = EventPages("test", emptyFlow())
    private fun event(position: Int) = Event(position * 11L, 0, 0, 0, "", "INFO", "test")

    @Test
    fun reversingRangePreservesPreviouslySelectedRows() {
        val earlier = event(5)
        val drag = DragSelection(page, 3, event(3), mapOf(earlier.id to earlier))
        assertTrue(drag.extend(6, ::event))
        assertEquals(setOf(33L, 44L, 55L, 66L), drag.selection().keys)

        assertTrue(drag.extend(1, ::event))
        assertEquals(setOf(11L, 22L, 33L, 55L), drag.selection().keys)
    }

    @Test
    fun rangeWaitsForUnloadedRowsAndUsesPreviouslyVisitedRows() {
        val drag = DragSelection(page, 2, event(2), emptyMap())
        assertFalse(drag.extend(6) { index -> event(index).takeUnless { index == 4 } })
        assertEquals(setOf(22L, 33L), drag.selection().keys)

        assertTrue(drag.extend(6, ::event))
        assertEquals(setOf(22L, 33L, 44L, 55L, 66L), drag.selection().keys)
        assertTrue(drag.extend(3) { null })
        assertEquals(setOf(22L, 33L), drag.selection().keys)
    }
}
