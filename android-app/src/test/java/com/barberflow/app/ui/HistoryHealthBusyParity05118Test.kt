package com.barberflow.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HEALTH_FEEDBACK_ERROR_TAG
import com.barberflow.app.HealthPanel
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.diagnostics.DiagnosticReport
import com.barberflow.app.historyNowEpochMs
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.ui.shell.ScreenColumn
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

private const val HEALTH_ACK_LABEL_05118 = "Já conferi"
private const val HEALTH_REFRESH_LABEL_05118 = "Atualizar diagnóstico"
private const val HEALTH_BATTERY_LABEL_05118 = "Conferir configurações de bateria"
private const val HEALTH_SAVE_LABEL_05118 = "Salvar diagnóstico sem dados pessoais"
private const val HEALTH_UPDATED_05118 = "Estado atualizado localmente."
private const val HEALTH_BUSY_EXPORT_05118 =
    "Aguarde a ação atual terminar e salve o diagnóstico novamente."

/**
 * Regressões do lote `05118o-history-health-busy`:
 * - `OperationsHistoryPanel`: diálogo `"Cancelar este lembrete?"`, `BookingPickerDialog` e
 *   ações do painel respeitam `executionState.inFlight` nos callbacks vivos e
 *   `executionState.busy` em `enabled`/progresso (incluindo `"Manter"` e `"Fechar"`).
 * - `HealthPanel`: `export`, `"Já conferi"`, `"Atualizar diagnóstico"`,
 *   `"Conferir configurações de bateria"` e `"Salvar diagnóstico sem dados pessoais"`
 *   respeitam `executionState.inFlight` e `executionState.busy`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class HistoryHealthBusyParity05118Test : ClientesHarness() {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val fixedNowMs: Long =
        LocalDateTime.of(2031, 2, 10, 9, 0).atZone(zone).toInstant().toEpochMilli()
    private val originalSettingsActivityLauncher = settingsActivityLauncher
    private var db: AppDatabase? = null

    @Before
    fun preparaAmbiente() {
        historyNowEpochMs = { fixedNowMs }
        DiagnosticReport.beforeSnapshotQueryForTest = null
        settingsActivityLauncher = originalSettingsActivityLauncher
    }

    @After
    fun limpaAmbiente() {
        DiagnosticReport.beforeSnapshotQueryForTest = null
        settingsActivityLauncher = originalSettingsActivityLauncher
        historyNowEpochMs = System::currentTimeMillis
        fechaHarness()
        db?.let { runCatching { it.close() } }
        db = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun seedReminderAndBooking(database: AppDatabase, reminderId: String) {
        val futureStart = fixedNowMs + 2L * 86_400_000L
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            database.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            database.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            database.dao().saveClient(ClientEntity("c1", "Carla Dias", "34994445566"))
            database.dao().insertAppointment(
                AppointmentEntity(
                    id = "a1",
                    clientId = "c1",
                    professionalId = "p1",
                    serviceId = "s1",
                    startsAtEpochMs = futureStart,
                    endsAtEpochMs = futureStart + 1_800_000L,
                    status = "CONFIRMED",
                ),
            )
            database.dao().insertReminder(
                ReminderEntity(
                    id = reminderId,
                    appointmentId = "a1",
                    dueAtEpochMs = futureStart - 30 * 60_000L,
                    status = "PENDING",
                    requestKey = "req-$reminderId",
                ),
            )
        }
    }

    private fun seedUncertainOutbox(database: AppDatabase, id: String) {
        runBlocking {
            database.dao().enqueue(
                OutboxEntity(
                    id = id,
                    conversationId = "conv-$id",
                    body = "Horário confirmado.",
                    deduplicationKey = "dedup-$id",
                    state = "UNCERTAIN",
                ),
            )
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

    private fun awaitHealthLoaded() {
        awaitCondition("esperava diagnóstico carregado; textos: ${texts()}") {
            texts().any { it.contains("Banco v") } &&
                allNodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
        }
        settle()
    }

    private fun dialogRoot(): SemanticsNode {
        val current = roots()
        check(current.size >= 2) { "esperava diálogo aberto; janelas=${current.size}; textos=${texts()}" }
        return current.last()
    }

    private fun textsIn(root: SemanticsNode): List<String> =
        root.walk().toList().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun findButtonIn(root: SemanticsNode, label: String): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label'; textos=${textsIn(root)}")

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun pressTopDialogBack() {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava diálogo aberto para acionar onDismissRequest", dialog)
        dialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    private fun hasAnyHealthErrorTag(): Boolean =
        allNodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel cancel dialog blocks inFlight and disables Cancelar lembrete and Manter during executionState busy`() {
        val database = openInMemoryDb()
        seedReminderAndBooking(database, "r-cancel-05118")
        val exec = OperationalExecutionState()
        val hostExecuteCalls = AtomicInteger(0)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    OperationsHistoryPanel(
                        db = database,
                        hostBusy = false,
                        hostExecute = { hostExecuteCalls.incrementAndGet() },
                    )
                }
            }
        }
        awaitCondition("lembrete carregou com botões prontos") {
            texts().contains("Carla Dias") && clickableWithText("Cancelar").isEnabled()
        }

        // Janela de 1 quadro no painel: inFlight bloqueia execute(), onRequestCancel e Escolher horário.
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        invokeOnClickDirectly(clickableWithText("Feito"))
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        invokeOnClickDirectly(clickableWithText("Escolher horário"))
        assertEquals(0, hostExecuteCalls.get())
        assertEquals(1, roots().size)

        exec.inFlight.set(false)
        clicar("Cancelar")
        awaitCondition("diálogo de cancelar lembrete abriu") {
            roots().size == 2 && textsIn(dialogRoot()).contains("Cancelar este lembrete?")
        }
        assertTrue(findButtonIn(dialogRoot(), "Cancelar lembrete").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Manter").isEnabled())

        exec.inFlight.set(true)
        assertFalse(exec.busy)
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Cancelar lembrete"))
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Manter"))
        pressTopDialogBack()
        assertEquals(2, roots().size)
        assertTrue(textsIn(dialogRoot()).contains("Cancelar este lembrete?"))
        assertEquals(0, hostExecuteCalls.get())
        assertEquals("PENDING", runBlocking { database.dao().reminder("r-cancel-05118")?.status })

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val confirmBusy = findButtonIn(dialogRoot(), "Cancelar lembrete")
        val dismissBusy = findButtonIn(dialogRoot(), "Manter")
        assertFalse("Cancelar lembrete deve desabilitar com exec.busy=true", confirmBusy.isEnabled())
        assertFalse("Manter deve desabilitar com exec.busy=true", dismissBusy.isEnabled())
        assertTrue(
            "indicador de progresso deve aparecer com exec.busy=true",
            descriptions().contains("Em andamento…"),
        )
        invokeOnClickDirectly(confirmBusy)
        invokeOnClickDirectly(dismissBusy)
        pressTopDialogBack()
        assertEquals(2, roots().size)
        assertEquals(0, hostExecuteCalls.get())
        assertEquals("PENDING", runBlocking { database.dao().reminder("r-cancel-05118")?.status })

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        val confirmIdle = findButtonIn(dialogRoot(), "Cancelar lembrete")
        val dismissIdle = findButtonIn(dialogRoot(), "Manter")
        assertTrue(confirmIdle.isEnabled())
        assertTrue(dismissIdle.isEnabled())
        tocar(dismissIdle, "Manter")
        awaitCondition("diálogo deve fechar ao clicar em Manter após liberar busy") { roots().size == 1 }
        assertEquals(0, hostExecuteCalls.get())
        assertEquals("PENDING", runBlocking { database.dao().reminder("r-cancel-05118")?.status })
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel BookingPickerDialog blocks inFlight and disables choices and Fechar during executionState busy`() {
        val database = openInMemoryDb()
        seedReminderAndBooking(database, "r-picker-05118")
        val exec = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    OperationsHistoryPanel(db = database, hostBusy = false)
                }
            }
        }
        awaitCondition("botão Escolher horário pronto") {
            texts().contains("Escolher horário") && clickableWithText("Escolher horário").isEnabled()
        }

        clicar("Escolher horário")
        awaitCondition("BookingPickerDialog aberto") {
            roots().size == 2 && textsIn(dialogRoot()).contains("Carla Dias")
        }
        assertTrue(findButtonIn(dialogRoot(), "Carla Dias").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Fechar").isEnabled())

        exec.inFlight.set(true)
        assertFalse(exec.busy)
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Carla Dias"))
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Fechar"))
        pressTopDialogBack()
        assertEquals(2, roots().size)
        assertFalse(textsIn(roots().first()).contains("Horário escolhido"))

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val choiceBusy = findButtonIn(dialogRoot(), "Carla Dias")
        val closeBusy = findButtonIn(dialogRoot(), "Fechar")
        assertFalse("opção de horário deve desabilitar com exec.busy=true", choiceBusy.isEnabled())
        assertFalse("Fechar deve desabilitar com exec.busy=true", closeBusy.isEnabled())
        invokeOnClickDirectly(choiceBusy)
        invokeOnClickDirectly(closeBusy)
        pressTopDialogBack()
        assertEquals(2, roots().size)
        assertFalse(textsIn(roots().first()).contains("Horário escolhido"))

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        val choiceIdle = findButtonIn(dialogRoot(), "Carla Dias")
        val closeIdle = findButtonIn(dialogRoot(), "Fechar")
        assertTrue(choiceIdle.isEnabled())
        assertTrue(closeIdle.isEnabled())
        tocar(choiceIdle, "Carla Dias")
        awaitCondition("BookingPickerDialog fecha e seleciona horário ao liberar busy") {
            roots().size == 1 && textsIn(roots().first()).contains("Horário escolhido")
        }
    }

    @Test(timeout = 30_000)
    fun `HealthPanel buttons block inFlight and disable during executionState busy`() {
        val database = openInMemoryDb()
        seedUncertainOutbox(database, "out-05118")
        val exec = OperationalExecutionState()
        val hostExecuteCalls = AtomicInteger(0)
        val captureCalls = AtomicInteger(0)
        val launcherCalls = AtomicInteger(0)
        DiagnosticReport.beforeSnapshotQueryForTest = { captureCalls.incrementAndGet() }
        settingsActivityLauncher = { _, _ -> launcherCalls.incrementAndGet() }

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    HealthPanel(
                        db = database,
                        hostBusy = false,
                        hostExecute = { hostExecuteCalls.incrementAndGet() },
                    )
                }
            }
        }
        awaitHealthLoaded()
        mostra(HEALTH_UPDATED_05118)
        assertTrue(texts().any { it.contains("1 incerta") })
        val initialCaptures = captureCalls.get()

        exec.inFlight.set(true)
        assertFalse(exec.busy)
        invokeOnClickDirectly(clickableWithText(HEALTH_ACK_LABEL_05118))
        invokeOnClickDirectly(clickableWithText(HEALTH_REFRESH_LABEL_05118))
        invokeOnClickDirectly(clickableWithText(HEALTH_BATTERY_LABEL_05118))
        invokeOnClickDirectly(clickableWithText(HEALTH_SAVE_LABEL_05118))
        assertEquals(0, hostExecuteCalls.get())
        assertEquals(initialCaptures, captureCalls.get())
        assertEquals(0, launcherCalls.get())
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        mostra(HEALTH_UPDATED_05118)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val ackBusy = clickableWithText(HEALTH_ACK_LABEL_05118)
        val refreshBusy = clickableWithText(HEALTH_REFRESH_LABEL_05118)
        val batteryBusy = clickableWithText(HEALTH_BATTERY_LABEL_05118)
        val saveBusy = clickableWithText(HEALTH_SAVE_LABEL_05118)
        assertFalse(ackBusy.isEnabled())
        assertFalse(refreshBusy.isEnabled())
        assertFalse(batteryBusy.isEnabled())
        assertFalse(saveBusy.isEnabled())
        invokeOnClickDirectly(ackBusy)
        invokeOnClickDirectly(refreshBusy)
        invokeOnClickDirectly(batteryBusy)
        invokeOnClickDirectly(saveBusy)
        assertEquals(0, hostExecuteCalls.get())
        assertEquals(initialCaptures, captureCalls.get())
        assertEquals(0, launcherCalls.get())
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        mostra(HEALTH_UPDATED_05118)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(clickableWithText(HEALTH_ACK_LABEL_05118).isEnabled())
        assertTrue(clickableWithText(HEALTH_REFRESH_LABEL_05118).isEnabled())
        assertTrue(clickableWithText(HEALTH_BATTERY_LABEL_05118).isEnabled())
        assertTrue(clickableWithText(HEALTH_SAVE_LABEL_05118).isEnabled())

        clicar(HEALTH_REFRESH_LABEL_05118)
        awaitCondition("Atualizar diagnóstico deve recarregar após liberar busy") {
            captureCalls.get() > initialCaptures
        }
        awaitHealthLoaded()

        clicar(HEALTH_BATTERY_LABEL_05118)
        assertEquals(1, launcherCalls.get())
        naoMostra(HEALTH_UPDATED_05118)
    }

    @Test(timeout = 30_000)
    fun `HealthPanel export callback rejects result during executionState inFlight and busy`() {
        val database = openInMemoryDb()
        val exec = OperationalExecutionState()
        val hostExecuteCalls = AtomicInteger(0)
        val uri = Uri.parse("content://teste/diagnostico-05118.json")
        val capturedOutput = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            uri,
            Supplier<OutputStream> { capturedOutput },
        )

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    HealthPanel(
                        db = database,
                        hostBusy = false,
                        hostExecute = { hostExecuteCalls.incrementAndGet() },
                    )
                }
            }
        }
        awaitHealthLoaded()
        mostra(HEALTH_UPDATED_05118)

        clicar(HEALTH_SAVE_LABEL_05118)
        val firstRequest = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("esperava abertura do seletor de destino", firstRequest)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, firstRequest.intent.action)

        exec.inFlight.set(true)
        assertFalse(exec.busy)
        shadowOf(activity).receiveResult(firstRequest.intent, Activity.RESULT_OK, Intent().setData(uri))
        settle()
        assertEquals(0, hostExecuteCalls.get())
        assertEquals(0, capturedOutput.size())
        mostra(HEALTH_BUSY_EXPORT_05118)
        assertTrue(hasAnyHealthErrorTag())

        exec.inFlight.set(false)
        clicar(HEALTH_REFRESH_LABEL_05118)
        awaitCondition("Atualizar diagnóstico limpa aviso de busy antes da segunda tentativa") {
            texts().contains(HEALTH_UPDATED_05118) && !hasAnyHealthErrorTag()
        }

        clicar(HEALTH_SAVE_LABEL_05118)
        val secondRequest = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("esperava segunda abertura do seletor de destino", secondRequest)

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        shadowOf(activity).receiveResult(secondRequest.intent, Activity.RESULT_OK, Intent().setData(uri))
        settle()
        assertEquals(0, hostExecuteCalls.get())
        assertEquals(0, capturedOutput.size())
        mostra(HEALTH_BUSY_EXPORT_05118)
        assertTrue(hasAnyHealthErrorTag())

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText(HEALTH_SAVE_LABEL_05118).isEnabled())
    }
}
