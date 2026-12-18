package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class GoSessionTest {
    @Test fun persistsAcrossTasksAndReopensButSeparatesParts() {
        val saved = mutableMapOf<String,String>()
        fun session(clip: Clip) = GoSession.resolve(clip,{ saved[it] },{ k,v -> saved[k] = v })
        val first = Clip("BV1",123,"part one")
        val id = session(first)
        assertEquals(id,session(first.copy(title="changed")))
        assertNotEquals(id,session(first.copy(cid=456)))
        assertNotEquals(id,session(first.copy(id="BV2")))
        assertEquals(id,session(first))
        assertEquals(3,saved.size)
    }
}
