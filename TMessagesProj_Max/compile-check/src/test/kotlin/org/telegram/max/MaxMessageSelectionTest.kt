package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxMessageSelectionTest {
    @Test fun selectsOnlyPositiveServerIds() {
        val selection = MaxMessageSelection()
        assertFalse(selection.toggle(0))
        assertFalse(selection.toggle(-1))
        assertFalse(selection.contains(-1))
        assertTrue(selection.toggle(42))
        assertTrue(selection.contains(42))
        assertEquals(listOf(42L), selection.ids)
    }

    @Test fun enforcesLimitAndAllowsRemovalAtLimit() {
        val selection = MaxMessageSelection()
        for (id in 1L..100L) assertTrue(selection.toggle(id))
        assertEquals(100, selection.count)
        assertFalse(selection.toggle(101))
        assertFalse(selection.toggle(1))
        assertTrue(selection.toggle(101))
        assertEquals(100, selection.count)
    }

    @Test fun retainAvailableRemovesMissingAndLocalIdsAndClearEmpties() {
        val selection = MaxMessageSelection()
        selection.toggle(1)
        selection.toggle(2)
        selection.toggle(3)
        selection.retainAvailable(listOf(2L, -3L, 4L))
        assertEquals(listOf(2L), selection.ids)
        selection.clear()
        assertEquals(0, selection.count)
        assertTrue(selection.ids.isEmpty())
    }
}
