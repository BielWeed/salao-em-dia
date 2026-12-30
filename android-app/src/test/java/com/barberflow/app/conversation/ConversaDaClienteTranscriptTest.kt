package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * A conversa inteira de um salão, como a cliente a vê, pelo caminho real do robô. Manicure só a Ana faz; Escova, Ana e Bia.
 * Grava em `android-app/build/conversas-estilos/CLIENTE-<ESTILO>.md` (o CI guarda a pasta) e conta as mensagens dela.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversaDaClienteTranscriptTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 9, 15) // terça-feira
    private val start = at(today, 10, 7)

    private fun at(date: LocalDate, hour: Int, minute: Int) =
        date.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private class Talk(
        private val db: AppDatabase,
        private val chat: String,
        private val label: String,
        private var clock: Long,
    ) {
        private val fake = FakeMessagingAdapter()
        val lines = StringBuilder()
        var clientMessages = 0
            private set
        var last = ""
            private set

        suspend fun says(text: String): String {
            clock += 5_000L
            clientMessages += 1
            val event = OperationalEvent("$chat-$clientMessages", text, clock, own = false)
            val before = fake.sent.size
            OperationalMessageProcessor(db = db, adapter = fake, enabled = { true }, now = { clock })
                .process(OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, label, listOf(event)))
            assertEquals("uma resposta para '$text'", before + 1, fake.sent.size)
            last = fake.sent.last().second
            lines.append("**Cliente:** $text\n\n**Robô:**\n$last\n\n")
            return last
        }

        /** Escolhe pelo texto da opção, como a pessoa faz. */
        suspend fun picks(option: String): String {
            val number = (0..10).firstOrNull { n ->
                last.lines().any { it.startsWith(MenuCopy.numberPrefix(n)) && it.contains(option) }
            } ?: error("opção '$option' não está em:\n$last")
            return says(number.toString())
        }

        suspend fun picksProfessionalIfAsked(name: String) {
            if (last.lines().any { it.contains("Qualquer disponível") && !it.contains("*Profissional:*") }) picks(name)
        }
    }

    private suspend fun seed(db: AppDatabase, style: String) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = zone.id))
        dao.saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 30, stylePresetId = style))
        dao.saveService(ServiceEntity("escova", "Escova", 60, 7000L))
        dao.saveService(ServiceEntity("manicure", "Manicure", 60, 4500L))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessional(ProfessionalEntity("bia", "Bia"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "manicure"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "escova"))
        dao.saveProfessionalService(ProfessionalServiceEntity("bia", "escova"))
        for (day in 2..6) {
            dao.saveWorkingHours(WorkingHoursEntity("ana-$day", "ana", day, 9 * 60, 13 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("bia-$day", "bia", day, 13 * 60, 18 * 60))
        }
    }

    private suspend fun known(db: AppDatabase, chat: String, id: String, name: String) {
        db.dao().saveClient(ClientEntity(id, name, "", source = null, nameConfirmed = true))
        val bindings = ConversationBindings(db)
        bindings.observe(chat, name, start)
        assertTrue(bindings.link(chat, id))
        assertTrue(bindings.resume(chat, 0L))
    }

    private fun chat(n: Int) = "wa:" + n.toString().padEnd(64, '0')

    private suspend fun book(db: AppDatabase, id: String, client: String, professional: String, service: String, startsAt: Long) =
        assertTrue(
            BookingStore(db, now = { start }).reserve(
                AppointmentEntity(id, client, professional, service, startsAt, startsAt + 60 * 60_000L, "CONFIRMED"),
            ),
        )

    private suspend fun run(style: String): Map<String, Talk> {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            seed(db, style)
            val talks = linkedMapOf<String, Talk>()

            talks["Primeira vez, serviço que só uma profissional faz"] = Talk(db, chat(1), "Contato", start).apply {
                says("oi")
                says("Carla Teste")
                picks("Agendar")
                picks("Manicure")
                picksProfessionalIfAsked("Ana")
                picks("17/09")
                picks("10:00")
                assertTrue(last.contains("Ana"))
                picks("Confirmar")
                assertTrue(last.contains("Ana"))
            }

            known(db, chat(2), "c2", "Duda Teste")
            talks["Cliente que volta, serviço com duas profissionais"] = Talk(db, chat(2), "Duda Teste", start).apply {
                says("oi")
                picks("Agendar")
                picks("Escova")
                assertTrue("com duas profissionais a pergunta continua", last.contains("Bia"))
                picks("Bia")
                picks("17/09")
                picks("14:00")
                picks("Confirmar")
            }

            known(db, chat(3), "c3", "Eva Teste")
            book(db, "ap3", "c3", "ana", "manicure", at(today.plusDays(1), 9, 0))
            talks["Remarcar"] = Talk(db, chat(3), "Eva Teste", start).apply {
                says("oi")
                picks("Consultar")
                picks("Manicure")
                picks("Reagendar")
                picks("18/09")
                picks("11:00")
                picks("Confirmar")
            }

            known(db, chat(4), "c4", "Fabi Teste")
            book(db, "ap4", "c4", "ana", "manicure", at(today.plusDays(1), 11, 0))
            talks["Cancelar"] = Talk(db, chat(4), "Fabi Teste", start).apply {
                says("oi")
                picks("Consultar")
                picks("Manicure")
                picks("Cancelar")
                picks("Confirmar")
            }

            known(db, chat(5), "c5", "Gabi Teste")
            talks["Resposta errada, voltar e corrigir"] = Talk(db, chat(5), "Gabi Teste", start).apply {
                says("oi")
                says("quero fazer a unha")
                picks("Agendar")
                picks("Manicure")
                picksProfessionalIfAsked("Ana")
                says("quinta de manhã")
                picks("17/09")
                picks("Voltar")
                picks("Voltar")
                picksBackToServices()
                picks("Manicure")
                picksProfessionalIfAsked("Ana")
                picks("17/09")
                picks("11:00")
                picks("Corrigir")
                picks("12:00")
                picks("Confirmar")
            }

            known(db, chat(7), "c7", "Ivi Teste")
            talks["Escrevendo o que quer, em vez do número"] = Talk(db, chat(7), "Ivi Teste", start).apply {
                says("oi")
                picks("Agendar")
                says("quero fazer escova")
                says("com a Bia")
                picks("17/09")
                picks("15:00")
                says("ok")
                assertTrue(last, db.dao().appointments().first().any { it.clientId == "c7" })
            }

            known(db, chat(8), "c8", "Jana Teste")
            talks["Nome errado e algo que o salão não faz"] = Talk(db, chat(8), "Jana Teste", start).apply {
                says("oi")
                picks("Agendar")
                says("manicuri")
                says("não")
                says("massagem")
                says("quero fazer a unha")
                says("sim")
                picks("18/09")
                picks("10:00")
                picks("Confirmar")
                assertTrue(last, db.dao().appointments().first().any { it.clientId == "c8" })
            }

            known(db, chat(11), "c11", "Lia Teste")
            talks["Cumprimentos no meio da conversa"] = Talk(db, chat(11), "Lia Teste", start).apply {
                says("oi")
                picks("Agendar")
                says("opa")
                says("opa, quero fazer a unha")
                says("sim")
                says("tá aí?")
                picks("18/09")
                picks("12:00")
                says("valeu")
                assertFalse(last, db.dao().appointments().first().any { it.clientId == "c11" })
                says("ok")
                assertTrue(last, db.dao().appointments().first().any { it.clientId == "c11" })
            }

            for (day in 0L..6L) for (hour in 9..12) {
                val at = at(today.plusDays(day), hour, 0)
                if (at <= start || today.plusDays(day).dayOfWeek.value !in 2..6) continue
                // O que já está ocupado pelas conversas acima recusa: tudo bem, o dia fica cheio do mesmo jeito.
                BookingStore(db, now = { start }).reserve(
                    AppointmentEntity("cheio-$day-$hour", "c2", "ana", "manicure", at, at + 60 * 60_000L, "CONFIRMED"),
                )
            }
            known(db, chat(6), "c6", "Helo Teste")
            talks["Semana sem horário e pedido de atendente"] = Talk(db, chat(6), "Helo Teste", start).apply {
                says("oi")
                picks("Agendar")
                picks("Manicure")
                picksProfessionalIfAsked("Ana")
                assertTrue(last, last.contains("Nenhum dia disponível"))
                says("0")
                picks("atendente")
            }

            db.dao().saveService(ServiceEntity("pedicure", "Pedicure", 60, 5000L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("bia", "pedicure"))
            known(db, chat(9), "c9", "Kika Teste")
            talks["Palavra que serve para mais de um serviço"] = Talk(db, chat(9), "Kika Teste", start).apply {
                says("oi")
                picks("Agendar")
                says("quero fazer a unha")
                picks("Pedicure")
                picks("17/09")
                picks("16:00")
                says("pode confirmar")
                assertTrue(last, db.dao().appointments().first().any { it.clientId == "c9" })
            }
            return talks
        } finally {
            db.close()
        }
    }

    private suspend fun Talk.picksBackToServices() {
        if (last.lines().none { it.contains("Manicure") }) picks("Voltar")
    }

    @Test
    fun `writes the whole salon conversation as the client sees it in every style`() = runBlocking {
        val cwd = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val module = if (File(cwd, "android-app/build.gradle.kts").isFile) File(cwd, "android-app") else cwd
        val folder = File(module, "build/conversas-estilos").apply { mkdirs() }
        for (style in ConversationStyles.presetIds) {
            val talks = run(style)
            File(folder, "CLIENTE-$style.md").writeText(
                buildString {
                    append("# Conversa do salão: ${ConversationStyles.label(style)}\n\n")
                    talks.forEach { (title, talk) -> append("- $title: ${talk.clientMessages} mensagens da cliente\n") }
                    talks.forEach { (title, talk) -> append("\n---\n\n## $title\n\n${talk.lines}") }
                },
            )
        }
    }
}
