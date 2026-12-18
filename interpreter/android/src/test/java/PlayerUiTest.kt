package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class PlayerUiTest {
    @Test fun onlyActionableLinksLightUp() {
        assertFalse(openState(" ",false,"","",false).enabled)
        assertFalse(openState("x",true,"","",false).enabled)
        assertFalse(openState("x",false,"x","",false).enabled)
        assertEquals(OpenState.READY,openState("y",false,"x","",false))
        assertEquals(OpenState.RETRY,openState("x",false,"x","x",false))
        assertEquals(OpenState.RELOAD,openState("x",false,"x","",true))
    }
    @Test fun formatDuration() {
        assertEquals("00:00",mediaTime(0))
        assertEquals("01:02",mediaTime(62999))
        assertEquals("1:02:03",mediaTime(3723000))
    }
}
