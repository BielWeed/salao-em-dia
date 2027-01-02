package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** Regra do dono (29/12/2026): procurar serviço e profissional é flexível; dia, hora, remarcar e cancelar continuam exatos. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BuscaPorNomeTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private val all = listOf("cut", "brow", "brush", "progressive", "manicure", "pedicure")

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 4000))
        dao.saveService(ServiceEntity("brow", "Design de sobrancelha", 30, 3500))
        dao.saveService(ServiceEntity("brush", "Escova", 60, 7000))
        dao.saveService(ServiceEntity("progressive", "Escova progressiva", 60, 20000))
        dao.saveService(ServiceEntity("manicure", "Manicure", 60, 4500))
        dao.saveService(ServiceEntity("pedicure", "Pedicure", 60, 5000))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana Souza"))
        dao.saveProfessional(ProfessionalEntity("bia", "Bia"))
        dao.saveProfessional(ProfessionalEntity("carla", "Carla"))
        link("ana", all)
        link("bia", listOf("cut", "brow", "brush", "progressive"))
        link("carla", listOf("manicure", "pedicure"))
        for (day in 1..7) for (id in listOf("ana", "bia", "carla")) dao.saveWorkingHours(WorkingHoursEntity("$id-$day", id, day, 540, 1080))
    }

    @After fun cleanup() { db.close() }

    private suspend fun link(professional: String, services: List<String>) {
        for (service in services) db.dao().saveProfessionalService(ProfessionalServiceEntity(professional, service))
    }

    private suspend fun result(text: String) = PersistentConversationCoordinator(db).process("b-${event++}", "chat", "client", text, now)
    private suspend fun send(text: String): String = requireNotNull(result(text).reply) { "sem resposta para \"$text\"" }
    private suspend fun step() = db.dao().conversation("chat")?.step
    private suspend fun session() = requireNotNull(db.dao().conversation("chat"))
    private suspend fun bookings() = db.dao().appointments().first()
    private suspend fun toReview() { for (text in listOf("oi", "1", "manicure", "carla", "2", "1")) send(text) }

    @Test fun `the lists invite to write and the same name works like the number`() = runBlocking {
        send("oi")
        val services = send("1")
        assertTrue(services, services.contains("Responda com o *número* do serviço. Ou só escreva o que você quer, que a gente verifica."))
        val professionals = send("Manicure")
        assertEquals("PROFESSIONAL", step())
        assertEquals("manicure", session().service)
        assertTrue(professionals, professionals.contains("Responda com o *número* do profissional. Ou só escreva o nome."))
        send("com a Carla")
        assertEquals("DATE", step())
        assertEquals("carla", session().professional)
    }

    @Test fun `a related word lists everything and the number follows the short list`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        val found = result("quero fazer a unha")
        assertTrue("busca com varios conta no freio de 3", found.unrecognizedInput)
        val list = found.reply!!
        assertTrue(list, list.startsWith("Encontrei estas opções:\n\n1️⃣ Manicure — R$ 45 · 60 min\n2️⃣ Pedicure — R$ 50 · 60 min\n\n"))
        assertTrue(list, list.endsWith("Responda com o *número* do serviço.\n3️⃣ Ver todos os serviços\n0️⃣ Menu principal"))
        assertNull(session().service)
        assertFalse(result("2").unrecognizedInput)
        assertEquals("pedicure", session().service)
    }

    @Test fun `an equal name shows the related service too because the price is different`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        val list = send("escova")
        assertTrue(list, list.contains("1️⃣ Escova — R$ 70") && list.contains("2️⃣ Escova progressiva — R$ 200"))
        assertNull(session().service)
    }

    @Test fun `see all brings the whole list back with its own numbers`() = runBlocking {
        for (text in listOf("oi", "1", "unha")) send(text)
        val whole = send("3")
        assertEquals("SERVICE", step())
        assertTrue(whole, whole.contains("3️⃣ Escova — R$ 70"))
        send("3")
        assertEquals("brush", session().service)
    }

    @Test fun `one similar name asks with the price and only a clear yes or the number accepts it`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        val question = send("sombrancelha")
        assertEquals(
            "Você quis dizer *Design de sobrancelha* — R$ 35 · 30 min?\n\n1️⃣ Sim\n2️⃣ Ver todos os serviços\n0️⃣ Menu principal",
            question,
        )
        assertNull(session().service)
        send("sim")
        assertEquals("brow", session().service)
        assertEquals("PROFESSIONAL", step())
        assertEquals("Você quis dizer *Ana Souza*?\n\n1️⃣ Sim\n2️⃣ Ver todos os profissionais\n0️⃣ Menu principal", send("ana"))
        assertNull(session().professional)
        send("1")
        assertEquals("ana", session().professional)
    }

    @Test fun `no and unclear answers to the question never choose`() = runBlocking {
        for (answer in listOf("não", "Não!", "2", "simm", "acho que sim", "sim?", "pode ser")) {
            for (text in listOf("menu", "1", "sombrancelha")) send(text)
            val reply = send(answer)
            assertEquals(answer, "SERVICE", step())
            assertNull(answer, session().service)
            assertTrue("$answer: $reply", reply.contains("1️⃣ Corte —"))
            assertTrue("$answer: $reply", reply.contains("5️⃣ Manicure"))
        }
    }

    @Test fun `seeing all professionals from a search does not go back to the services`() = runBlocking {
        for (text in listOf("oi", "1", "manicure", "ana")) send(text)
        val whole = send("2")
        assertEquals("PROFESSIONAL", step())
        assertTrue(whole, whole.contains("1️⃣ Ana Souza\n2️⃣ Carla\n3️⃣ Qualquer disponível"))
        assertEquals("manicure", session().service)
        send("2")
        assertEquals("carla", session().professional)
    }

    @Test fun `anyone can be written and a question about the price asks first`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        assertTrue(send("quanto custa a manicure").startsWith("Você quis dizer *Manicure* — R$ 45"))
        assertNull(session().service)
        send("1")
        send("tanto faz")
        assertEquals("DATE", step())
        assertEquals("qualquer", session().professional)
    }

    @Test fun `a colleague who does not do the service is refused by name`() = runBlocking {
        for (text in listOf("oi", "1", "manicure")) send(text)
        val refused = result("com a Bia")
        assertTrue(refused.unrecognizedInput)
        assertTrue(refused.reply!!, refused.reply!!.startsWith("*Bia* não faz *Manicure*.\n\nEscolha um profissional pelo *número* ou escreva o nome:"))
        assertTrue(refused.reply!!, refused.reply!!.contains("1️⃣ Ana Souza\n2️⃣ Carla"))
        assertEquals("PROFESSIONAL", step())
        assertNull(session().professional)
        // Só o primeiro nome ou uma pergunta: ela existe, então o robô não diz que não encontrou.
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia Lima"))
        for (text in listOf("bia", "Bia?", "tem horário com a Bia")) {
            assertTrue(text, send(text).startsWith("*Bia Lima* não faz *Manicure*."))
        }
        // "Corte" na lista de pessoas é um serviço, não o apelido de alguém.
        db.dao().saveProfessional(ProfessionalEntity("corteline", "Corteline"))
        link("corteline", listOf("manicure"))
        assertTrue(send("corte").startsWith("Não encontrei esse profissional."))
    }

    @Test fun `a colleague taken out of the list for lack of time is not offered by the search`() = runBlocking {
        for (text in listOf("oi", "1", "corte")) send(text)
        val shown = requireNotNull(MenuSnapshot.read(db.menus().get("chat")))
        db.menus().save(shown.copy(items = shown.items.filter { it.id != "bia" }, excludedProfessionalIds = listOf("bia")).entity("chat", now))
        for (day in 1..7) db.dao().deleteWorkingHours("bia-$day")
        val reply = send("bia")
        assertTrue(reply, reply.startsWith("*Bia* não tem horário livre nos próximos 7 dias."))
        assertNull(session().professional)
        assertFalse(reply, reply.contains("2️⃣ Bia"))
        assertTrue(send("ana").startsWith("Você quis dizer *Ana Souza*?"))
        assertEquals(listOf("bia"), MenuSnapshot.read(db.menus().get("chat"))?.excludedProfessionalIds)
    }

    @Test fun `nothing similar says so and shows the list and counts as not understood`() = runBlocking {
        // Cadastrada, mas ninguém faz: não pode aparecer.
        db.dao().saveService(ServiceEntity("massage", "Massagem", 60, 9000))
        for (text in listOf("oi", "1")) send(text)
        val none = result("massagem")
        assertTrue(none.unrecognizedInput)
        assertTrue(none.reply!!, none.reply!!.startsWith("Não encontrei esse serviço.\n\nEscolha um serviço pelo *número* ou escreva o nome:\n\n1️⃣ Corte"))
        assertFalse(none.reply!!, none.reply!!.contains("Massagem"))
        send("1")
        assertTrue(send("astrogildo").startsWith("Não encontrei esse profissional."))
    }

    @Test fun `a searched service that changed is not chosen in silence`() = runBlocking {
        for (written in listOf("sombrancelha", null)) {
            for (text in listOfNotNull("menu", "1", written)) send(text)
            db.dao().saveService(ServiceEntity("brow", "Design de sobrancelha", 30, if (written == null) 8800 else 9900))
            val reply = send(if (written == null) "design de sobrancelha" else "sim")
            assertNull(session().service)
            assertTrue(reply, reply.contains(if (written == null) "R$ 88" else "R$ 99"))
        }
    }

    @Test fun `many results are paged and a name from another page asks with the price`() = runBlocking {
        for (i in 10..29) {
            db.dao().saveService(ServiceEntity("s$i", "Luzes $i", 30, 1000))
            link("ana", listOf("s$i"))
            link("bia", listOf("s$i"))
        }
        for (text in listOf("oi", "1")) send(text)
        assertTrue(send("manicure").startsWith("Você quis dizer *Manicure* — R$ 45"))
        assertNull(session().service)
        send("manicure")
        assertEquals("manicure", session().service)

        for (text in listOf("menu", "1")) send(text)
        val first = send("luzes")
        assertTrue(first, first.contains("9️⃣ Ver mais"))
        val second = send("9")
        assertFalse(second, second.contains("Corte"))
        val shown = requireNotNull(MenuSnapshot.read(db.menus().get("chat")))
        assertEquals(1, shown.page)
        send("1")
        assertEquals(shown.items.first().id, session().service)
    }

    @Test fun `cancel and reschedule words open the bookings and cancel nothing`() = runBlocking {
        val start = now + 24 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("mine", "client", "bia", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
        for (path in listOf(listOf("menu", "1"), listOf("menu", "1", "1"))) {
            for (word in listOf("cancelar", "quero remarcar")) {
                for (text in path) send(text)
                assertTrue(word, send(word).contains("1️⃣ Corte com Bia"))
                assertEquals("APPOINTMENTS", db.menus().get("chat")?.kind)
                assertEquals("CONFIRMED", db.dao().appointment("mine")?.status)
            }
        }
    }

    private suspend fun bookCut() {
        val start = now + 24 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("mine", "client", "bia", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
    }

    private suspend fun assertOpensMyBookings(text: String, reply: String?) {
        assertTrue("$text: $reply", reply.orEmpty().contains("1️⃣ Corte com Bia"))
        assertEquals(text, "APPOINTMENTS", db.menus().get("chat")?.kind)
        assertEquals("nada muda só por pedir", listOf("mine"), bookings().filter { it.status == "CONFIRMED" }.map { it.id })
    }

    @Test fun `asking to change the time opens my bookings and never books another`() = runBlocking {
        bookCut()
        val asks = listOf("quero mudar o horário do meu corte", "trocar meu corte pra sexta", "quero mudar meu horário", "passar meu corte pra amanhã", "quero adiar meu corte")
        for (path in listOf(listOf("menu"), listOf("menu", "1"), listOf("menu", "1", "1"))) for (ask in asks) {
            for (text in path) send(text)
            assertOpensMyBookings("$path $ask", send(ask))
        }
        send("1")
        assertEquals("ACTION", db.menus().get("chat")?.kind)
        send("1")
        assertEquals("DATE", step())
        assertEquals("mine", session().targetAppointmentId)
        assertEquals(1, bookings().size)
    }

    @Test fun `saying why she cannot come still opens my bookings`() = runBlocking {
        bookCut()
        for (path in listOf(emptyList(), listOf("menu"), listOf("menu", "1"), listOf("menu", "1", "1"))) {
            for (ask in listOf("não vou poder ir preciso remarcar", "preciso remarcar porque não vou poder ir")) {
                for (text in path) send(text)
                assertOpensMyBookings("$path $ask", send(ask))
                db.dao().deleteConversation("chat")
                db.menus().delete("chat")
            }
        }
    }

    @Test fun `asking to cancel opens my bookings as the first message`() = runBlocking {
        bookCut()
        assertOpensMyBookings("primeira", send("quero cancelar meu horário"))
    }

    @Test fun `asking to cancel opens my bookings after a long silence and cancels nothing`() = runBlocking {
        send("oi")
        bookCut()
        val later = now + 60 * 60_000L
        val robot = PersistentConversationCoordinator(db)
        suspend fun inBurst(id: String, text: String) = robot.process(id, "chat", "client", text, later, preservePendingPrompt = true)
        assertOpensMyBookings("depois do silêncio", inBurst("later-1", "preciso desmarcar").reply)
        inBurst("later-2", "1")
        assertEquals("o 1 não viu a lista", "APPOINTMENTS", db.menus().get("chat")?.kind)
        assertEquals("CONFIRMED", db.dao().appointment("mine")?.status)
    }

    @Test fun `asking to cancel works right after booking and still needs every confirmation`() = runBlocking {
        toReview()
        send("1")
        assertEquals("COMPLETE", step())
        val reply = send("cancelar")
        assertTrue(reply, reply.contains("1️⃣ Manicure com Carla"))
        assertEquals("APPOINTMENTS", db.menus().get("chat")?.kind)
        assertEquals("CONFIRMED", bookings().single().status)
        for ((text, status) in listOf("1" to "CONFIRMED", "2" to "CONFIRMED", "1" to "CANCELLED")) {
            send(text)
            assertEquals(text, status, bookings().single().status)
        }
    }

    @Test fun `asking to cancel as the first message without bookings, or refusing to, still shows the menu`() = runBlocking {
        send("quero cancelar meu horário")
        assertEquals("MAIN", db.menus().get("chat")?.kind)
        toReview()
        send("1")
        assertEquals("COMPLETE", step())
        send("não quero cancelar")
        assertTrue(db.menus().get("chat")?.kind != "APPOINTMENTS")
    }

    @Test fun `asking to cancel at the main menu opens my bookings, and without bookings says so`() = runBlocking {
        send("oi")
        val none = result("quero cancelar")
        assertTrue(none.reply!!, none.reply!!.contains("Você ainda não tem próximos horários marcados."))
        assertTrue("conta no freio de 3", none.unrecognizedInput)
        bookCut()
        for (ask in listOf("quero cancelar", "preciso desmarcar meu horário", "remarcar")) {
            send("menu")
            assertOpensMyBookings(ask, send(ask))
        }
        send("menu")
        send("não quero cancelar")
        assertEquals("MAIN", db.menus().get("chat")?.kind)
    }

    @Test fun `asking to change the time works as the first message`() = runBlocking {
        bookCut()
        assertOpensMyBookings("primeira", send("quero mudar o horário do meu corte"))
    }

    @Test fun `asking to change the time works after a long silence and a number in the same burst picks nothing`() = runBlocking {
        send("oi")
        bookCut()
        val later = now + 60 * 60_000L
        // Uma instância só, como no lote de verdade: é ela que sabe quais respostas ainda não saíram.
        val robot = PersistentConversationCoordinator(db)
        suspend fun inBurst(id: String, text: String) = robot.process(id, "chat", "client", text, later, preservePendingPrompt = true)
        assertOpensMyBookings("depois do silêncio", inBurst("later-1", "quero mudar o horário do meu corte").reply)
        inBurst("later-2", "1")
        assertEquals("o 1 não viu a lista", "APPOINTMENTS", db.menus().get("chat")?.kind)
    }

    @Test fun `asking to change the time works right after booking`() = runBlocking {
        toReview()
        send("1")
        assertEquals("COMPLETE", step())
        val reply = send("quero mudar o horário da minha unha")
        assertTrue(reply, reply.contains("1️⃣ Manicure com Carla"))
        assertEquals("APPOINTMENTS", db.menus().get("chat")?.kind)
        assertEquals(1, bookings().size)
    }

    @Test fun `without bookings the same words never leave the search or a booking in progress`() = runBlocking {
        for (text in listOf("menu", "1")) send(text)
        send("quero mudar o horário do meu corte")
        assertEquals("SERVICES", db.menus().get("chat")?.kind)
        for (text in listOf("menu", "1", "1")) send(text)
        for (text in listOf("quero trocar meu corte", "quero mudar meu horário", "muda pra 2")) {
            send(text)
            assertEquals(text, "PROFESSIONAL", step())
            assertEquals(text, "cut", session().service)
        }
    }

    @Test fun `without bookings the first message still gets the greeting and the menu`() = runBlocking {
        val menu = send("oi")
        send("menu")
        db.dao().deleteConversation("chat")
        assertEquals(menu, send("quero mudar o horário do meu corte"))
        assertEquals("MAIN", db.menus().get("chat")?.kind)
        val none = result("quero mudar o horário do meu corte")
        assertTrue(none.reply!!, none.reply!!.contains("Você ainda não tem próximos horários marcados."))
        assertTrue("conta no freio de 3", none.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat")?.kind)
    }

    @Test fun `changing the service or the person keeps the screen where the client is`() = runBlocking {
        bookCut()
        for (text in listOf("quero trocar o corte por escova", "quero trocar meu esmalte", "quero mudar meu cabelo", "trocar minha manicure")) {
            for (path in listOf("menu", "1")) send(path)
            val reply = send(text)
            assertEquals("$text: $reply", "SERVICES", db.menus().get("chat")?.kind)
        }
        for (text in listOf("menu", "1", "1")) send(text)
        for (text in listOf("trocar de profissional", "mudar pra Ana", "trocar a Bia pela Ana")) {
            val reply = send(text)
            assertEquals("$text: $reply", "PROFESSIONAL", step())
            assertEquals("$text: $reply", "PROFESSIONALS", db.menus().get("chat")?.kind)
        }
        assertEquals(listOf("mine"), bookings().map { it.id })
    }

    @Test fun `a clear yes confirms the new booking`() = runBlocking {
        for (word in listOf("ok", "👍")) {
            toReview()
            assertEquals("REVIEW", step())
            send(word)
            assertEquals(word, "COMPLETE", step())
            send("menu")
        }
        assertEquals(2, bookings().size)
    }

    @Test fun `anything less than a clear yes never confirms the booking`() = runBlocking {
        toReview()
        for (word in listOf("simm", "pode ser", "acho que sim", "ok, mas mais tarde", "sim, só muda o horário", "não confirma", "sim?", "manicure")) {
            val reply = send(word)
            assertEquals(word, "REVIEW", step())
            assertTrue("$word: $reply", reply.contains("1️⃣ *Confirmar*"))
        }
        assertTrue(bookings().isEmpty())
    }

    @Test fun `yes never cancels nor reschedules`() = runBlocking {
        val start = now + 24 * 60 * 60_000L
        val mine = AppointmentEntity("mine", "client", "bia", "cut", start, start + 30 * 60_000L, "CONFIRMED")
        db.dao().insertAppointment(mine)
        for (path in listOf(listOf("menu", "2", "1", "2"), listOf("menu", "2", "1", "1", "3", "1"))) {
            for (text in path) send(text)
            assertEquals("REVIEW", step())
            for (word in listOf("ok", "sim", "confirmar", "pode confirmar", "👍")) {
                send(word)
                assertEquals("$path $word", "REVIEW", step())
                assertEquals("$path $word", mine, db.dao().appointment("mine"))
            }
        }
    }

    @Test fun `day time and booking card never accept names nor yes`() = runBlocking {
        for (text in listOf("oi", "1", "manicure", "carla")) send(text)
        for (word in listOf("amanha", "hoje", "ok", "carla", "manicure")) { send(word); assertEquals(word, "DATE", step()) }
        send("2")
        for (word in listOf("9h", "09:00", "ok", "corte")) { send(word); assertEquals(word, "TIME", step()) }
        for (text in listOf("1", "1", "menu", "2", "1")) send(text)
        for (word in listOf("cancela", "ok", "corte")) { send(word); assertEquals(word, "ACTION", db.menus().get("chat")?.kind) }
        assertEquals("CONFIRMED", bookings().single().status)
    }

    @Test fun `a colleague who got a free time again is asked about instead of denied`() = runBlocking {
        for (text in listOf("oi", "1", "corte")) send(text)
        val shown = requireNotNull(MenuSnapshot.read(db.menus().get("chat")))
        db.menus().save(shown.copy(items = shown.items.filter { it.id != "bia" }, excludedProfessionalIds = listOf("bia")).entity("chat", now))
        assertTrue(send("com a Bia").startsWith("Você quis dizer *Bia*?"))
        send("sim")
        assertEquals("DATE", step())
        assertEquals("bia", session().professional)
    }

    @Test fun `a menu saved before the search existed accepts the written name and voltar leaves the short list`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        assertFalse("menu antigo nao tem o campo", requireNotNull(db.menus().get("chat")).itemsJson.contains("query"))
        send("manicure")
        assertEquals("manicure", session().service)
        for (text in listOf("menu", "1", "unha")) send(text)
        assertTrue(send("voltar").contains("1️⃣ *Agendar horário*"))
    }

    private suspend fun assertGreeted(step: String, option: String = "1️⃣", says: String = "") {
        for ((text, answer) in listOf("opa" to "Olá!", "e aí" to "Olá!", "tudo bem?" to "Olá!", "tá aí?" to "Olá! Estou por aqui.", "valeu" to "De nada!")) {
            val before = session()
            val menu = MenuSnapshot.read(db.menus().get("chat"))
            val answered = result(text)
            val reply = requireNotNull(answered.reply)
            assertTrue("$step, $text: $reply", reply.startsWith("$answer\n\n$says") && option in reply)
            for (wrong in listOf("Não encontrei", "Não consegui entender", "Você quis dizer", "Encontrei estas")) assertFalse("$step, $text: $reply", wrong in reply)
            assertTrue("continua contando no freio de 3", answered.unrecognizedInput)
            val after = session()
            assertEquals("$step, $text", before.copy(updatedAt = 0), after.copy(updatedAt = 0))
            assertEquals("$step, $text", menu?.items, MenuSnapshot.read(db.menus().get("chat"))?.items)
        }
    }

    @Test fun `a greeting repeats the question of every step and decides nothing`() = runBlocking {
        send("oi"); assertGreeted("menu")
        send("1"); assertGreeted("servico")
        send("manicure"); assertGreeted("profissional")
        send("carla"); assertGreeted("dia")
        send("2"); assertGreeted("hora")
        send("1"); assertGreeted("conferencia", says = "Seu horário ainda *não está marcado*. Para *marcar*, responda *1*.\n\n")
        send("obrigada")
        assertTrue(bookings().isEmpty())
        send("1")
        assertEquals(1, bookings().size)
        send("0"); send("2"); assertGreeted("meus horarios")
        send("1"); assertGreeted("remarcar ou cancelar", option = "*1*")
        send("2"); assertGreeted("conferencia do cancelamento", says = "Seu horário ainda *não foi cancelado*. Para cancelar, responda *1*.\n\n")
        send("obrigada")
        assertEquals("CONFIRMED", bookings().single().status)
    }

    @Test fun `a greeting repeats did you mean and yes still answers it`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        val question = send("manicuri")
        assertTrue(question, question.startsWith("Você quis dizer *Manicure*"))
        assertEquals("Olá!\n\n$question", send("opa"))
        assertNull(session().service)
        send("sim")
        assertEquals("manicure", session().service)
    }

    @Test fun `the request after a greeting goes on to the service`() = runBlocking {
        for (text in listOf("oi", "1")) send(text)
        val list = send("Opa, quero fazer a unha")
        assertTrue(list, list.startsWith("Encontrei estas opções:") && "Manicure" in list && "Pedicure" in list)
    }

    @Test fun `a greeting on the reschedule summary says nothing changed yet`() = runBlocking {
        toReview()
        send("1")
        val before = bookings().single()
        for (text in listOf("0", "2", "1", "1", "3", "2")) send(text)
        assertEquals("REVIEW", step())
        assertGreeted("conferencia da mudanca", says = "Seu horário ainda *não foi mudado*. Para *mudar* o horário, responda *1*.\n\n")
        assertEquals(before, bookings().single())
    }
}
