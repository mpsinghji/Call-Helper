package com.callhandler.service.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCommandTest {

    @Test
    fun ambiguousWords_ignoredInPartial_acceptedInFinal() {
        val ambiguous = listOf("yes", "yeah", "okay", "ok", "hello", "ans")
        for (phrase in ambiguous) {
            assertNull("Partial '$phrase' must not auto-answer", VoiceCommand.fromPhrase(phrase, isPartial = true))
            assertEquals("Final '$phrase' should match ANSWER", VoiceCommand.ANSWER, VoiceCommand.fromPhrase(phrase, isPartial = false))
        }
    }

    @Test
    fun explicitCommands_matchImmediatelyEvenInPartial() {
        assertEquals(VoiceCommand.ANSWER, VoiceCommand.fromPhrase("answer", isPartial = true))
        assertEquals(VoiceCommand.ANSWER, VoiceCommand.fromPhrase("pick up", isPartial = true))
        assertEquals(VoiceCommand.SPEAKER, VoiceCommand.fromPhrase("speakerphone", isPartial = true))
        assertEquals(VoiceCommand.SPEAKER, VoiceCommand.fromPhrase("put on speaker", isPartial = true))
        assertEquals(VoiceCommand.REJECT, VoiceCommand.fromPhrase("reject", isPartial = true))
        assertEquals(VoiceCommand.REJECT, VoiceCommand.fromPhrase("hang up", isPartial = true))
        assertEquals(VoiceCommand.SILENT, VoiceCommand.fromPhrase("silent", isPartial = true))
        assertEquals(VoiceCommand.SILENT, VoiceCommand.fromPhrase("mute call", isPartial = true))
    }
}
