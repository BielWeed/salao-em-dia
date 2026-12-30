package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** "Opa" e, no balão seguinte, o pedido, com a resposta do "opa" ainda na fila: o pedido é atendido, numa resposta só. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PedidoEmDoisBaloesTest {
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

    private inner class Chat(private val sameBatch: Boolean) {
        val id = "chat-${event++}"
        private val batch = PersistentConversationCoordinator(db)
        suspend fun says(text: String): ProcessResult =
            (if (sameBatch) batch else PersistentConversationCoordinator(db)).process("e-${event++}", id, "client", text, now, preservePendingPrompt = true)
        /** A resposta sai antes da próxima mensagem. */
        suspend fun answered(text: String): String {
            val result = says(text)
            result.outboxId?.let { db.openHelper.writableDatabase.execSQL("UPDATE outbox SET state='SENT' WHERE id='$it'") }
            return requireNotNull(result.reply) { "sem resposta para \"$text\"" }
        }
        suspend fun session() = requireNotNull(db.dao().conversation(id))
        suspend fun waiting() = db.dao().pendingOutboxForConversation(id).map { it.body }
    }

    private suspend fun chat(place: String, sameBatch: Boolean) = Chat(sameBatch).apply {
        for (text in if (place == "SERVICE") listOf("oi", "1") else listOf("oi", "1", "manicure")) answered(text)
        assertEquals(place, session().step)
    }

    @Test fun `the request goes ahead of the answer still in the queue`() = runBlocking {
        val requests = listOf("SERVICE" to "manicuri", "SERVICE" to "quero fazer a unha", "SERVICE" to "escova", "SERVICE" to "manicure",
            "PROFESSIONAL" to "carlla", "PROFESSIONAL" to "ana ou carla", "PROFESSIONAL" to "quero com a carla")
        for ((place, request) in requests) for (first in listOf("opa", "xyzw")) for (sameBatch in listOf(true, false)) {
            val label = "$place / $first / $request / mesmo lote: $sameBatch"
            val slow = chat(place, sameBatch)
            slow.answered(first)
            val expected = slow.answered(request)
            val fast = chat(place, sameBatch)
            fast.says(first)
            assertEquals(label, expected, fast.says(request).reply)
            assertEquals("$label: sai uma mensagem só", listOf(expected), fast.waiting())
            assertEquals(label, slow.session().step, fast.session().step)
        }
    }

    @Test fun `what names nothing keeps the single answer in the queue`() = runBlocking {
        for (place in listOf("SERVICE", "PROFESSIONAL")) for (second in listOf("tudo bem?", "boa noite", "massagem", "zuleica", "kkkk", "ok", "não"))
            for (sameBatch in listOf(true, false)) {
                val label = "$place / $second / mesmo lote: $sameBatch"
                val chat = chat(place, sameBatch)
                val first = requireNotNull(chat.says("opa").reply)
                assertNull(label, chat.says(second).reply)
                assertEquals(label, listOf(first), chat.waiting())
                assertEquals(label, place, chat.session().step)
            }
    }

    @Test fun `a number in the burst never picks from a list that was not seen`() = runBlocking {
        for (sameBatch in listOf(true, false)) for (answer in listOf("1", "2", "sim")) {
            val chat = chat("SERVICE", sameBatch)
            chat.says("opa")
            val question = requireNotNull(chat.says("quero fazer a unha").reply)
            assertNull(answer, chat.says(answer).reply)
            assertEquals(listOf(question), chat.waiting())
            assertNull(chat.session().service)
        }
        assertEquals(emptyList<Any>(), db.dao().appointments().first())
    }

    @Test fun `the exact name after a doubtful one still chooses like before`() = runBlocking {
        for (sameBatch in listOf(true, false)) for (doubt in listOf("manicuri", "quero fazer a unha")) {
            val chat = chat("SERVICE", sameBatch)
            for (text in listOf("opa", doubt)) chat.says(text)
            chat.answered("manicure")
            assertEquals("$doubt / $sameBatch", "PROFESSIONAL", chat.session().step)
            assertEquals("manicure", chat.session().service)
            for (text in listOf("opa", "carlla")) chat.says(text)
            chat.answered("carla")
            assertEquals("DATE", chat.session().step)
            assertEquals("carla", chat.session().professional)
        }
    }

    @Test fun `a second doubtful name replaces the first one`() = runBlocking {
        for (sameBatch in listOf(true, false)) {
            val chat = chat("SERVICE", sameBatch)
            for (text in listOf("opa", "manicuri")) chat.says(text)
            val options = chat.answered("escova")
            assertTrue(options, options.startsWith("Encontrei estas opções:"))
            chat.answered("2")
            assertEquals("progressive", chat.session().service)
        }
    }

    @Test fun `a list still in the queue leaves first and cancelling only opens the bookings`() = runBlocking {
        for (sameBatch in listOf(true, false)) {
            val chat = Chat(sameBatch)
            chat.answered("oi")
            val list = requireNotNull(chat.says("1").reply)
            assertNull(chat.says("quero fazer a unha").reply)
            assertEquals(listOf(list), chat.waiting())
        }
        val chat = chat("SERVICE", true)
        chat.says("opa")
        val reply = chat.answered("quero cancelar minha escova")
        assertTrue(reply, reply.startsWith("Você ainda não tem próximos horários marcados."))
    }
}
