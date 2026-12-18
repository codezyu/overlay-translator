package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecognitionReviewTest {
    @Test fun repeatedDecadeUsesOtherTranscriptWithoutChangingTime() {
        val bad = "But " + List(11) { "in the 1980s" }.joinToString(", ") + "."
        val lines = listOf(Cue(60070,69500,bad), Cue(69830,79356,"Were you a reader?"))
        val alternate = "My secret was that I wasn't very strong, but I was fast."
        val suspect = suspectedLoops(lines).single().copy(alternate=alternate)
        assertEquals("But in the 1980s.",suspect.clean)
        val fixed = applyReview(lines,listOf(suspect),JSONObject("""{"0":"alternate"}"""))
        assertEquals(Cue(60070,69500,alternate),fixed.first())
        assertEquals(lines.last(),fixed.last())
        assertEquals(bad,lines.first().text)
        assertEquals(fixed,applyReview(lines,listOf(suspect),null))
    }

    @Test fun longPairsAreReviewedButRetainedOnNetworkFailure() {
        val raw = "My secret in 1980s America in 1980s America, I was fast."
        val cues = listOf(Cue(0,9500,raw))
        val items = suspectedLoops(cues)
        assertEquals("My secret in 1980s America, I was fast.",items.single().clean)
        assertEquals(cues,applyReview(cues,items,null))
    }

    @Test fun normalEmphasisAndDifferentNumbersSurvive() {
        for (line in listOf("No, no, no!", "真的真的很重要。","in 1980, in 1981, in 1982","谢谢！谢谢！","Yes, yes.")) {
            assertEquals(line,collapseLoops(line))
        }
        assertEquals("当时在美国，后来回家。",collapseLoops("当时在美国，在美国，在美国，后来回家。"))
        assertEquals("We should go.",collapseLoops("We should go, we should go, WE SHOULD GO."))
    }

    @Test fun noInventedSpeechOrUnprovidedAlternatives() {
        val lines = listOf(Cue(0,1000,"One two three, one two three, one two three."))
        val items = suspectedLoops(lines)
        for (answer in listOf("alternate","write something new")) {
            assertTrue(runCatching { applyReview(lines,items,JSONObject().put("0",answer)) }.isFailure)
        }
        assertEquals(lines,applyReview(lines,items,JSONObject().put("0","original")))
        assertEquals("One two three.",applyReview(lines,items,null).single().text)
    }

    @Test fun defaultsDoNotSendLocalOnlyTranscripts() {
        val old = JSONObject(OptionsCodec.encode(DubbingOptions()))
        old.remove("review")
        assertFalse(OptionsCodec.decode(old.toString()).reviewEnabled)
        val go = DubbingOptions(service=TextService.GO,model="default")
        assertTrue(go.reviewEnabled)
        assertEquals("default",go.reviewId)
        assertFalse(go.copy(review=ReviewMode.OFF).reviewEnabled)
        val custom = go.copy(review=ReviewMode.GO,reviewModel="other")
        assertEquals("other",OptionsCodec.decode(OptionsCodec.encode(custom)).reviewId)
    }
}
