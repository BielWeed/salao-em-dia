package com.barberflow.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HealthPanel
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.FuncionamentoPanel
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.rememberRobotStatus
import com.barberflow.app.messaging.rememberRobotStatusSamples
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Duration
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

private const val ACK_SUCCESS_05105 =
    "Respostas incertas marcadas como conferidas. Nada foi reenviado."
private const val ACK_LOCK_ERROR_05105 =
    "Não foi possível marcar como conferido agora. Tente novamente."
private const val EXPORT_SUCCESS_05105 =
    "Diagnóstico salvo no destino escolhido. Nenhum arquivo foi enviado ao suporte."
private const val EXPORT_ERROR_05105 =
    "Arquivo não concluído. Escolha outro destino e tente novamente."
private const val SAVE_DIAGNOSTIC_BUTTON_05105 =
    "Salvar diagnóstico sem dados pessoais"

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class PanelToggledRobotHealthCancelGuards05105Test : ClientesHarness() {
    private var db: AppDatabase? = null
    private var robotKeysDir: File? = null

    @After
    fun limparRecursos() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fechaHarness()
        db?.close()
        db = null
        ActivationRuntime.resetForTest()
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        val settings = MessagingSettings(context)
        settings.clearLocalData()
        settings.setListenerConnected(false)
        robotKeysDir?.deleteRecursively()
        robotKeysDir = null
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

    private fun prepareHealthyRobot(context: Context): MessagingSettings {
        val settings = MessagingSettings(context)
        settings.clearLocalData()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "guards-05105-keys-${System.nanoTime()}").apply { mkdirs() }
        robotKeysDir = keysDir
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(
                store = object : ActivationStore {
                    override fun read(): String? = token
                    override fun write(value: String) = Unit
                    override fun clear() = Unit
                },
                verifier = keys.verifier,
                deviceId = { deviceId },
            ),
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = true
            }
        }
        shadowOf(context.packageManager).installPackage(info)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        return settings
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
    private fun settleShort(stepMs: Long = 20L) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRootForTest(it) }.forEach {
            it.measureAndLayoutForTest()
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

    private fun awaitConditionShort(description: String, stepMs: Long = 10L, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(15)
            settleShort(stepMs)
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

    private fun dialogTexts(): List<String> =
        roots().last().walk().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }.toList()

    private fun robotSwitchNode(): SemanticsNode =
        allNodes().first { node ->
            node.config.contains(SemanticsProperties.ToggleableState) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Robô ligado" }
                }
        }

    private fun seedUncertainOutbox(database: AppDatabase, id: String) {
        runBlocking {
            database.dao().enqueue(
                OutboxEntity(
                    id = id,
                    conversationId = "chat-$id",
                    body = "Horário confirmado.",
                    deduplicationKey = "dedup-$id",
                    state = "UNCERTAIN",
                ),
            )
        }
    }

    private fun seedSingleReminder(database: AppDatabase, reminderId: String): Pair<ClientEntity, AppointmentEntity> {
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        val client = ClientEntity("c-$reminderId", "Carla Dias", "34992220001")
        val booking = AppointmentEntity(
            id = "a-$reminderId",
            clientId = client.id,
            professionalId = "p1",
            serviceId = "s1",
            startsAtEpochMs = futureStart,
            endsAtEpochMs = futureStart + 1_800_000L,
            status = "CONFIRMED",
        )
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            database.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            database.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            database.dao().saveClient(client)
            database.dao().insertAppointment(booking)
            database.dao().insertReminder(
                ReminderEntity(reminderId, booking.id, futureStart - 1_800_000L, "PENDING", "req-$reminderId"),
            )
        }
        return client to booking
    }

    @Composable
    private fun RobotStatusReader(
        database: AppDatabase,
        recompositionCounter: AtomicInteger,
        latestStatus: AtomicReference<RobotStatus?>,
    ) {
        val status = rememberRobotStatus(database).value
        recompositionCounter.incrementAndGet()
        latestStatus.set(status)
        Text("status=${status?.paused}")
    }

    @Composable
    private fun RobotStatusSampleReader(
        database: AppDatabase,
        latestTick: AtomicLong,
    ) {
        val sample = rememberRobotStatusSamples(database).sample.value
        latestTick.set(sample.pollTick)
        Text("tick=${sample.pollTick}")
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen clears toggledRobot on next poll when real status returns to previous polledRobot`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = openInMemoryDb()
        val settings = prepareHealthyRobot(context)
        runBlocking {
            database.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        }

        val busyState = mutableStateOf(false)
        mostrar {
            val scope = rememberCoroutineScope()
            val execute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busyState.value = it },
                    onFeedback = { _, _ -> },
                )
            }
            InstalacaoScreen(
                db = database,
                data = fakeAppData(),
                host = ScreenHost(
                    busy = busyState.value,
                    execute = execute,
                    navigate = {},
                    onOpenAppointment = {},
                ),
                onBack = {},
                onOpen = {},
            )
        }

        awaitConditionShort("estado inicial ativo carregou no primeiro poll") {
            texts().contains("Responde quem escrever") &&
                robotSwitchNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
        }

        // Desliga pela chave: toggledRobot passa a guardar paused=true antes do próximo poll de 1,5s.
        val toggleAction = robotSwitchNode().config[SemanticsActions.OnClick].action!!
        check(toggleAction.invoke()) { "switch do robô recusou o toque" }
        settleShort()

        awaitConditionShort("toggledRobot refletiu desligado imediatamente após o toque") {
            !busyState.value &&
                texts().contains("Desligado · toque para ligar o robô") &&
                robotSwitchNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.Off
        }

        // Estado real volta externamente ao MESMO RobotStatus anterior ao toggle (paused=false).
        settings.paused = false

        // Dispara o próximo poll (1,5s): mesmo com RobotStatus igual ao anterior de polledRobot,
        // pollTick avança e limpa toggledRobot, restaurando o estado real na tela.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_600L))
        settleShort()

        awaitConditionShort("próximo poll limpou toggledRobot órfão e voltou a mostrar robô ligado") {
            texts().contains("Responde quem escrever") &&
                robotSwitchNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
        }
    }

    @Test(timeout = 30_000)
    fun `rememberRobotStatus skips recomposition on unchanged ticks while rememberRobotStatusSamples increments pollTick`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = openInMemoryDb()
        val settings = prepareHealthyRobot(context)
        val statusRecompositions = AtomicInteger(0)
        val latestStatus = AtomicReference<RobotStatus?>(null)
        val latestTick = AtomicLong(0L)

        mostrar {
            Column {
                RobotStatusReader(
                    database = database,
                    recompositionCounter = statusRecompositions,
                    latestStatus = latestStatus,
                )
                RobotStatusSampleReader(
                    database = database,
                    latestTick = latestTick,
                )
            }
        }

        awaitConditionShort("primeiro poll carregou status e sample") {
            latestTick.get() >= 1L && latestStatus.get() != null
        }
        val tickAfterFirstPoll = latestTick.get()
        val recompsAfterFirstPoll = statusRecompositions.get()
        assertEquals(false, latestStatus.get()?.paused)

        // Dois ticks completos sem mudança real: pollTick avança, mas rememberRobotStatus não recompõe.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_600L))
        awaitConditionShort("segundo poll incrementou pollTick") {
            latestTick.get() > tickAfterFirstPoll
        }
        val tickAfterSecondPoll = latestTick.get()

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_600L))
        awaitConditionShort("terceiro poll incrementou pollTick") {
            latestTick.get() > tickAfterSecondPoll
        }
        Thread.sleep(50)
        settleShort()

        assertTrue(
            "rememberRobotStatusSamples deve incrementar pollTick a cada poll (antes=$tickAfterFirstPoll, depois=${latestTick.get()})",
            latestTick.get() >= tickAfterFirstPoll + 2L,
        )
        assertEquals(
            "rememberRobotStatus não deve recompor em ticks repetidos sem mudança de RobotStatus",
            recompsAfterFirstPoll,
            statusRecompositions.get(),
        )

        // Quando o estado real muda, rememberRobotStatus recompõe normalmente.
        settings.paused = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_600L))
        awaitConditionShort("mudança real de paused provoca recomposição em rememberRobotStatus") {
            latestStatus.get()?.paused == true
        }
        assertTrue(
            "rememberRobotStatus deve recompor quando o status muda",
            statusRecompositions.get() > recompsAfterFirstPoll,
        )
    }

    @Test(timeout = 30_000)
    fun `HealthPanel unmounted in flight during Ja conferi returns success message to hostExecute`() {
        val database = openInMemoryDb()
        seedUncertainOutbox(database, "out-05105-ack-ok")

        val showPanel = mutableStateOf(true)
        val actionStarted = CountDownLatch(1)
        val releaseAction = CompletableDeferred<Unit>()
        val actionDone = CountDownLatch(1)
        val returnedMessage = AtomicReference<String?>(null)
        val thrownError = AtomicReference<Throwable?>(null)
        val acknowledgedCallbacks = AtomicInteger(0)

        try {
            mostrar {
                val hostScope = rememberCoroutineScope()
                val hostExecute: (suspend () -> String) -> Unit = { block ->
                    hostScope.launch(Dispatchers.IO) {
                        actionStarted.countDown()
                        releaseAction.await()
                        try {
                            returnedMessage.set(block())
                        } catch (error: Throwable) {
                            thrownError.set(error)
                        } finally {
                            actionDone.countDown()
                        }
                    }
                }
                ScreenColumn {
                    if (showPanel.value) {
                        HealthPanel(
                            db = database,
                            onAcknowledged = { acknowledgedCallbacks.incrementAndGet() },
                            hostExecute = hostExecute,
                        )
                    }
                }
            }
            awaitHealthLoaded()
            mostra("Já conferi")

            clicar("Já conferi")
            awaitCondition("hostExecute iniciou ação de Já conferi") { actionStarted.count == 0L }

            showPanel.value = false
            settle()
            naoMostra("Saúde do sistema")

            releaseAction.complete(Unit)
            awaitCondition("ação de Já conferi concluiu após desmonte") { actionDone.count == 0L }

            assertNull("não esperava erro no sucesso de Já conferi", thrownError.get())
            assertEquals(
                "HealthPanel desmontado deve devolver o texto de sucesso ao hostExecute em vez de vazio",
                ACK_SUCCESS_05105,
                returnedMessage.get(),
            )
            assertEquals(
                "onAcknowledged não deve ser chamado após o HealthPanel desmontar",
                0,
                acknowledgedCallbacks.get(),
            )
            assertEquals(
                "resposta incerta precisa ficar marcada como conferida",
                "FAILED",
                runBlocking { database.dao().outboxMessage("out-05105-ack-ok")?.state },
            )
        } finally {
            releaseAction.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `HealthPanel unmounted in flight during Ja conferi rethrows FeedbackNotice to hostExecute`() {
        val database = openInMemoryDb()
        seedUncertainOutbox(database, "out-05105-ack-err")

        val showPanel = mutableStateOf(true)
        val actionStarted = CountDownLatch(1)
        val releaseAction = CompletableDeferred<Unit>()
        val actionDone = CountDownLatch(1)
        val returnedMessage = AtomicReference<String?>(null)
        val thrownError = AtomicReference<Throwable?>(null)
        val maintenanceEntered = CountDownLatch(1)
        val releaseMaintenance = CompletableDeferred<Unit>()
        val maintenanceDone = CountDownLatch(1)
        var maintenanceRunner: Thread? = null

        try {
            mostrar {
                val hostScope = rememberCoroutineScope()
                val hostExecute: (suspend () -> String) -> Unit = { block ->
                    hostScope.launch(Dispatchers.IO) {
                        actionStarted.countDown()
                        releaseAction.await()
                        try {
                            returnedMessage.set(block())
                        } catch (error: Throwable) {
                            thrownError.set(error)
                        } finally {
                            actionDone.countDown()
                        }
                    }
                }
                ScreenColumn {
                    if (showPanel.value) {
                        HealthPanel(
                            db = database,
                            hostExecute = hostExecute,
                        )
                    }
                }
            }
            awaitHealthLoaded()
            mostra("Já conferi")

            clicar("Já conferi")
            awaitCondition("hostExecute iniciou ação de Já conferi") { actionStarted.count == 0L }

            showPanel.value = false
            settle()
            naoMostra("Saúde do sistema")

            val runner = Thread {
                runBlocking {
                    DataMaintenanceLock.withMaintenance {
                        maintenanceEntered.countDown()
                        releaseMaintenance.await()
                    }
                }
                maintenanceDone.countDown()
            }
            maintenanceRunner = runner
            runner.start()
            awaitCondition("manutenção adquiriu trava do DataMaintenanceLock") {
                maintenanceEntered.count == 0L && DataMaintenanceLock.isMaintenanceActive
            }

            releaseAction.complete(Unit)
            awaitCondition("ação de Já conferi terminou com FeedbackNotice") { actionDone.count == 0L }

            assertNull("erro em HealthPanel desmontado não deve retornar mensagem de sucesso", returnedMessage.get())
            val failure = thrownError.get()
            assertTrue(
                "HealthPanel desmontado deve relançar FeedbackNotice ao hostExecute; veio: $failure",
                failure is FeedbackNotice,
            )
            assertEquals(ACK_LOCK_ERROR_05105, failure?.message)
        } finally {
            releaseAction.complete(Unit)
            releaseMaintenance.complete(Unit)
            maintenanceRunner?.join(10_000)
            awaitCondition("manutenção encerrou limpo") {
                !DataMaintenanceLock.isMaintenanceActive &&
                    (maintenanceEntered.count > 0L || maintenanceDone.count == 0L)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `HealthPanel unmounted in flight during diagnostic export returns success message to hostExecute`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = openInMemoryDb()
        val uri = Uri.parse("content://teste/diagnostico-05105-ok.json")
        val capturedOutput = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            uri,
            Supplier<OutputStream> { capturedOutput },
        )

        val showPanel = mutableStateOf(true)
        val actionStarted = CountDownLatch(1)
        val releaseAction = CompletableDeferred<Unit>()
        val actionDone = CountDownLatch(1)
        val returnedMessage = AtomicReference<String?>(null)
        val thrownError = AtomicReference<Throwable?>(null)

        try {
            mostrar {
                val hostScope = rememberCoroutineScope()
                val hostExecute: (suspend () -> String) -> Unit = { block ->
                    hostScope.launch(Dispatchers.IO) {
                        actionStarted.countDown()
                        releaseAction.await()
                        try {
                            returnedMessage.set(block())
                        } catch (error: Throwable) {
                            thrownError.set(error)
                        } finally {
                            actionDone.countDown()
                        }
                    }
                }
                ScreenColumn {
                    if (showPanel.value) {
                        HealthPanel(
                            db = database,
                            hostExecute = hostExecute,
                        )
                    }
                }
            }
            awaitHealthLoaded()

            clicar(SAVE_DIAGNOSTIC_BUTTON_05105)
            val pickerRequest = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("esperava abertura do seletor de destino para o diagnóstico", pickerRequest)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, pickerRequest.intent.action)

            shadowOf(activity).receiveResult(
                pickerRequest.intent,
                Activity.RESULT_OK,
                Intent().setData(uri),
            )
            settle()
            awaitCondition("hostExecute iniciou export de diagnóstico") { actionStarted.count == 0L }

            showPanel.value = false
            settle()
            naoMostra("Saúde do sistema")

            releaseAction.complete(Unit)
            awaitCondition("export de diagnóstico concluiu após desmonte") { actionDone.count == 0L }

            assertNull("não esperava erro no sucesso do export", thrownError.get())
            assertEquals(
                "HealthPanel desmontado deve devolver a mensagem de exportação ao hostExecute em vez de vazio",
                EXPORT_SUCCESS_05105,
                returnedMessage.get(),
            )
            assertTrue(
                "diagnóstico JSON precisa ter sido gravado no destino",
                capturedOutput.toString(Charsets.UTF_8.name()).contains("schemaVersion"),
            )
        } finally {
            releaseAction.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `HealthPanel unmounted in flight during diagnostic export rethrows FeedbackNotice to hostExecute`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = openInMemoryDb()
        val uri = Uri.parse("content://teste/diagnostico-05105-err.json")
        shadowOf(context.contentResolver).registerOutputStreamSupplier(
            uri,
            Supplier<OutputStream> { throw IOException("falha simulada ao abrir destino") },
        )

        val showPanel = mutableStateOf(true)
        val actionStarted = CountDownLatch(1)
        val releaseAction = CompletableDeferred<Unit>()
        val actionDone = CountDownLatch(1)
        val returnedMessage = AtomicReference<String?>(null)
        val thrownError = AtomicReference<Throwable?>(null)

        try {
            mostrar {
                val hostScope = rememberCoroutineScope()
                val hostExecute: (suspend () -> String) -> Unit = { block ->
                    hostScope.launch(Dispatchers.IO) {
                        actionStarted.countDown()
                        releaseAction.await()
                        try {
                            returnedMessage.set(block())
                        } catch (error: Throwable) {
                            thrownError.set(error)
                        } finally {
                            actionDone.countDown()
                        }
                    }
                }
                ScreenColumn {
                    if (showPanel.value) {
                        HealthPanel(
                            db = database,
                            hostExecute = hostExecute,
                        )
                    }
                }
            }
            awaitHealthLoaded()

            clicar(SAVE_DIAGNOSTIC_BUTTON_05105)
            val pickerRequest = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("esperava abertura do seletor de destino para o diagnóstico", pickerRequest)

            shadowOf(activity).receiveResult(
                pickerRequest.intent,
                Activity.RESULT_OK,
                Intent().setData(uri),
            )
            settle()
            awaitCondition("hostExecute iniciou export de diagnóstico") { actionStarted.count == 0L }

            showPanel.value = false
            settle()
            naoMostra("Saúde do sistema")

            releaseAction.complete(Unit)
            awaitCondition("export de diagnóstico falhou após desmonte") { actionDone.count == 0L }

            assertNull("falha no export desmontado não deve retornar sucesso", returnedMessage.get())
            val failure = thrownError.get()
            assertTrue(
                "HealthPanel desmontado deve relançar FeedbackNotice no erro do export; veio: $failure",
                failure is FeedbackNotice,
            )
            assertEquals(EXPORT_ERROR_05105, failure?.message)
        } finally {
            releaseAction.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `FuncionamentoPanel disables Ferramentas de suporte toggle while busy is true`() {
        val database = openInMemoryDb()
        val busyState = mutableStateOf(false)

        mostrar {
            ScreenColumn {
                FuncionamentoPanel(
                    db = database,
                    zone = ZoneId.of("America/Sao_Paulo"),
                    busy = busyState.value,
                    execute = {},
                )
            }
        }

        awaitCondition("Ferramentas de suporte renderizou recolhido") {
            nodeWithTextOrNull("Ferramentas de suporte") != null
        }
        val initialNode = clickableWithText("Ferramentas de suporte")
        assertTrue("toggle deve iniciar habilitado com busy=false", initialNode.isEnabled())
        assertEquals("Recolhido", initialNode.config.getOrNull(SemanticsProperties.StateDescription))

        busyState.value = true
        settle()

        val disabledWhileCollapsed = clickableWithText("Ferramentas de suporte")
        assertFalse(
            "Ferramentas de suporte deve ficar desabilitado enquanto busy=true",
            disabledWhileCollapsed.isEnabled(),
        )
        assertEquals("Recolhido", disabledWhileCollapsed.config.getOrNull(SemanticsProperties.StateDescription))
        naoMostra("Saúde do sistema")

        busyState.value = false
        settle()
        clicar("Ferramentas de suporte")
        awaitCondition("Ferramentas de suporte abriu após busy=false") {
            texts().contains("Saúde do sistema")
        }

        busyState.value = true
        settle()
        val disabledWhileExpanded = clickableWithText("Ferramentas de suporte")
        assertFalse(
            "Ferramentas de suporte expandido deve ficar desabilitado enquanto busy=true",
            disabledWhileExpanded.isEnabled(),
        )
        assertEquals("Expandido", disabledWhileExpanded.config.getOrNull(SemanticsProperties.StateDescription))
        mostra("Saúde do sistema")
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel hides cancelId AlertDialog while loading after rotation and restores when loaded`() {
        val database = openInMemoryDb()
        val (client, booking) = seedSingleReminder(database, "r-rot-05105")
        val reminder = runBlocking { requireNotNull(database.dao().reminder("r-rot-05105")) }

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
            displayReminders = { flowOf(listOf(reminder)) },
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
            awaitCondition("lembrete carregou com botão Cancelar pronto") {
                texts().contains("Carla Dias") && clickableWithText("Cancelar").isEnabled()
            }

            clicar("Cancelar")
            awaitCondition("diálogo de cancelar lembrete abriu antes da rotação") {
                roots().size == 2 && dialogTexts().contains("Cancelar este lembrete?")
            }

            recriar()

            assertTrue("painel precisa estar carregando logo após rotação", texts().contains("Carregando…"))
            assertEquals(
                "AlertDialog de cancelId não deve abrir enquanto loading=true após rotação",
                1,
                roots().size,
            )
            naoMostra("Cancelar este lembrete?")

            releaseReload.complete(Unit)
            settle()

            awaitCondition("AlertDialog de cancelId reabre após término da recarga") {
                roots().size == 2 &&
                    dialogTexts().contains("Cancelar este lembrete?") &&
                    dialogTexts().contains("Cancelar lembrete")
            }
            assertTrue(
                "botão Cancelar lembrete deve estar habilitado quando recarga termina",
                clickableWithText("Cancelar lembrete").isEnabled(),
            )
        } finally {
            releaseReload.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel disables Cancelar lembrete button while hostBusy is true`() {
        val database = openInMemoryDb()
        seedSingleReminder(database, "r-busy-05105")
        val hostBusyState = mutableStateOf(false)

        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(
                    db = database,
                    hostBusy = hostBusyState.value,
                )
            }
        }

        awaitCondition("lembrete carregou com botão Cancelar pronto") {
            texts().contains("Carla Dias") && clickableWithText("Cancelar").isEnabled()
        }

        clicar("Cancelar")
        awaitCondition("diálogo de cancelar lembrete abriu") {
            roots().size == 2 && dialogTexts().contains("Cancelar este lembrete?")
        }
        assertTrue(
            "botão Cancelar lembrete deve iniciar habilitado com hostBusy=false",
            clickableWithText("Cancelar lembrete").isEnabled(),
        )

        hostBusyState.value = true
        settle()

        assertEquals("diálogo de cancelar lembrete deve permanecer visível com hostBusy=true", 2, roots().size)
        assertFalse(
            "botão Cancelar lembrete deve ficar desabilitado enquanto hostBusy=true",
            clickableWithText("Cancelar lembrete").isEnabled(),
        )

        hostBusyState.value = false
        settle()

        assertTrue(
            "botão Cancelar lembrete deve voltar a ficar habilitado quando hostBusy volta a false",
            clickableWithText("Cancelar lembrete").isEnabled(),
        )
    }
}
