package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Golden copy of the physically validated factory replies. No template row may change a single
 * byte of these messages: every promotion of frozen text to an editable template must keep this
 * suite green with no saved rows, proving the factory output stayed exactly as validated.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationFrozenCopyTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private suspend fun send(text: String, menusOnly: Boolean) =
        PersistentConversationCoordinator(db).process("gold-${event++}", "chat", "client", text, now)
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }
    @After fun cleanup() { db.close() }

    private val timeLines = "*🌅 Manhã*\n1️⃣ 09:30\n2️⃣ 10:00\n3️⃣ 10:30\n4️⃣ 11:00\n5️⃣ 11:30\n\n" +
        "*☀️ Tarde*\n6️⃣ 12:00\n7️⃣ 12:30\n8️⃣ 13:00\n\n" +
        "9️⃣ Ver mais horários"

    @Test fun `menus booking replies stay byte identical with no saved templates`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
        assertEquals(
            "*Olá, Maria!* Que bom ter você por aqui. ✨\n\nComo podemos ajudar?\n\n1️⃣ *Agendar horário*\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n\nResponda com o *número* da opção.",
            send("oi", menusOnly = true).reply)
        assertEquals(
            "✨ *Vamos agendar seu horário*\n\nQual serviço você deseja?\n\n1️⃣ Corte — R$ 19,90 · 30 min\n\nResponda com o *número* do serviço. Ou só escreva o que você quer, que a gente verifica.\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
        assertEquals(
            "*Boa escolha!* Agora vamos escolher o profissional.\n\nCom quem você quer agendar?\n\n1️⃣ João\n2️⃣ Pedro\n3️⃣ Qualquer disponível\n\nResponda com o *número* do profissional. Ou só escreva o nome.\n4️⃣ Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
        assertEquals(
            "📅 *Qual dia fica melhor para você?*\n\n1️⃣ Hoje 16/09\n\nResponda com o *número* do dia.\n2️⃣ Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
        assertEquals(
            "⏰ *Escolha o melhor horário:*\n\n$timeLines\n\nResponda com o *número* do horário.\n🔟 Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
        assertEquals(
            "📅 *Confira os detalhes antes de confirmar:*\n\n*Serviço:* Corte\n*Profissional:* João\n*Dia:* quarta, 16/09/2026\n*Hora:* 09:30\n\n1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
        assertEquals(
            "✅ *Horário confirmado*, *Maria*! Te esperamos por aqui.\n\n📅 *Dia:* quarta, 16/09/2026\n⏰ *Hora:* 09:30\n✨ *Serviço:* Corte\n💰 *Valor total:* R$ 19,90\n⏱️ *Duração:* cerca de 30 min (termina por volta de 10:00)\n👤 *Profissional:* João\n\nSe precisar mudar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
    }

    @Test fun `stored menusOnly false still emits byte identical numbers-only replies`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = false))
        assertEquals(
            "*Olá, Maria!* Que bom ter você por aqui. ✨\n\nComo podemos ajudar?\n\n1️⃣ *Agendar horário*\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n\nResponda com o *número* da opção.",
            send("oi", menusOnly = false).reply)
        assertEquals(
            "✨ *Vamos agendar seu horário*\n\nQual serviço você deseja?\n\n1️⃣ Corte — R$ 19,90 · 30 min\n\nResponda com o *número* do serviço. Ou só escreva o que você quer, que a gente verifica.\n0️⃣ Menu principal",
            send("1", menusOnly = false).reply)
        assertEquals(
            "*Boa escolha!* Agora vamos escolher o profissional.\n\nCom quem você quer agendar?\n\n1️⃣ João\n2️⃣ Pedro\n3️⃣ Qualquer disponível\n\nResponda com o *número* do profissional. Ou só escreva o nome.\n4️⃣ Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = false).reply)
        assertEquals(
            "📅 *Qual dia fica melhor para você?*\n\n1️⃣ Hoje 16/09\n\nResponda com o *número* do dia.\n2️⃣ Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = false).reply)
        assertEquals(
            "⏰ *Escolha o melhor horário:*\n\n$timeLines\n\nResponda com o *número* do horário.\n🔟 Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = false).reply)
        assertEquals(
            "📅 *Confira os detalhes antes de confirmar:*\n\n*Serviço:* Corte\n*Profissional:* João\n*Dia:* quarta, 16/09/2026\n*Hora:* 09:30\n\n1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal",
            send("1", menusOnly = false).reply)
        assertEquals(
            "✅ *Horário confirmado*, *Maria*! Te esperamos por aqui.\n\n📅 *Dia:* quarta, 16/09/2026\n⏰ *Hora:* 09:30\n✨ *Serviço:* Corte\n💰 *Valor total:* R$ 19,90\n⏱️ *Duração:* cerca de 30 min (termina por volta de 10:00)\n👤 *Profissional:* João\n\nSe precisar mudar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n0️⃣ Menu principal",
            send("1", menusOnly = false).reply)
    }

    @Test fun `menus cancel flow stays byte identical with no saved templates`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
        listOf("oi", "1", "1", "1", "1", "1", "1").forEach { send(it, menusOnly = true) }
        assertEquals(
            "📅 *Seus próximos horários*\n\n1️⃣ Corte com João, quarta, 16/09/2026 às 09:30\n\nResponda com o *número* para reagendar ou cancelar.\n0️⃣ Menu principal",
            send("menu", menusOnly = true).let { send("2", menusOnly = true).reply })
        assertEquals(
            "*Corte com João, quarta, 16/09/2026 às 09:30*\n\n1️⃣ *Reagendar*\n2️⃣ *Cancelar*\n\nResponda com o *número*.\n3️⃣ Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
        assertEquals(
            "📅 *Confira os detalhes antes de confirmar:*\n\nCancelar *Corte com João, quarta, 16/09/2026 às 09:30*?\n\n1️⃣ *Confirmar cancelamento*\n2️⃣ *Voltar ao menu*",
            send("2", menusOnly = true).reply)
        assertEquals(
            "*Agendamento cancelado*, *Maria*. Quando quiser, podemos marcar outro horário.\n\n*Corte* com *João*, quarta, 16/09/2026 às 09:30.\n\nPara marcar outro horário, volte ao menu principal.\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
    }

    @Test fun `occupied time warning opens the next menu byte identically`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
        listOf("oi", "1", "1", "1", "1").forEach { send(it, menusOnly = true) }
        val taken = Instant.parse("2026-09-16T12:30:00Z").toEpochMilli()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("bk", "client", "barber", "cut", taken, taken + 30 * 60_000L, "CONFIRMED")))
        assertEquals(
            "Esse horário acabou de ser ocupado. Escolha outro:\n\n" +
                "*🌅 Manhã*\n1️⃣ 10:00\n2️⃣ 10:30\n3️⃣ 11:00\n4️⃣ 11:30\n\n" +
                "*☀️ Tarde*\n5️⃣ 12:00\n6️⃣ 12:30\n7️⃣ 13:00\n8️⃣ 13:30\n\n" +
                "9️⃣ Ver mais horários\n\n" +
                "Responda com o *número* do horário.\n🔟 Voltar\n0️⃣ Menu principal",
            send("1", menusOnly = true).reply)
    }
}
