package eu.magicsk.transi.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StableIdsTest {
    @Test
    fun keysKeepTheirIdsWhateverTheOrder() {
        val ids = StableIds()
        ids.update(listOf("stop 1", "stop 2", "stop 3"))
        val first = listOf("stop 1", "stop 2", "stop 3").map { ids[it] }

        val retired = ids.update(listOf("stop 3", "stop 1", "stop 2"))

        assertEquals(emptySet<Int>(), retired)
        assertEquals(first, listOf("stop 1", "stop 2", "stop 3").map { ids[it] })
    }

    @Test
    fun aKeyThatLeftRetiresItsIdForGood() {
        val ids = StableIds()
        ids.update(listOf("stop 1", "stop 2"))
        val gone = ids["stop 1"]!!

        val retired = ids.update(listOf("stop 2", "stop 9"))

        assertEquals(setOf(gone), retired)
        assertNull(ids["stop 1"])
        assertNotEquals(gone, ids["stop 9"])
        // Back on screen, it is a new item, not the one TalkBack may still point at.
        ids.update(listOf("stop 1"))
        assertNotEquals(gone, ids["stop 1"])
    }
}
