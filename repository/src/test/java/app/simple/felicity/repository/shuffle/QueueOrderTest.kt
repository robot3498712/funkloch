package app.simple.felicity.repository.shuffle

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueOrderTest {
    @Test
    fun shuffleAnchorsTheSelectedOccurrence() {
        val tracks = listOf("a", "b", "a", "a")
        val order = Shuffle.shuffledIndices(tracks, 2) { it }
        assertEquals(2, order.first())
        assertEquals(tracks.indices.toList(), order.sorted())
    }

    @Test
    fun editsPreserveOriginalOrderOfUntouchedOccurrences() {
        val order = listOf(2, 0, 3, 1)
        assertEquals(listOf(1, 2, 0), Shuffle.editedIndices(order, 1, null, false))
        assertEquals(listOf(2, 3, 0, 4, 1), Shuffle.editedIndices(order, null, 1, false))
        assertEquals(listOf(2, 0, 3, 1, 4), Shuffle.editedIndices(order, null, 4, true))
        assertEquals(listOf(1, 2, 3, 0), Shuffle.editedIndices(order, 1, 2, false))
        assertEquals(listOf(0, 2, 1, 3), Shuffle.editedIndices(order, 3, 0, false))
    }
}
