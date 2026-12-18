package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class DiarizationProgressTest {
    @Test fun nativeSignatureProgressAndCancellation() {
        val seen = mutableListOf<Int>()
        var cancel = false
        val cb = DiarizationProgress({ cancel },{ seen.add(it); Unit })
        val method = cb.javaClass.getMethod("invoke",Integer.TYPE,Integer.TYPE,java.lang.Long.TYPE)
        assertEquals(Int::class.javaObjectType,method.returnType)
        assertEquals(0,method.invoke(cb,1,4,0L))
        val asFunction: (Int,Int,Long) -> Int = cb
        assertEquals(0,asFunction(3,4,0L))
        assertEquals(0,method.invoke(cb,1,0,0L))
        cancel = true
        assertEquals(1,method.invoke(cb,4,4,0L))
        assertEquals(listOf(25,75),seen)
    }
}
