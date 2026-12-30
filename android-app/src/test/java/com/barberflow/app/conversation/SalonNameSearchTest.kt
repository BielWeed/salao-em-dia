package com.barberflow.app.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Procurar é flexível, mas só o nome inteiro e único vale como o número. */
class SalonNameSearchTest {
    private fun options(vararg names: String) = names.map { NamedOption(it, it) }
    private val services = options(
        "Corte", "Escova", "Escova progressiva", "Coloração", "Luzes", "Manicure", "Pedicure", "Design de sobrancelha", "Limpeza de pele",
        "Depilação de axila",
    )

    private fun found(id: String) = NameSearch.Found(id)
    private fun suggest(id: String) = NameSearch.Suggest(id)
    private fun list(vararg ids: String) = NameSearch.Options(ids.toList())

    private fun check(expected: NameSearch, vararg texts: String, from: List<NamedOption> = services) {
        for (text in texts) assertEquals("\"$text\"", expected, searchService(text, from))
    }

    @Test fun `the whole name goes straight on`() {
        check(found("Manicure"), "manicure", "MANICURE", "Quero fazer manicure, por favor", "queria marcar uma manicure")
        check(found("Escova progressiva"), "escova progressiva")
        check(found("Design de sobrancelha"), "design de sobrancelha", "design sobrancelha")
        check(found("Coloração"), "coloracao")
    }

    @Test fun `an equal name does not hide the related ones`() {
        check(list("Escova", "Escova progressiva"), "escova", "quero fazer escova")
        val nails = options("Manicure", "Unha", "Unha em gel")
        check(list("Unha", "Unha em gel", "Manicure"), "unha", from = nails.shuffledLast())
        check(list("Unha", "Manicure"), "unha", from = options("Unha", "Manicure"))
    }

    private fun List<NamedOption>.shuffledLast() = drop(1) + first()

    @Test fun `a similar or partial name asks and never chooses alone`() {
        check(suggest("Manicure"), "manicuri", "manicuro")
        check(suggest("Design de sobrancelha"), "sombrancelha", "sobrancelha")
        check(suggest("Escova progressiva"), "progressiva", "alisar", "alisamento")
        check(suggest("Limpeza de pele"), "pele")
        check(suggest("Corte"), "corte masculino", "cortar")
        check(suggest("Manicure"), "unha", from = options("Corte", "Manicure"))
    }

    @Test fun `a related word shows everything registered about it`() {
        check(list("Manicure", "Pedicure"), "unha", "unhas", "quero fazer a unha", "quero fazer as unhas por favor")
        check(list("Manicure", "Pedicure"), "pé e mão", "pe e mao", "manicure e pedicure")
        check(suggest("Pedicure"), "pé", "unha do pé")
        check(suggest("Manicure"), "mão")
        check(list("Corte", "Escova", "Escova progressiva", "Coloração", "Luzes"), "cabelo")
        check(list("Coloração", "Luzes"), "pintar o cabelo")
        check(list("Manicure", "Pedicure"), "pintar a unha")
        check(list("Corte", "Escova", "Escova progressiva", "Coloração", "Luzes", "Manicure"), "manicure e cabelo")
    }

    @Test fun `what is not registered is not found`() {
        check(NameSearch.NotFound, "massagem", "cortesia", "cor", "cancelar", "remarcar", "voltar", "menu")
        check(NameSearch.NotFound, "unha", "pé", "mão", from = options("Corte", "Limpeza de pele", "Penteado"))
        check(NameSearch.NotFound, "cabelo", from = options("Manicure", "Depilação de axila", "Hidratação facial", "Alongamento de cílios"))
        check(NameSearch.NotFound, "unha", from = options("Botox capilar", "Alongamento capilar", "Alongamento de cílios"))
        check(NameSearch.NotFound, "manicure", from = emptyList())
    }

    @Test fun `a service without something only answers when the name says so`() {
        val from = options("Progressiva", "Progressiva sem formol", "Esmaltação")
        check(suggest("Progressiva sem formol"), "sem formol", from = from)
        check(NameSearch.NotFound, "progressiva sem amônia", from = from)
    }

    @Test fun `numbers support words links and long texts are not a search`() {
        check(
            NameSearch.NotASearch, "", "2", "quero 2", "às 2", "10:00", "17/09", "quero", "quero marcar", "por favor", "👍", "?",
            "https://site.com/manicure", "manicure\npedicure", "sim", "ok", "pode confirmar", "corte escova luzes manicure pedicure depilação",
            "oi tudo bem eu queria saber se voces conseguem me encaixar amanha cedo para manicure",
        )
    }

    @Test fun `people advance only by the same name`() {
        val people = options("Ana", "Ana Paula", "Adriana", "Bia", "José", "Fernanda")
        fun person(expected: NameSearch, vararg texts: String, from: List<NamedOption> = people) {
            for (text in texts) assertEquals("\"$text\"", expected, searchProfessional(text, from))
        }
        person(found("Bia"), "bia", "com a Bia", "quero com a Bia, por favor", "pode ser a bia")
        person(found("José"), "jose", "com o josé")
        person(found("Ana Paula"), "ana paula")
        person(list("Ana", "Ana Paula"), "ana", "com a Ana")
        person(suggest("Adriana"), "adriano")
        person(found("Adriana"), "adriana")
        person(list("Fernanda", "Fernando"), "fernandaa", from = options("Fernanda", "Fernando"))
        person(suggest("Ana Paula"), "ana", "paula", from = options("Ana Paula", "Bia"))
        person(NameSearch.NotFound, "carlos", "manicure", "unha", "cancelar", "sem ser a bia")
        person(NameSearch.NotASearch, "2", "quero", "", "sim")
    }

