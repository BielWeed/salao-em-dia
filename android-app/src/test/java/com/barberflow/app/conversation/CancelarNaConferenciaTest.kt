package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BookingStore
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

/** "Cancelar" na conferência: o robô diz o que o 1 faz, porque ali ele muda ou marca o horário em vez de cancelar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CancelarNaConferenciaTest {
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

    private suspend fun result(text: String, burst: Boolean = false) =
        PersistentConversationCoordinator(db).process("e-${event++}", "chat", "client", text, now, preservePendingPrompt = burst)

    private suspend fun says(vararg texts: String): String {
        var reply = ""
        for (text in texts) {
            val result = result(text)
            result.outboxId?.let { db.openHelper.writableDatabase.execSQL("UPDATE outbox SET state='SENT' WHERE id='$it'") }
            reply = requireNotNull(result.reply) { "sem resposta para \"$text\"" }
        }
        return reply
    }

    private suspend fun session() = requireNotNull(db.dao().conversation("chat"))
    private suspend fun booking() = db.dao().appointments().first().single()
    private suspend fun book() { says("oi", "1", "manicure", "carla", "2", "1", "1"); assertEquals("COMPLETE", session().step) }
    private suspend fun rescheduleReview() { says("0", "2", "1", "1", "3", "2"); assertEquals("REVIEW/RESCHEDULE", session().step + "/" + session().mode) }
    private suspend fun cancelReview() { says("0", "2", "1", "2"); assertEquals("REVIEW/CANCEL", session().step + "/" + session().mode) }

    private val wantsToCancel = listOf("cancelar", "Cancelar!", "quero cancelar", "não quero remarcar, quero cancelar", "pode desmarcar", "cancele por favor", "desisti", "não quero mais",
        "deixa pra lá", "Deixa para lá, obrigada", "não vou mais poder ir", "não vou poder ir")

    @Test fun `cancelling at the reschedule review says that 1 only changes the time`() = runBlocking {
        book()
        val before = booking()
        for (text in wantsToCancel) {
            rescheduleReview()
            assertEquals(
                text,
                "Seu horário ainda *não foi mudado*.\n\nPara *cancelar* o agendamento, responda *0* e escolha *2* no menu principal.\n\n" +
                    "Para ficar com o *novo horário*:\n\n1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal",
                says(text),
            )
            assertEquals("REVIEW", session().step)
            assertEquals("nada mudou", before, booking())
        }
    }

    @Test fun `the path told at the reschedule review does cancel the original time`() = runBlocking {
        book()
        val before = booking()
        rescheduleReview()
        says("cancelar")
        val menu = says("0")
        assertTrue(menu, menu.contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertEquals(before, booking())
        val question = says("2", "1", "2")
        assertTrue(question, question.contains("1️⃣ *Confirmar cancelamento*"))
        says("1")
        assertEquals("CANCELLED", booking().status)
        assertEquals("o horário original é o cancelado", before.startsAtEpochMs, booking().startsAtEpochMs)
    }

    @Test fun `a 1 typed together with cancel changes nothing`() = runBlocking {
        book()
        val before = booking()
        rescheduleReview()
        assertTrue(requireNotNull(result("cancelar", burst = true).reply).startsWith("Seu horário ainda *não foi mudado*."))
        assertNull(result("1", burst = true).reply)
        assertEquals(before, booking())
        assertEquals("REVIEW", session().step)
    }

    @Test fun `cancel sent right after a greeting still leaves an answer that says what 1 does`() = runBlocking {
        book()
        val before = booking()
        rescheduleReview()
        val answer = requireNotNull(result("opa", burst = true).reply)
        assertTrue(answer, answer.startsWith("Olá!\n\nSeu horário ainda *não foi mudado*. Para *mudar* o horário, responda *1*."))
        assertNull(result("quero cancelar", burst = true).reply)
        assertNull(result("1", burst = true).reply)
        assertEquals(before, booking())
    }

    @Test fun `rescheduling at the cancel review says that 1 cancels`() = runBlocking {
        book()
        val before = booking()
        cancelReview()
        for (text in listOf("remarcar", "não quero cancelar, quero remarcar")) {
            assertEquals(
                "Seu horário ainda *não foi cancelado*.\n\nPara *remarcar*, responda *0* e escolha *2* no menu principal.\n\n" +
                    "Para *cancelar* mesmo:\n\n1️⃣ *Confirmar cancelamento*\n2️⃣ *Voltar ao menu*",
                says(text),
            )
        }
        assertTrue(says("cancelar").startsWith("Seu horário ainda *não foi cancelado*. Para cancelar, responda *1*.\n\n1️⃣ *Confirmar cancelamento*"))
        assertEquals(before, booking())
        val days = says("0", "2", "1", "1")
        assertTrue(days, days.contains("Qual dia fica melhor"))
        assertEquals(before, booking())
    }

    @Test fun `cancelling a booking not made yet says that 1 books`() = runBlocking {
        says("oi", "1", "manicure", "carla", "2", "1")
        for (text in wantsToCancel) assertEquals(
            text,
            "Este horário ainda *não está marcado*.\n\nSe não quer mais, responda *0*.\n\nPara *marcar* este horário:\n\n" +
                "1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal",
            says(text),
        )
        assertEquals("REVIEW", session().step)
        assertEquals("nada marcado", emptyList<Any>(), db.dao().appointments().first())
        says("0")
        assertEquals(emptyList<Any>(), db.dao().appointments().first())
    }

    @Test fun `any text the robot does not know also says that nothing was done and what 1 does`() = runBlocking {
        val sorry = "*Não consegui entender sua escolha.* Vamos tentar de novo?\n\n"
        val options = "\n\n1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal"
        says("oi", "1", "manicure", "carla", "2", "1")
        assertEquals("${sorry}Seu horário ainda *não está marcado*. Para *marcar*, responda *1*.$options", says("surgiu um imprevisto"))
        assertEquals(emptyList<Any>(), db.dao().appointments().first())
        says("1")
        val before = booking()
        rescheduleReview()
        assertEquals("${sorry}Seu horário ainda *não foi mudado*. Para *mudar* o horário, responda *1*.$options", says("surgiu um imprevisto"))
        cancelReview()
        assertEquals(
            "${sorry}Seu horário ainda *não foi cancelado*. Para cancelar, responda *1*.\n\n1️⃣ *Confirmar cancelamento*\n2️⃣ *Voltar ao menu*",
            says("surgiu um imprevisto"),
        )
        assertEquals(before, booking())
    }

    @Test fun `a booking the owner moved is never said to be still on and the menu answers at once`() = runBlocking {
        for (review in listOf<suspend () -> Unit>({ cancelReview() }, { rescheduleReview() })) {
            db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
            db.dao().deleteConversation("chat")
            db.menus().delete("chat")
            book()
            review()
            db.openHelper.writableDatabase.execSQL("UPDATE appointments SET startsAtEpochMs=startsAtEpochMs+3600000, endsAtEpochMs=endsAtEpochMs+3600000")
            val moved = booking()
            val reply = says("surgiu um imprevisto")
            assertTrue(reply, reply.contains("Esse agendamento mudou ou não está disponível.\n\n1️⃣ *Agendar horário*"))
            for (text in listOf("azul", "verde")) assertTrue("$text conta no freio de 3", result(text).unrecognizedInput)
            val list = says("0", "2")
            assertTrue(list, list.contains("1️⃣ Manicure com Carla"))
            assertEquals("nada mudou", moved, booking())
        }
    }

    @Test fun `a booking the owner already cancelled is never said to be still on`() = runBlocking {
        for (text in listOf("cancelar", "surgiu um imprevisto", "valeu")) for (review in listOf<suspend () -> Unit>({ cancelReview() }, { rescheduleReview() })) {
            db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
            db.dao().deleteConversation("chat")
            db.menus().delete("chat")
            book()
            review()
            assertTrue(BookingStore(db).cancel(booking().id))
            val result = result(text)
            val reply = requireNotNull(result.reply)
            assertTrue("$text: $reply", reply.contains("Esse agendamento mudou ou não está disponível."))
            assertFalse("$text: $reply", reply.contains("ainda *não foi"))
            assertTrue("conta no freio de 3", result.unrecognizedInput)
            assertEquals("CANCELLED", booking().status)
        }
    }

    @Test fun `it still counts against another robot and other texts keep the usual answer`() = runBlocking {
        book()
        rescheduleReview()
        assertTrue(result("cancelar").unrecognizedInput)
        assertTrue(result("para remarcar ou cancelar, ligue").unrecognizedInput)
        val usual = says("azul")
        assertTrue(usual, usual.startsWith("*Não consegui entender sua escolha.*"))
        assertFalse(usual, usual.contains("Para *cancelar* o agendamento"))
        says("1")
        assertEquals("COMPLETE", session().step)
    }
}
