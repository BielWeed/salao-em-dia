package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ServicePriceFlowTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0

    private suspend fun send(text: String, chat: String = "chat") =
        PersistentConversationCoordinator(db).process("price-${event++}", chat, "client", text, now)

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L))
        db.dao().saveService(ServiceEntity("free", "Retoque", 15, 0L))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        // No salão cada profissional só atende os serviços vinculados a ela.
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "free"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "free"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `paid service shows price in menu and summaries`() = runBlocking {
        send("oi")
        val services = send("1").reply!!
        assertTrue(services.contains("1️⃣ Corte — R$ 35 · 30 min"))
        assertTrue(services.contains("2️⃣ Retoque · 15 min"))
        assertFalse(services.contains("R$ 0"))

        send("1") // Corte
        send("1") // João
        send("1") // Hoje 16/09
        send("1") // 09:30
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val confirmedReply = requireNotNull(confirmed.reply)
        assertTrue(
            confirmedReply,
            confirmedReply.contains("✨ *Serviço:* Corte\n💰 *Valor total:* R$ 35\n⏱️ *Duração:* cerca de 30 min (termina por volta de 10:00)\n👤 *Profissional:* João"),
        )

        // Remarcação também exibe o valor total.
        listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
        val rescheduled = send("1")
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        val rescheduledReply = requireNotNull(rescheduled.reply)
        assertTrue(
            rescheduledReply,
            Regex("✨ \\*Serviço:\\* Corte\n💰 \\*Valor total:\\* R\\$ 35\n⏱️ \\*Duração:\\* cerca de 30 min \\(termina por volta de \\d{2}:\\d{2}\\)\n👤 \\*Profissional:\\* João").containsMatchIn(rescheduledReply),
        )
    }

    @Test
    fun `reschedule after editing service duration keeps the original booked window`() = runBlocking {
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)

        // O dono aumenta o Corte para 60 min depois que o cliente já marcou: a remarcação mantém a janela reservada (30 min).
        db.dao().saveService(ServiceEntity("cut", "Corte", 60, 3500L))
        listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
        val rescheduled = send("1")
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        val rescheduledReply = requireNotNull(rescheduled.reply)
        assertTrue(rescheduledReply, rescheduledReply.contains("⏱️ *Duração:* cerca de 30 min (termina por volta de "))
        assertFalse(rescheduledReply, rescheduledReply.contains("cerca de 1 h"))
    }

    @Test
    fun `free service hides price in menu and summaries`() = runBlocking {
        send("oi")
        val services = send("1").reply!!
        assertTrue(services.contains("2️⃣ Retoque · 15 min"))
        assertFalse(services.contains("R$ 0"))

        send("2") // Retoque (grátis)
        send("1") // João
        send("1") // Hoje 16/09
        send("1") // 09:15
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val confirmedReply = requireNotNull(confirmed.reply)
        assertTrue(
            confirmedReply,
            confirmedReply.contains("✨ *Serviço:* Retoque\n⏱️ *Duração:* cerca de 15 min (termina por volta de 09:30)\n👤 *Profissional:* João"),
        )
        assertFalse(confirmedReply.contains("Valor total"))
        assertFalse(confirmedReply.contains("R$ 0"))
        assertFalse(confirmedReply.contains("{{"))

        // Remarcação de serviço grátis também omite a linha de valor.
        listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
        val rescheduled = send("1")
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        val rescheduledReply = requireNotNull(rescheduled.reply)
        assertTrue(
            rescheduledReply,
            rescheduledReply.contains("✨ *Serviço:* Retoque\n⏱️ *Duração:* cerca de 15 min (termina por volta de ") && rescheduledReply.contains(")\n👤 *Profissional:* João"),
        )
        assertFalse(rescheduledReply.contains("Valor total"))
        assertFalse(rescheduledReply.contains("{{"))
    }

    @Test
    fun `legacy menu snapshot without detail still works`() = runBlocking {
        send("oi")
        send("1")
        val cutRev = JSONArray(listOf("cut", "Corte", 30, 3500L, true)).toString()
        val freeRev = JSONArray(listOf("free", "Retoque", 15, 0L, true)).toString()
        val legacyJson = JSONObject().put(
            "items",
            JSONArray()
                .put(JSONObject().put("id", "cut").put("label", "Corte").put("revision", cutRev))
                .put(JSONObject().put("id", "free").put("label", "Retoque").put("revision", freeRev)),
        ).toString()
        db.menus().save(ConversationMenuEntity("chat", "SERVICES", legacyJson, now))

        val loaded = requireNotNull(MenuSnapshot.read(db.menus().get("chat")))
        assertEquals("", loaded.items[0].detail)
        assertEquals("1️⃣ Corte\n2️⃣ Retoque", loaded.lines())

        val picked = send("1")
        assertEquals(Step.PROFESSIONAL, picked.session.step)
        assertEquals("cut", picked.session.service)

        send("1") // João
        send("1") // Hoje 16/09
        send("1") // 09:30
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertTrue(confirmed.reply!!.contains("💰 *Valor total:* R$ 35"))
    }

    @Test
    fun `formal style omits emoji on total value line`() = runBlocking {
        db.dao().saveConversationPreferences(
            ConversationPreferencesEntity(
                stylePresetId = ConversationStyles.FORMAL,
                styleEmojis = false,
                styleFormal = true,
            ),
        )
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val confirmedReply = requireNotNull(confirmed.reply)
        assertTrue(
            confirmedReply,
            confirmedReply.contains("*Serviço:* Corte\n*Valor total:* R$ 35\n*Duração:* cerca de 30 min (termina por volta de 10:00)\n*Profissional:* João"),
        )
        assertFalse(confirmedReply.contains("💰"))
    }

    @Test
    fun `reschedule after service reprice keeps original booked price while new booking uses new price`() = runBlocking {
        // Cliente marca Corte por R$ 35.
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val bookedId = requireNotNull(confirmed.bookingId)
        assertEquals(3500L, db.dao().appointment(bookedId)?.priceCents)
        assertTrue(confirmed.reply!!.contains("💰 *Valor total:* R$ 35"))

        // Dono reajusta Corte de R$ 35 para R$ 50.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 5000L))

        // Ao remarcar, o robô mantém o valor guardado (R$ 35) tanto na resposta quanto no banco.
        listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
        val rescheduled = send("1")
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        val rescheduledReply = requireNotNull(rescheduled.reply)
        assertTrue(rescheduledReply, rescheduledReply.contains("💰 *Valor total:* R$ 35"))
        assertFalse(rescheduledReply, rescheduledReply.contains("R$ 50"))
        assertEquals(3500L, db.dao().appointment(bookedId)?.priceCents)

        // Marcação nova depois do reajuste usa o preço novo (R$ 50).
        listOf("menu", "1", "1", "1", "1", "1").forEach { send(it) }
        val secondConfirmed = send("1")
        assertEquals(Step.COMPLETE, secondConfirmed.session.step)
        val secondId = requireNotNull(secondConfirmed.bookingId)
        assertEquals(5000L, db.dao().appointment(secondId)?.priceCents)
        assertTrue(secondConfirmed.reply!!.contains("💰 *Valor total:* R$ 50"))
        assertEquals(2, db.dao().appointments().first().size)
    }

    @Test
    fun `legacy appointment with zero priceCents falls back to current service price when rescheduling`() = runBlocking {
        // Simula agendamento legado sem preço gravado (0) e serviço atualizado para R$ 50.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 5000L))
        val legacyStart = now + 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("legacy-zero", "client", "barber", "cut", legacyStart, legacyStart + 30 * 60_000L, "CONFIRMED", priceCents = 0L),
        )

        listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
        val rescheduled = send("1")
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        assertTrue(rescheduled.reply!!, rescheduled.reply!!.contains("💰 *Valor total:* R$ 50"))
    }

    @Test
    fun `reply formatter passes real zone and date to formatServiceDuration across DST and rollover`() = runBlocking {
        db.dao().saveService(ServiceEntity("hour", "Corte longo", 60, 3500L))
        db.dao().saveService(ServiceEntity("ninety", "Escova longa", 90, 5000L))
        val formatter = ConversationReplyFormatter(db)
        val prefs = ConversationPreferencesEntity()

        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/New_York"))
        val springForward = formatter.format(
            Transition(
                Session(step = Step.COMPLETE, service = "hour", professional = "barber", date = "2026-03-08", time = "01:30"),
                "",
                messageKey = "confirmed_details",
            ),
            clientId = "client",
            preferences = prefs,
        )
        assertTrue(springForward, springForward.contains("⏱️ *Duração:* cerca de 1 h (termina por volta de 03:30)"))

        val fallBack = formatter.format(
            Transition(
                Session(step = Step.COMPLETE, service = "ninety", professional = "barber", date = "2026-11-01", time = "00:30"),
                "",
                messageKey = "confirmed_details",
            ),
            clientId = "client",
            preferences = prefs,
        )
        assertTrue(fallBack, fallBack.contains("⏱️ *Duração:* cerca de 1 h 30 min (termina por volta de 01:00)"))

        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        val rollover = formatter.format(
            Transition(
                Session(step = Step.COMPLETE, service = "hour", professional = "barber", date = "2026-12-16", time = "23:30"),
                "",
                messageKey = "confirmed_details",
            ),
            clientId = "client",
            preferences = prefs,
        )
        assertTrue(rollover, rollover.contains("⏱️ *Duração:* cerca de 1 h (termina por volta de 00:30 do dia seguinte)"))
    }
}
