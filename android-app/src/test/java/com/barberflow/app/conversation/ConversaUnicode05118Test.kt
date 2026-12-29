package com.barberflow.app.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversaUnicode05118Test {
    @Test(timeout = 30_000)
    fun `parseClientName and extractFirstName accept supplementary letters and combining marks`() {
        assertEquals("𝐌𝐚𝐫𝐢𝐚", parseClientName("𝐌𝐚𝐫𝐢𝐚"))
        assertEquals("𝐌𝐚𝐫𝐢𝐚", extractFirstName("𝐌𝐚𝐫𝐢𝐚"))
        assertEquals("𝐌𝐚𝐫𝐢𝐚", extractFirstName("𝐌𝐚𝐫𝐢𝐚\u2009Silva"))
        assertEquals("Oi𝐌𝐚𝐫𝐢𝐚", parseClientName("oi𝐌𝐚𝐫𝐢𝐚"))
        assertEquals("\uD801\uDC00\uD801\uDC29", parseClientName("\uD801\uDC28\uD801\uDC29"))
        assertEquals("J\u0301o", parseClientName("J\u0301o"))
        assertEquals("J\u0301o", extractFirstName("J\u0301o"))
        assertEquals("J\u0301o", trimStartToFirstLetter("\u0301J\u0301o"))
    }

    @Test(timeout = 30_000)
    fun `name parsers enforce code point bounds and reject digits or marks`() {
        assertNull(parseClientName("𝐌"))
        assertNull(extractFirstName("𝐌"))
        val twentyOneBold = "𝐌".repeat(21)
        assertEquals(twentyOneBold, parseClientName(twentyOneBold))
        assertNull(parseClientName("𝐌".repeat(41)))
        assertNull(parseClientName("123"))
        assertNull(parseClientName("\uD835\uDFCF\uD835\uDFD0"))
        assertNull(extractFirstName("\uD835\uDFCF\uD835\uDFD0"))
        assertNull(parseClientName("\u0301\u0301"))
        assertNull(extractFirstName("\u0301\u0301"))
        assertNull(parseClientName("\u0301oi"))
    }

    @Test(timeout = 30_000)
    fun `menuOptionNumber handles unicode spaces inside and around option text`() {
        assertEquals(1, menuOptionNumber("1\u3000"))
        assertEquals(1, menuOptionNumber("\u20091"))
        assertEquals(1, menuOptionNumber("*1\u2003*"))
        assertEquals(1, menuOptionNumber("*\u00851\u205F*"))
        assertEquals(2, menuOptionNumber("opção\u30002"))
        assertNull(menuOptionNumber("1\u3000hora"))
    }

    @Test(timeout = 30_000)
    fun `parseClientName parseTypedTime engine handle and normalize accept unicode spaces`() {
        assertEquals("Ana Maria", parseClientName("Ana\u2009Maria"))
        assertEquals("Ana Maria", parseClientName("\u0085Ana\u3000Maria\u205F"))
        assertEquals("15:00", parseTypedTime("15:00\u00A0"))
        assertEquals("15:00", parseTypedTime("\u008515:00\u3000"))
        assertNull(parseTypedTime("15:00\u2009hora"))

        val engine = ConversationEngine()
        val menu = engine.handle(Session(step = Step.DATE), "\u3000menu\u3000")
        assertEquals(Step.SERVICE, menu.session.step)
        assertEquals("greeting", menu.messageKey)

        val service = engine.handle(Session(step = Step.SERVICE), "\u3000Corte\u0085")
        assertEquals("Corte", service.session.service)

        val pro = engine.handle(Session(step = Step.PROFESSIONAL), "\u2009Rafa\u205F")
        assertEquals("Rafa", pro.session.professional)

        val blank = engine.handle(Session(step = Step.DATE), "\u3000\u2009\u0085\u205F")
        assertTrue(blank.unrecognizedInput)

        assertEquals("menu", normalizeConversationText("\u3000menu\u3000"))
        assertEquals(
            "falar com atendente",
            normalizeConversationText("\u2009Falar\u3000com\u2003atendente\u0085"),
        )
    }
}
