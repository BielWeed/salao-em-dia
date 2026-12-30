package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Fluxos de agendamento, remarcação e cancelamento na virada de 2026 para 2027. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViradaDoAnoTest {
    private val zona: ZoneId = ZoneId.of("America/Sao_Paulo")
    private lateinit var db: AppDatabase
    private lateinit var coordinator: PersistentConversationCoordinator
    private var relogioMs: Long = 0L
    private var sequenciaEvento: Int = 0

    @Before
    fun configurar(): Unit = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        coordinator = PersistentConversationCoordinator(db)
        relogioMs = instante(2026, 12, 30, 10, 0)
        sequenciaEvento = 0

        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = zona.id))
        db.dao().saveClient(ClientEntity(id = CLIENTE_ID, name = "Lucas Ferreira", phone = "", nameConfirmed = true))
        db.dao().saveService(ServiceEntity(id = SERVICO_ID, name = "Corte", durationMinutes = 30, priceCents = 3500L))
        db.dao().saveProfessional(ProfessionalEntity(id = PROFISSIONAL_ID, name = "Rafael"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        // Salão: o profissional só atende o serviço vinculado.
        db.dao().saveProfessionalService(ProfessionalServiceEntity(PROFISSIONAL_ID, SERVICO_ID))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", SERVICO_ID))
        // Expediente todos os dias (1=segunda .. 7=domingo) das 09:00 às 18:00.
        for (diaDaSemana in 1..7) {
            db.dao().saveWorkingHours(
                WorkingHoursEntity(
                    id = "exp-$diaDaSemana",
                    professionalId = PROFISSIONAL_ID,
                    dayOfWeek = diaDaSemana,
                    startMinute = 9 * 60,
                    endMinute = 18 * 60,
                ),
            )
        }
    }

    @After
    fun encerrar() {
        db.close()
    }

    private fun instante(ano: Int, mes: Int, dia: Int, hora: Int, minuto: Int): Long =
        LocalDateTime.of(ano, mes, dia, hora, minuto).atZone(zona).toInstant().toEpochMilli()

    private suspend fun enviar(texto: String, chat: String = CHAT_ID): ProcessResult =
        coordinator.process("evt-${sequenciaEvento++}", chat, CLIENTE_ID, texto, relogioMs)

    /** Lê o menu enviado pelo robô e devolve o número da única opção que contém [trecho]. */
    private fun numeroDaOpcao(menu: String?, trecho: String): String {
        val texto = requireNotNull(menu) { "O robô não enviou menu para localizar '$trecho'." }
        val encontrada = texto.lineSequence()
            .map { it.trim() }
            .mapNotNull { linha ->
                val token = linha.substringBefore(' ', missingDelimiterValue = "")
                val numero = menuOptionNumber(token.trim('*')) ?: return@mapNotNull null
                if (token != MenuCopy.numberPrefix(numero)) return@mapNotNull null
                val rotulo = linha.substringAfter(' ', missingDelimiterValue = "")
                if (rotulo.contains(trecho)) numero.toString() else null
            }
            .singleOrNull()
        return requireNotNull(encontrada) {
            "Não encontrei opção única com '$trecho' no menu:\n$texto"
        }
    }

    /** Percorre menu principal, serviço e profissional lendo cada número das respostas. */
    private suspend fun abrirMenuDeDias(chat: String = CHAT_ID): ProcessResult {
        val principal = enviar("oi", chat)
        val servicos = enviar(numeroDaOpcao(principal.reply, "Agendar horário"), chat)
        val profissionais = enviar(numeroDaOpcao(servicos.reply, "Corte"), chat)
        return enviar(numeroDaOpcao(profissionais.reply, "Rafael"), chat)
    }

    /** Grava um agendamento confirmado usando o relógio controlado do teste. */
    private suspend fun reservarConfirmado(id: String, ano: Int, mes: Int, dia: Int, hora: Int, minuto: Int) {
        val inicio = instante(ano, mes, dia, hora, minuto)
        assertTrue(
            "Falha ao reservar agendamento inicial $id",
            BookingStore(db, now = { relogioMs }).reserve(
                AppointmentEntity(
                    id = id,
                    clientId = CLIENTE_ID,
                    professionalId = PROFISSIONAL_ID,
                    serviceId = SERVICO_ID,
                    startsAtEpochMs = inicio,
                    endsAtEpochMs = inicio + DURACAO_MS,
                    status = "CONFIRMED",
                ),
            ),
        )
    }

    @Test
    fun `marca em 30 de dezembro de 2026 para 2 de janeiro de 2027 as 10h`(): Unit = runBlocking {
        relogioMs = instante(2026, 12, 30, 10, 0)

        val menuDias = abrirMenuDeDias()
        assertEquals(Step.DATE, menuDias.session.step)

        val menuHorarios = enviar(numeroDaOpcao(menuDias.reply, "02/01"))
        assertEquals(Step.TIME, menuHorarios.session.step)
        assertEquals("2027-01-02", menuHorarios.session.date)

        val revisao = enviar(numeroDaOpcao(menuHorarios.reply, "10:00"))
        assertEquals(Step.REVIEW, revisao.session.step)

        val confirmacao = enviar(numeroDaOpcao(revisao.reply, "Confirmar"))
        assertEquals(Step.COMPLETE, confirmacao.session.step)

        val respostaFinal = requireNotNull(confirmacao.reply)
        assertTrue("Resposta final deve trazer 02/01/2027:\n$respostaFinal", respostaFinal.contains("02/01/2027"))

        val agendamentos = db.dao().appointments().first()
        assertEquals(1, agendamentos.size)
        val gravado = agendamentos.single()
        val inicioEsperado = instante(2027, 1, 2, 10, 0)
        assertEquals(inicioEsperado, gravado.startsAtEpochMs)
        assertEquals(inicioEsperado + DURACAO_MS, gravado.endsAtEpochMs)
        assertEquals("CONFIRMED", gravado.status)
    }

    @Test
    fun `escolhe 1 de janeiro apos a meia noite mantendo 2027-01-01 na sessao e no agendamento`(): Unit = runBlocking {
        // Conversa aberta em 31/12/2026 às 23:58; o menu de dias já oferece 01/01.
        relogioMs = instante(2026, 12, 31, 23, 58)
        val menuDias = abrirMenuDeDias()
        assertEquals(Step.DATE, menuDias.session.step)
        val opcaoPrimeiroDeJaneiro = numeroDaOpcao(menuDias.reply, "01/01")

        // Cliente escolhe 01/01 depois da virada do ano.
        relogioMs = instante(2027, 1, 1, 0, 1)
        val menuHorarios = enviar(opcaoPrimeiroDeJaneiro)
        assertEquals(Step.TIME, menuHorarios.session.step)
        assertEquals("2027-01-01", menuHorarios.session.date)
        assertEquals("2027-01-01", db.dao().conversation(CHAT_ID)?.date)

        val revisao = enviar(numeroDaOpcao(menuHorarios.reply, "10:00"))
        assertEquals(Step.REVIEW, revisao.session.step)
        assertEquals("2027-01-01", db.dao().conversation(CHAT_ID)?.date)

        val confirmacao = enviar(numeroDaOpcao(revisao.reply, "Confirmar"))
        assertEquals(Step.COMPLETE, confirmacao.session.step)
        val respostaFinal = requireNotNull(confirmacao.reply)
        assertTrue("Resposta final deve trazer 01/01/2027:\n$respostaFinal", respostaFinal.contains("01/01/2027"))

        val agendamentos = db.dao().appointments().first()
        assertEquals(1, agendamentos.size)
        val gravado = agendamentos.single()
        assertEquals(instante(2027, 1, 1, 10, 0), gravado.startsAtEpochMs)
        assertEquals(
            LocalDate.of(2027, 1, 1),
            Instant.ofEpochMilli(gravado.startsAtEpochMs).atZone(zona).toLocalDate(),
        )
        assertEquals("CONFIRMED", gravado.status)
    }

    @Test
    fun `escolher 31 de dezembro apos a meia noite nao grava e reenvia menu sem 31 de dezembro`(): Unit = runBlocking {
        // O menu de dias só mostra 31/12 enquanto houver horário livre no dia; estendemos quinta (31/12)
        // até 24h e o timeout para 60 min para abrir às 23:25 (23:30 livre) e escolher às 00:03 de 01/01.
        db.dao().saveWorkingHours(WorkingHoursEntity("exp-4", PROFISSIONAL_ID, 4, 9 * 60, 24 * 60))
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 60))

        relogioMs = instante(2026, 12, 31, 23, 25)
        val menuDias = abrirMenuDeDias()
        assertEquals(Step.DATE, menuDias.session.step)
        val opcao31DeDezembro = numeroDaOpcao(menuDias.reply, "31/12")

        // Já em 01/01/2027 às 00:03, o cliente tenta escolher a opção antiga de 31/12.
        relogioMs = instante(2027, 1, 1, 0, 3)
        val resposta = enviar(opcao31DeDezembro)
        assertEquals(Step.DATE, resposta.session.step)
        assertNull(resposta.session.date)
        assertNull(db.dao().conversation(CHAT_ID)?.date)
        assertTrue("Nada deve ser gravado para 31/12", db.dao().appointments().first().isEmpty())

        val novoMenu = requireNotNull(resposta.reply)
        assertFalse("Novo menu de dias não pode oferecer 31/12:\n$novoMenu", novoMenu.contains("31/12"))
        assertTrue("Novo menu de dias deve oferecer 01/01:\n$novoMenu", novoMenu.contains("01/01"))
        // Confirma que o novo menu realmente traz opções numeradas válidas a partir de 01/01.
        numeroDaOpcao(novoMenu, "01/01")

        val snapshot = requireNotNull(MenuSnapshot.read(db.menus().get(CHAT_ID)))
        assertEquals("DATE", snapshot.kind)
        assertTrue("Snapshot atualizado não pode manter 2026-12-31", snapshot.items.none { it.id == "2026-12-31" })
        assertTrue("Snapshot atualizado deve oferecer 2027-01-01", snapshot.items.any { it.id == "2027-01-01" })
    }

    @Test
    fun `remarca em 31 de dezembro de 2026 agendamento de 2 para 3 de janeiro de 2027`(): Unit = runBlocking {
        relogioMs = instante(2026, 12, 31, 10, 0)
        reservarConfirmado("ag-remarcar", 2027, 1, 2, 10, 0)

        val principal = enviar("oi")
        val lista = enviar(numeroDaOpcao(principal.reply, "Consultar ou alterar agendamento"))
        val acoes = enviar(numeroDaOpcao(lista.reply, "02/01/2027"))
        val menuDias = enviar(numeroDaOpcao(acoes.reply, "Reagendar"))
        assertEquals(Step.DATE, menuDias.session.step)
        assertEquals(ConversationMode.RESCHEDULE, menuDias.session.mode)

        val menuHorarios = enviar(numeroDaOpcao(menuDias.reply, "03/01"))
        assertEquals(Step.TIME, menuHorarios.session.step)
        assertEquals("2027-01-03", menuHorarios.session.date)

        val revisao = enviar(numeroDaOpcao(menuHorarios.reply, "10:00"))
        assertEquals(Step.REVIEW, revisao.session.step)

        val confirmacao = enviar(numeroDaOpcao(revisao.reply, "Confirmar"))
        assertEquals(Step.COMPLETE, confirmacao.session.step)
        assertTrue(
            "Resposta de remarcação deve trazer 03/01/2027:\n${confirmacao.reply}",
            requireNotNull(confirmacao.reply).contains("03/01/2027"),
        )

        val todos = db.dao().appointments().first()
        val confirmados = todos.filter { it.status == "CONFIRMED" }
        assertEquals(1, todos.size)
        assertEquals(1, confirmados.size)
        val remarcado = confirmados.single()
        assertEquals("ag-remarcar", remarcado.id)
        assertEquals(instante(2027, 1, 3, 10, 0), remarcado.startsAtEpochMs)
        assertEquals(instante(2027, 1, 3, 10, 30), remarcado.endsAtEpochMs)
        assertEquals(
            LocalDate.of(2027, 1, 3),
            Instant.ofEpochMilli(remarcado.startsAtEpochMs).atZone(zona).toLocalDate(),
        )
    }

    @Test
    fun `cancela em 31 de dezembro de 2026 agendamento de 2 de janeiro de 2027`(): Unit = runBlocking {
        relogioMs = instante(2026, 12, 31, 10, 0)
        reservarConfirmado("ag-cancelar", 2027, 1, 2, 10, 0)

        val principal = enviar("oi")
        val lista = enviar(numeroDaOpcao(principal.reply, "Consultar ou alterar agendamento"))
        val acoes = enviar(numeroDaOpcao(lista.reply, "02/01/2027"))
        val revisao = enviar(numeroDaOpcao(acoes.reply, "Cancelar"))
        assertEquals(Step.REVIEW, revisao.session.step)
        assertEquals(ConversationMode.CANCEL, revisao.session.mode)
        assertEquals("CONFIRMED", db.dao().appointment("ag-cancelar")?.status)

        val confirmacao = enviar(numeroDaOpcao(revisao.reply, "Confirmar cancelamento"))
        assertEquals(Step.COMPLETE, confirmacao.session.step)
        assertEquals("ag-cancelar", confirmacao.bookingId)
        assertEquals("CANCELLED", db.dao().appointment("ag-cancelar")?.status)
        assertTrue(db.dao().upcoming(CLIENTE_ID, relogioMs).isEmpty())
    }

    @Test
    fun `parseDate em 26 e 31 de dezembro de 2026 avanca janeiro curto para 2027`() {
        val dec26 = LocalDate.of(2026, 12, 26)
        assertEquals(LocalDate.of(2027, 1, 1), parseDate("01/01", dec26))
        assertEquals(LocalDate.of(2027, 1, 2), parseDate("02/01", dec26))
        assertEquals(LocalDate.of(2026, 12, 26), parseDate("26/12", dec26))
        assertEquals(LocalDate.of(2026, 12, 31), parseDate("31/12", dec26))

        val dec31 = LocalDate.of(2026, 12, 31)
        assertEquals(LocalDate.of(2027, 1, 5), parseDate("05/01", dec31))
        assertEquals(LocalDate.of(2027, 1, 2), parseDate("02/01/2027", dec26))
    }

    @Test
    fun `parseDate em 26 de dezembro de 2027 avanca 29 de fevereiro para 2028`() {
        val dec26Of2027 = LocalDate.of(2027, 12, 26)
        assertEquals(LocalDate.of(2028, 2, 29), parseDate("29/02", dec26Of2027))
        // Limite exato do horizonte de 90 dias (01/12/2027 -> 29/02/2028 = 90 dias).
        assertEquals(LocalDate.of(2028, 2, 29), parseDate("29/02", LocalDate.of(2027, 12, 1)))
        assertEquals(LocalDate.of(2028, 2, 29), parseDate("29/02", LocalDate.of(2028, 2, 29)))
        assertEquals(LocalDate.of(2028, 2, 29), parseDate("29/02/2028", LocalDate.of(2026, 12, 26)))
    }

    @Test
    fun `parseDate mantem ontem e datas invalidas rejeitados na virada e fora do horizonte`() {
        val dec26 = LocalDate.of(2026, 12, 26)
        // Ontem (25/12) não pode virar 25/12/2027: continua < today para Step.DATE rejeitar.
        val yesterdayShort = parseDate("25/12", dec26)
        assertEquals(LocalDate.of(2026, 12, 25), yesterdayShort)
        assertTrue(yesterdayShort == null || yesterdayShort < dec26)

        val yesterdayFull = parseDate("25/12/2026", dec26)
        assertEquals(LocalDate.of(2026, 12, 25), yesterdayFull)
        assertTrue(yesterdayFull == null || yesterdayFull < dec26)

        // 2027 não é bissexto; 31/02 nunca existe.
        assertNull(parseDate("29/02", dec26))
        assertNull(parseDate("29/02/2027", dec26))
        assertNull(parseDate("31/02", dec26))

        // Fora do horizonte de 90 dias ou antes de passar de 28/02 não avança para o ano seguinte.
        assertNull(parseDate("29/02", LocalDate.of(2027, 2, 28)))
        assertNull(parseDate("29/02", LocalDate.of(2027, 3, 1)))
        assertNull(parseDate("29/02", LocalDate.of(2027, 11, 30)))

        val jan02 = LocalDate.of(2027, 1, 2)
        val jan01 = parseDate("01/01", jan02)
        assertEquals(LocalDate.of(2027, 1, 1), jan01)
        assertTrue(jan01 == null || jan01 < jan02)

        val mar01Leap = LocalDate.of(2028, 3, 1)
        val pastLeapDay = parseDate("29/02", mar01Leap)
        assertEquals(LocalDate.of(2028, 2, 29), pastLeapDay)
        assertTrue(pastLeapDay == null || pastLeapDay < mar01Leap)
    }

    companion object {
        private const val CHAT_ID = "chat-virada"
        private const val CLIENTE_ID = "cli-lucas"
        private const val SERVICO_ID = "svc-corte"
        private const val PROFISSIONAL_ID = "prof-rafael"
        private const val DURACAO_MS = 30 * 60_000L
    }
}