    @Test fun `two with the same name become a list`() {
        val twins = listOf(NamedOption("1", "Ana"), NamedOption("2", "Ana"))
        assertEquals(list("1", "2"), searchProfessional("ana", twins))
        assertEquals(list("1", "2"), searchService("ana", twins))
    }

    @Test fun `the answer never brings an id that was not offered`() {
        val texts = listOf("unha", "cabelo", "escova", "pé e mão", "manicuri", "pintar", "corte e unha", "sobrancelha e cabelo", "limpeza")
        for (size in 0..services.size) {
            val offered = services.take(size)
            for (text in texts) {
                val ids = when (val result = searchService(text, offered)) {
                    is NameSearch.Found -> listOf(result.id)
                    is NameSearch.Suggest -> listOf(result.id)
                    is NameSearch.Options -> result.ids.also { assertTrue(it.size > 1) }
                    NameSearch.NotFound, NameSearch.NotASearch -> emptyList()
                }
                assertEquals("\"$text\"", ids.distinct(), ids)
                assertTrue("\"$text\"", offered.map { it.id }.containsAll(ids))
            }
        }
    }

    @Test fun `questions and greetings ask before choosing`() {
        check(
            suggest("Manicure"), "manicure?", "bom dia, queria marcar uma manicure", "quanto custa a manicure", "quanto é a manicure",
            "vocês fazem manicure", "tem manicure", "e a manicure", "qual o valor da manicure", "meu agendamento de manicure", "minha manicure",
        )
        val people = options("Bia", "Carla")
        for (text in listOf("Bia?", "bom dia Bia", "tem horário com a Bia", "e a Bia", "a Bia está disponível", "meu horário com a Bia")) {
            assertEquals(text, suggest("Bia"), searchProfessional(text, people))
        }
        check(found("Tem de tudo"), "tem de tudo", from = options("Tem de tudo", "Escova"))
        check(suggest("Horário VIP"), "vip", from = options("Horário VIP", "Escova"))
        check(found("Horário VIP"), "horário vip", from = options("Horário VIP", "Escova"))
        check(suggest("Tem de tudo"), "tem de tudo?", from = options("Tem de tudo", "Escova"))
    }

    @Test fun `refusals never choose and alternatives are listed`() {
        check(NameSearch.NotASearch, "não quero manicure", "nem manicure", "nem manicure nem pedicure", "menos manicure", "tudo exceto manicure", "manicure 👎", "manicure ❌")
        check(list("Manicure", "Pedicure"), "manicure ou pedicure")
        check(suggest("Manicure"), "manicure ou")
        val combo = options("Corte", "Corte + Escova", "Escova")
        check(list("Corte + Escova", "Corte", "Escova"), "corte ou escova", from = combo)
        check(found("Corte + Escova"), "corte e escova", from = combo)
        val people = options("Ana", "Bia", "Carla")
        for (text in listOf("não quero a Bia", "nem Bia", "menos a Bia", "a Bia não")) {
            assertEquals(text, NameSearch.NotASearch, searchProfessional(text, people))
        }
        assertEquals(list("Ana", "Bia"), searchProfessional("Ana ou Bia", people))
    }

    @Test fun `a nickname asks and never chooses`() {
        val people = options("Fernanda", "Fernando", "Rafaela", "José")
        assertEquals(list("Fernanda", "Fernando"), searchProfessional("fer", people))
        assertEquals(suggest("Rafaela"), searchProfessional("com a Rafa", people))
        assertEquals(suggest("José"), searchProfessional("jo", people))
        assertEquals(NameSearch.NotFound, searchProfessional("com a Rafa", people, nicknames = false))
        assertEquals(NameSearch.NotFound, searchProfessional("aela", people))
    }

    @Test fun `anyone is chosen only by the closed phrases`() {
        val people = options("Ana", "Bia") + NamedOption("qualquer", "Qualquer disponível")
        for (text in listOf("qualquer", "Qualquer uma", "qualquer um!", "tanto faz", "qualquer disponível")) {
            assertEquals(text, found("qualquer"), searchProfessional(text, people))
        }
        for (text in listOf("di", "q", "s")) assertEquals(text, NameSearch.NotFound, searchProfessional(text, people))
        assertEquals(NameSearch.NotASearch, searchProfessional("qualquer uma 👎", people))
        for (text in listOf("qualquer horário", "qualquer dia", "qualquer uma?", "qualquer uma menos a Bia", "tanto faz?")) {
            assertTrue(text, searchProfessional(text, people) !is NameSearch.Found)
        }
        assertEquals(emptyList<String>(), searchProfessional("tanto faz", options("Ana", "Bia")).ids())
    }

    @Test fun `plain no and appointment words come before the search`() {
        for (text in listOf("não", "Não!", "nao.")) assertTrue(text, isPlainNo(text))
        for (text in listOf("não quero", "nem", "")) assertTrue(text, !isPlainNo(text))
        for (text in listOf("cancelar", "cancela minha escova", "remarca pra mim", "quero remarcar", "reagendar meu horário", "desmarcar", "quero cancelar minha escova", "remarcar com a Bia")) {
            assertTrue(text, isAppointmentCommand(text))
        }
        for (text in listOf("escova", "não cancela", "não quero cancelar", "")) assertTrue(text, !isAppointmentCommand(text))
    }

    @Test fun `without shows only what says without and never what has it`() {
        val from = options("Progressiva", "Progressiva sem formol", "Coloração sem amônia", "Coloração")
        for (text in listOf("progressiva sem formol", "progressiva sem formol/amônia", "progressiva sem formol e amônia", "coloração sem amônia")) {
            val ids = searchService(text, from).ids()
            assertTrue("$text: $ids", "Progressiva" !in ids && "Coloração" !in ids)
        }
    }
}
