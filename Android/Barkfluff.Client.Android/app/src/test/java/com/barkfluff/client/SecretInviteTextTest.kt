package com.barkfluff.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SecretInviteTextTest {

    @Test
    fun blankGreetingLeavesNoArgumentSoTheLinePrintsWithoutGreeting() {
        assertNull(SecretInviteText.greetingArgument(""))
        assertNull(SecretInviteText.greetingArgument("  \n\t "))
    }

    @Test
    fun greetingIsShownAsOneTrimmedLine() {
        assertEquals("Привет! Как дела?", SecretInviteText.greetingArgument("  Привет!\n   Как   дела? \n"))
    }
}
