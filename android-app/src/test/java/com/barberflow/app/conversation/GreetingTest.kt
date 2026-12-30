package com.barberflow.app.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pedido do dono (30/12/2026): "opa" e "e aí" não são nome de serviço. */
class GreetingTest {
    private val services = listOf("Corte", "Escova", "Manicure", "Pedicure", "Dia de beleza").map { NamedOption(it, it) }
    private val people = listOf("Ana Souza", "Bia", "Tatiana", "Valéria", "Flor").map { NamedOption(it, it) } +
        NamedOption(ANY_PROFESSIONAL_ID, "Qualquer disponível")

    @Test fun `a greeting alone is never a search`() {
        val greetings = listOf(
            "opa", "Opaaa!", "e aí", "E aí?", "eai", "oi", "oie", "oiê", "Oiii", "olá", "bom dia", "Bom dia!!", "boa tarde", "boa noite", "tudo bem?",
            "Opa, tudo bem?", "oi, tudo bom com você?", "oi amiga", "bom dia a todos", "tá aí?", "Boa noite, tá aí?", "tem alguém aí?", "alô",
            "valeu", "Valeu!!", "obrigada", "muito obrigada", "obg", "tchau", "opa 😊", "blz?",
        )
        for (text in greetings) {
            assertEquals(text, "", splitGreeting(text).rest)
            assertEquals(text, NameSearch.NotASearch, searchService(text, services))
            assertEquals(text, NameSearch.NotASearch, searchProfessional(text, people))
        }
        assertEquals(Greeting.HELLO, splitGreeting("oi, tudo bem?").whole)
        assertEquals(Greeting.PRESENCE, splitGreeting("oi, tá aí?").whole)
        assertEquals(Greeting.THANKS, splitGreeting("tudo certo, obrigada").whole)
    }

    @Test fun `what comes after the greeting is searched and the robot asks before choosing`() {
        assertEquals(NameSearch.Suggest("Manicure"), searchService("opa, tudo bem? quero marcar uma manicure com a Bia", services))
        assertEquals(NameSearch.Suggest("Manicure"), searchService("oie manicuri", services))
        assertEquals(NameSearch.Options(listOf("Manicure", "Pedicure")), searchService("Opa, quero fazer a unha", services))
        assertEquals(NameSearch.Suggest("Bia"), searchProfessional("opa, a Bia", people))
        assertEquals(NameSearch.NotFound, searchService("opa, quero massagem", services))
        assertEquals(NameSearch.NotASearch, searchService("❌ opa manicure", services))
    }

    @Test fun `a service or a person with that name wins over the greeting`() {
        assertEquals(NameSearch.Found("Flor"), searchProfessional("Flor", people))
        assertEquals(NameSearch.Suggest("Flor"), searchProfessional("oi, Flor", people))
        assertEquals(NameSearch.Suggest("Dia de beleza"), searchService("beleza?", services))
        assertEquals(NameSearch.Suggest("Valéria"), searchProfessional("Val", people))
    }

    @Test fun `a clear yes a number and a plain word are not greetings`() {
        for (text in listOf("ok", "beleza", "sim", "oi 2", "2", "👍", "amiga", "manicure", "não", "")) assertNull(text, splitGreeting(text).whole)
    }

    @Test fun `a greeting is not a client name`() {
        for (text in listOf("tá aí?", "alô", "hey", "oie", "tchau", "opa, tudo bem?", "oi, amiga", "oi gente", "bom dia a todos")) assertNull(text, parseClientName(text))
        for (name in listOf("Flor", "Linda", "Fala")) assertEquals(name, parseClientName(name))
        assertEquals("Flor", parseClientName("oi, Flor"))
        assertEquals("Maria", parseClientName("Opa, Maria"))
    }
}
