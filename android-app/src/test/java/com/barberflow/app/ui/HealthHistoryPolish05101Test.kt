package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HEALTH_FEEDBACK_ERROR_TAG
import com.barberflow.app.HealthPanel
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

private const val UNCERTAIN_OUTBOX_NOTICE =
    "Confira as conversas com resultado incerto. Elas não serão repetidas automaticamente."
private const val BATTERY_SETTINGS_ERROR =
    "Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia."
private const val UNAVAILABLE_BOOKING_ERROR =
    "Esse horário não está mais disponível. Escolha outro horário."
private const val FUTURE_ONLY_REMINDER_ERROR =
    "Não deu para criar o lembrete. O horário do lembrete precisa estar no futuro."
private const val MOVED_BOOKING_ERROR =
    "O horário desse agendamento mudou agora há pouco. Confira o horário novo e crie o lembrete de novo."

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class HealthHistoryPolish05101Test : ClientesHarness() {
    private var db: AppDatabase? = null

    @After
    fun limparEstado() {
        ShadowChoreographer.setPaused(false)
        fechaHarness()
        db?.close()
        db = null
        ActivationRuntime.resetForTest()
    }

    private fun openInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }
    }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(description, condition())
    }

    private fun isHealthPanelLoaded(): Boolean =
        texts().any { it.contains("Banco v") } &&
            allNodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }

    private fun awaitHealthLoaded() {
        awaitCondition("esperava diagnóstico carregado; textos: ${texts()}") {
            isHealthPanelLoaded()
        }
        settle()
    }

    private fun hasAnyHealthErrorTag(): Boolean =
        allNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
        }

    private fun dialogTexts(): List<String> =
        roots().last().walk().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }.toList()

    private fun botoes(texto: String): List<SemanticsNode> =
        roots().asReversed().flatMap { it.walk().toList() }.filter { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
                }
        }.sortedBy { it.boundsInRoot.top }

    private fun tocarSemAvancar(node: SemanticsNode, nome: String) {
        val acao = node.config.getOrNull(SemanticsActions.OnClick)?.action ?: error("'$nome' não é tocável")
        check(acao.invoke()) { "o botão '$nome' recusou o toque" }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun avancarUmQuadro(ms: Long = 20L) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        val janelas = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        janelas.filter { it.isAttachedToWindow }.mapNotNull { findRootForTest(it) }.forEach {
            it.measureAndLayoutForTest()
        }
    }

    private fun umQuadroPorVez() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    private fun confereToqueImediato(primeiroToqueMs: Long) {
        val passou = SystemClock.uptimeMillis() - primeiroToqueMs
        assertTrue(
            "o relógio do teste correu $passou ms; o segundo toque não seria imediato",
            passou < ESPERA_MUDANCA_LUGAR_MS,
        )
    }

    private fun esperarQuadro(mensagem: String, condicao: () -> Boolean) {
        var tentativas = 0L
        while (!condicao() && tentativas++ < ESPERA_MUDANCA_LUGAR_MS - 100L) {
            Thread.sleep(20)
            avancarUmQuadro(ms = 1L)
        }
        assertTrue(mensagem, condicao())
    }

    private fun seedTwoReminders(database: AppDatabase) {
        val futureStart1 = System.currentTimeMillis() + 2L * 86_400_000L
        val futureStart2 = futureStart1 + 3_600_000L
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            database.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            database.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            database.dao().saveClient(ClientEntity("c1", "Carla Dias", "34992220001"))
            database.dao().saveClient(ClientEntity("c2", "Diego Neves", "34992220002"))
            database.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", futureStart1, futureStart1 + 1_800_000L, "CONFIRMED"),
            )
            database.dao().insertAppointment(
                AppointmentEntity("a2", "c2", "p1", "s1", futureStart2, futureStart2 + 1_800_000L, "CONFIRMED"),
            )
            database.dao().insertReminder(
                ReminderEntity("r1", "a1", futureStart1 - 1_800_000L, "PENDING", "req-05101-1"),
            )
            database.dao().insertReminder(
                ReminderEntity("r2", "a2", futureStart2 - 1_800_000L, "PENDING", "req-05101-2"),
            )
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `HealthPanel keeps uncertain outbox notice without word split at w320dp 2x`() {
        val database = openInMemoryDb()
        runBlocking {
            database.dao().enqueue(
                OutboxEntity(
                    id = "out-05101-uncertain",
                    conversationId = "chat-05101-uncertain",
                    body = "Horário confirmado para sexta.",
                    deduplicationKey = "dedup-05101-uncertain",
                    state = "UNCERTAIN",
                ),
            )
        }

        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    HealthPanel(db = database)
                }
            }
        }
        awaitHealthLoaded()

        val noticeNode = textoSolto(UNCERTAIN_OUTBOX_NOTICE)
        confereInteiro(noticeNode, "HealthPanel aviso resposta incerta w320dp 2x")
    }

    @Test(timeout = 30_000)
    fun `HealthPanel clears previous battery error when opening battery settings succeeds`() {
        val database = openInMemoryDb()
        val previousLauncher = settingsActivityLauncher
        settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
        try {
            mostrar {
                ScreenColumn {
                    HealthPanel(db = database)
                }
            }
            awaitHealthLoaded()

            clicar("Conferir configurações de bateria")
            mostra(BATTERY_SETTINGS_ERROR)
            assertTrue("erro de bateria deve aparecer no banner de erro", hasAnyHealthErrorTag())

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            settingsActivityLauncher = { _, _ -> }

            clicar("Conferir configurações de bateria")
            naoMostra(BATTERY_SETTINGS_ERROR)
            assertFalse("erro anterior deve ser limpo quando abrir bateria funciona", hasAnyHealthErrorTag())

            recriar()
            awaitHealthLoaded()
            naoMostra(BATTERY_SETTINGS_ERROR)
            assertFalse("erro limpo não pode reaparecer após rotação", hasAnyHealthErrorTag())
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel ignores immediate Cancel tap after row moves up and after dialog closes`() {
        val database = openInMemoryDb()
        seedTwoReminders(database)

        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = database)
            }
        }
        awaitCondition("painel carregou os 2 lembretes pendentes") {
            texts().containsAll(listOf("Carla Dias", "Diego Neves")) &&
                botoes("Feito").size == 2 &&
                botoes("Cancelar").size == 2
        }

        try {
            umQuadroPorVez()
            val primeiroToqueMs = SystemClock.uptimeMillis()
            tocarSemAvancar(botoes("Feito").first(), "Feito 1º lembrete")
            esperarQuadro("o 1º lembrete foi concluído e o 2º subiu com Cancelar livre") {
                runBlocking { database.dao().reminder("r1")?.status } == "DONE" &&
                    botoes("Cancelar").singleOrNull()?.isEnabled() == true
            }

            // Toque imediato (< 500 ms) em Cancelar da linha que subiu: ignorado.
            confereToqueImediato(primeiroToqueMs)
            tocarSemAvancar(botoes("Cancelar").single(), "Cancelar 2º lembrete imediato")
            repeat(3) { avancarUmQuadro(20L) }
            assertEquals("diálogo de cancelar não deve abrir no toque imediato após a linha subir", 1, roots().size)
            naoMostra("Cancelar este lembrete?")

            // Depois de 500 ms, Cancelar abre o diálogo normalmente.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ESPERA_MUDANCA_LUGAR_MS))
            avancarUmQuadro(20L)
            tocarSemAvancar(botoes("Cancelar").single(), "Cancelar 2º lembrete após 500 ms")
            repeat(3) { avancarUmQuadro(20L) }
            assertEquals("diálogo de cancelar deve abrir após a espera", 2, roots().size)
            mostra("Cancelar este lembrete?")

            // Ao fechar o diálogo, um toque imediato (< 500 ms) em Cancelar atrás da janela também é ignorado.
            val fechouJanelaMs = SystemClock.uptimeMillis()
            tocarSemAvancar(botoes("Manter").single(), "Manter")
            esperarQuadro("diálogo de cancelar fechou") {
                roots().size == 1 && texts().none { it == "Cancelar este lembrete?" }
            }
            confereToqueImediato(fechouJanelaMs)
            tocarSemAvancar(botoes("Cancelar").single(), "Cancelar imediato após fechar diálogo")
            repeat(3) { avancarUmQuadro(20L) }
            assertEquals("diálogo de cancelar não deve reabrir no toque imediato após fechar janela", 1, roots().size)
            naoMostra("Cancelar este lembrete?")

            // Depois de 500 ms, Cancelar volta a abrir o diálogo.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ESPERA_MUDANCA_LUGAR_MS))
            avancarUmQuadro(20L)
            tocarSemAvancar(botoes("Cancelar").single(), "Cancelar após 500 ms do fechamento")
            repeat(3) { avancarUmQuadro(20L) }
            assertEquals("diálogo de cancelar deve reabrir após a espera", 2, roots().size)
            mostra("Cancelar este lembrete?")
        } finally {
            ShadowChoreographer.setPaused(false)
        }
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel shows unavailable error when appointment is cancelled or deleted before create`() {
        val database = openInMemoryDb()
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        val cancelledBooking = AppointmentEntity(
            id = "a-cancel-05101",
            clientId = "c1",
            professionalId = "p1",
            serviceId = "s1",
            startsAtEpochMs = futureStart,
            endsAtEpochMs = futureStart + 1_800_000L,
            status = "CONFIRMED",
        )
        val deletedBooking = AppointmentEntity(
            id = "a-deleted-05101",
            clientId = "c2",
            professionalId = "p1",
            serviceId = "s1",
            startsAtEpochMs = futureStart + 3_600_000L,
            endsAtEpochMs = futureStart + 5_400_000L,
            status = "CONFIRMED",
        )
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            database.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            database.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            database.dao().saveClient(ClientEntity("c1", "Marina Costa", "34991112233"))
            database.dao().saveClient(ClientEntity("c2", "Pedro Alves", "34992223344"))
            database.dao().insertAppointment(cancelledBooking)
        }

        val appointmentsFlow = MutableStateFlow(listOf(cancelledBooking, deletedBooking))
        val remindersFlow = MutableStateFlow(emptyList<ReminderEntity>())
        val auditFlow = MutableStateFlow(emptyList<AuditEventEntity>())
        val clientsFlow = MutableStateFlow(
            listOf(
                ClientEntity("c1", "Marina Costa", "34991112233"),
                ClientEntity("c2", "Pedro Alves", "34992223344"),
            ),
        )
        val settingsFlow = MutableStateFlow<BotSettingsEntity?>(null)
        val flows = HistoryDataFlows(
            appointments = { appointmentsFlow },
            displayReminders = { remindersFlow },
            auditEvents = { auditFlow },
            clients = { clientsFlow },
            settings = { settingsFlow },
        )

        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = database, dataFlows = flows)
            }
        }
        awaitCondition("botão Escolher horário pronto") {
            texts().contains("Escolher horário") && clickableWithText("Escolher horário").isEnabled()
        }

        // Caso 1: agendamento cancelado no banco antes de tocar em Criar lembrete.
        clicar("Escolher horário")
        awaitCondition("diálogo de horário abriu") {
            roots().size == 2 && dialogTexts().contains("Marina Costa")
        }
        clicar("Marina Costa")
        awaitCondition("horário escolhido exibido") {
            roots().size == 1 && texts().contains("Horário escolhido")
        }
        runBlocking {
            database.dao().updateAppointment(cancelledBooking.copy(status = "CANCELLED"))
        }
        clicar("Criar lembrete")
        awaitCondition("aviso de horário indisponível aparece para agendamento cancelado") {
            texts().contains(UNAVAILABLE_BOOKING_ERROR)
        }
        naoMostra(FUTURE_ONLY_REMINDER_ERROR, MOVED_BOOKING_ERROR)

        // Caso 2: agendamento removido do banco (latest == null) antes de tocar em Criar lembrete.
        clicar("Horário escolhido")
        awaitCondition("diálogo reabriu com segundo horário") {
            roots().size == 2 && dialogTexts().contains("Pedro Alves")
        }
        clicar("Pedro Alves")
        awaitCondition("segundo horário selecionado e erro anterior limpo") {
            roots().size == 1 && texts().none { it == UNAVAILABLE_BOOKING_ERROR }
        }
        clicar("Criar lembrete")
        awaitCondition("aviso de horário indisponível aparece para agendamento ausente no banco") {
            texts().contains(UNAVAILABLE_BOOKING_ERROR)
        }
        naoMostra(FUTURE_ONLY_REMINDER_ERROR, MOVED_BOOKING_ERROR)
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel does not flash empty BookingPickerDialog while reloading after rotation`() {
        val database = openInMemoryDb()
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        val client = ClientEntity("c-rot", "Marina Costa", "34991112233")
        val booking = AppointmentEntity(
            id = "a-rot",
            clientId = "c-rot",
            professionalId = "p1",
            serviceId = "s1",
            startsAtEpochMs = futureStart,
            endsAtEpochMs = futureStart + 1_800_000L,
            status = "CONFIRMED",
        )
        val collectCount = AtomicInteger(0)
        val releaseReload = CompletableDeferred<Unit>()
        val flows = HistoryDataFlows(
            appointments = {
                flow {
                    if (collectCount.incrementAndGet() >= 2) {
                        releaseReload.await()
                    }
                    emit(listOf(booking))
                }
            },
            displayReminders = { flowOf(emptyList()) },
            auditEvents = { flowOf(emptyList()) },
            clients = { flowOf(listOf(client)) },
            settings = { flowOf(null) },
        )

        try {
            mostrar {
                ScreenColumn {
                    OperationsHistoryPanel(db = database, dataFlows = flows)
                }
            }
            awaitCondition("botão Escolher horário pronto antes da rotação") {
                texts().contains("Escolher horário") && clickableWithText("Escolher horário").isEnabled()
            }

            clicar("Escolher horário")
            awaitCondition("diálogo abriu com o horário antes da rotação") {
                roots().size == 2 && dialogTexts().contains("Marina Costa")
            }

            recriar()

            assertTrue("painel precisa estar carregando logo após a rotação", texts().contains("Carregando…"))
            assertEquals("BookingPickerDialog não deve abrir enquanto loading=true após rotação", 1, roots().size)
            naoMostra("Nenhum horário futuro disponível agora.")

            releaseReload.complete(Unit)
            settle()

            awaitCondition("BookingPickerDialog reabre com os horários reais após recarga") {
                roots().size == 2 &&
                    dialogTexts().contains("Marina Costa") &&
                    dialogTexts().none { it == "Nenhum horário futuro disponível agora." }
            }
        } finally {
            releaseReload.complete(Unit)
        }
    }
}
