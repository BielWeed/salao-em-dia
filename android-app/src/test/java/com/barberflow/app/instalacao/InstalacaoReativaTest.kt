package com.barberflow.app.instalacao

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.screens.combineInstallationHealth
import com.barberflow.app.screens.outboxCountsResilientFlow
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.ShellHarness
import com.barberflow.app.ui.ShellTestActivity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class InstalacaoReativaTest : ShellHarness() {
    private val moduleDir: File = listOf(File("."), File("android-app"))
        .first { File(it, "src/main/AndroidManifest.xml").isFile }

    private val outboxCountsSql =
        "SELECT " +
            "COALESCE(SUM(CASE WHEN state='PENDING' THEN 1 ELSE 0 END), 0) AS pending, " +
            "COALESCE(SUM(CASE WHEN state='SENT' THEN 1 ELSE 0 END), 0) AS sent, " +
            "COALESCE(SUM(CASE WHEN state='FAILED' THEN 1 ELSE 0 END), 0) AS failed, " +
            "COALESCE(SUM(CASE WHEN state='UNCERTAIN' THEN 1 ELSE 0 END), 0) AS uncertain, " +
            "COALESCE(SUM(CASE WHEN state='CANCELLED' THEN 1 ELSE 0 END), 0) AS cancelled, " +
            "COALESCE(SUM(CASE WHEN state NOT IN ('PENDING','SENT','FAILED','UNCERTAIN','CANCELLED') THEN 1 ELSE 0 END), 0) AS unknown " +
            "FROM outbox"

    private fun healthyRobotStatus() = RobotStatus(
        licensed = true,
        operationalConsent = true,
        notificationPermission = true,
        listenerConnected = true,
        paused = false,
        whatsappBusinessInstalled = true,
        androidSupported = true,
    )

    private fun prepareHealthyRobot(context: Context): Pair<MessagingSettings, File> {
        val settings = MessagingSettings(context)
        settings.clearLocalData()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "inst-reativa-keys-${System.nanoTime()}").apply { mkdirs() }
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
        return settings to keysDir
    }

    private fun cleanupRobot(context: Context, settings: MessagingSettings, keysDir: File) {
        ActivationRuntime.resetForTest()
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        settings.clearLocalData()
        settings.setListenerConnected(false)
        keysDir.deleteRecursively()
    }

    private fun ShellTestActivity.awaitText(expected: String, absent: String? = null) {
        var tries = 0
        while (tries++ < 160) {
            val current = texts(this)
            val hasExpected = current.any { expected in it }
            val hasAbsent = absent != null && current.any { absent in it }
            if (hasExpected && !hasAbsent) return
            Thread.sleep(25)
            settle()
        }
        val current = texts(this)
        assertTrue("esperava '$expected' na tela; tem: $current", current.any { expected in it })
        if (absent != null) {
            assertFalse("não esperava '$absent' na tela; tem: $current", current.any { absent in it })
        }
    }

    @Test
    fun `outboxCountsFlow emits zeros on empty table and reemits exact counts across outbox transitions`() = runBlocking {
        assertEquals(
            DiagnosticOutboxCounts(0L, 0L, 0L, 0L, 0L, 0L),
            withTimeout(5_000L) { db.dao().outboxCountsFlow().first() },
        )

        val emissions = Channel<DiagnosticOutboxCounts>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.IO) {
            db.dao().outboxCountsFlow().collect { emissions.send(it) }
        }
        suspend fun awaitCounts(expected: DiagnosticOutboxCounts) {
            withTimeout(5_000L) {
                while (true) {
                    val value = emissions.receive()
                    if (value == expected) return@withTimeout
                }
            }
        }
        try {
            awaitCounts(DiagnosticOutboxCounts(0L, 0L, 0L, 0L, 0L, 0L))

            db.dao().enqueue(OutboxEntity("p1", "c1", "oi", "k-p1", state = "PENDING", attempts = 0))
            awaitCounts(DiagnosticOutboxCounts(1L, 0L, 0L, 0L, 0L, 0L))

            db.dao().enqueue(OutboxEntity("p2", "c1", "oi", "k-p2", state = "PENDING", attempts = 0))
            db.dao().enqueue(OutboxEntity("s1", "c1", "oi", "k-s1", state = "SENT", attempts = 1))
            db.dao().enqueue(OutboxEntity("f1", "c1", "oi", "k-f1", state = "FAILED", attempts = 3))
            db.dao().enqueue(OutboxEntity("x1", "c1", "oi", "k-x1", state = "CANCELLED", attempts = 0))
            db.dao().enqueue(OutboxEntity("u1", "c1", "oi", "k-u1", state = "CUSTOM_UNKNOWN", attempts = 0))
            awaitCounts(DiagnosticOutboxCounts(2L, 1L, 1L, 0L, 1L, 1L))

            assertEquals(1, db.dao().claimOutbox("p1", now = 1_000L))
            awaitCounts(DiagnosticOutboxCounts(1L, 1L, 1L, 1L, 1L, 1L))

            db.dao().finishOutbox("p1", "SENT")
            awaitCounts(DiagnosticOutboxCounts(1L, 2L, 1L, 0L, 1L, 1L))

            assertEquals(1, db.dao().claimOutbox("p2", now = 1_000L))
            awaitCounts(DiagnosticOutboxCounts(0L, 2L, 1L, 1L, 1L, 1L))

            assertEquals(1, db.dao().acknowledgeUncertainOutbox())
            awaitCounts(DiagnosticOutboxCounts(0L, 2L, 2L, 0L, 1L, 1L))
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `outboxCountsFlow query plan uses index_outbox_state without table scan`() {
        val daoSrc = File(moduleDir, "src/main/java/com/barberflow/app/data/AppDatabase.kt")
            .readText()
            .replace("\r\n", "\n")
        val normalizedSql = outboxCountsSql.replace(Regex("\\s+"), " ").trim()
        val queryBlock = daoSrc.substringBefore("fun outboxCountsFlow()").substringAfterLast("@Query(")
        val extracted = Regex("\"([^\"]+)\"").findAll(queryBlock).joinToString("") { it.groupValues[1] }
            .replace(Regex("\\s+"), " ")
            .trim()
        assertEquals("query do DAO deve coincidir com o SQL validado", normalizedSql, extracted)

        val details = buildList {
            db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $outboxCountsSql").use { cursor ->
                val detailIndex = cursor.getColumnIndexOrThrow("detail")
                while (cursor.moveToNext()) {
                    add(cursor.getString(detailIndex))
                }
            }
        }
        assertTrue(
            "EXPLAIN QUERY PLAN deve usar index_outbox_state; veio: $details",
            details.any { "index_outbox_state" in it },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `outboxCountsResilientFlow marks failure and retries after delay on transient Exception`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        var attempts = 0
        var failures = 0
        val expected = DiagnosticOutboxCounts(pending = 1L, sent = 2L, failed = 0L, uncertain = 0L, cancelled = 0L, unknown = 0L)
        val received = mutableListOf<DiagnosticOutboxCounts>()

        val job = launch {
            outboxCountsResilientFlow(
                sourceFactory = {
                    flow {
                        attempts += 1
                        if (attempts == 1) throw IllegalStateException("falha transitória")
                        emit(expected)
                    }
                },
                retryDelayMs = 1_000L,
                ioDispatcher = ioDispatcher,
                onFailure = { failures += 1 },
            ).collect { received.add(it) }
        }
        try {
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(1, failures)
            assertTrue(received.isEmpty())

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(999L))
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(1, failures)
            assertTrue(received.isEmpty())

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(1, failures)
            assertEquals(listOf(expected), received)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `outboxCountsResilientFlow rethrows CancellationException and Error without marking failure`() = runBlocking {
        var failures = 0
        var cancellationRethrown = false
        try {
            outboxCountsResilientFlow<DiagnosticOutboxCounts>(
                sourceFactory = { flow { throw CancellationException("cancelado") } },
                ioDispatcher = Dispatchers.Unconfined,
                onFailure = { failures += 1 },
            ).collect {}
        } catch (_: CancellationException) {
            cancellationRethrown = true
        }
        assertTrue("CancellationException deve ser relançada", cancellationRethrown)
        assertEquals(0, failures)

        var errorRethrown = false
        try {
            outboxCountsResilientFlow<DiagnosticOutboxCounts>(
                sourceFactory = { flow { throw AssertionError("erro fatal") } },
                ioDispatcher = Dispatchers.Unconfined,
                onFailure = { failures += 1 },
            ).collect {}
        } catch (_: AssertionError) {
            errorRethrown = true
        }
        assertTrue("Error fora de Exception deve ser relançado", errorRethrown)
        assertEquals(0, failures)
    }

    @Test
    fun `combineInstallationHealth keeps CHECKING until both sources load and clears data on failure`() {
        val zeros = DiagnosticOutboxCounts(0L, 0L, 0L, 0L, 0L, 0L)
        val uncertain = DiagnosticOutboxCounts(0L, 0L, 0L, 1L, 0L, 0L)
        val robot = healthyRobotStatus()

        val initial = combineInstallationHealth(
            outboxLoaded = false,
            outbox = null,
            outboxFailed = false,
            deviceLoaded = false,
            batteryRestricted = null,
            dismissedConfirmations = 0,
            deviceFailed = false,
        )
        assertEquals(InstallationHealth(), initial)
        assertEquals(
            InstallStatus.CHECKING,
            summarizeInstallation(robot, initial.outbox, initial.batteryRestricted, initial.failed, initial.dismissedConfirmations).status,
        )

        val onlyOutbox = combineInstallationHealth(
            outboxLoaded = true,
            outbox = zeros,
            outboxFailed = false,
            deviceLoaded = false,
            batteryRestricted = null,
            dismissedConfirmations = 0,
            deviceFailed = false,
        )
        assertNull(onlyOutbox.outbox)
        assertNull(onlyOutbox.batteryRestricted)
        assertFalse(onlyOutbox.failed)
        assertEquals(
            InstallStatus.CHECKING,
            summarizeInstallation(robot, onlyOutbox.outbox, onlyOutbox.batteryRestricted, onlyOutbox.failed, onlyOutbox.dismissedConfirmations).status,
        )

        val onlyDevice = combineInstallationHealth(
            outboxLoaded = false,
            outbox = null,
            outboxFailed = false,
            deviceLoaded = true,
            batteryRestricted = false,
            dismissedConfirmations = 0,
            deviceFailed = false,
        )
        assertNull(onlyDevice.outbox)
        assertEquals(
            InstallStatus.CHECKING,
            summarizeInstallation(robot, onlyDevice.outbox, onlyDevice.batteryRestricted, onlyDevice.failed, onlyDevice.dismissedConfirmations).status,
        )

        val deviceFailure = combineInstallationHealth(
            outboxLoaded = true,
            outbox = uncertain,
            outboxFailed = false,
            deviceLoaded = true,
            batteryRestricted = false,
            dismissedConfirmations = 2,
            deviceFailed = true,
        )
        assertTrue(deviceFailure.failed)
        assertNull(deviceFailure.outbox)
        assertNull(deviceFailure.batteryRestricted)
        assertEquals(0, deviceFailure.dismissedConfirmations)

        val outboxFailure = combineInstallationHealth(
            outboxLoaded = true,
            outbox = zeros,
            outboxFailed = true,
            deviceLoaded = true,
            batteryRestricted = false,
            dismissedConfirmations = 1,
            deviceFailed = false,
        )
        assertTrue(outboxFailure.failed)
        assertNull(outboxFailure.outbox)
        assertNull(outboxFailure.batteryRestricted)
        assertEquals(0, outboxFailure.dismissedConfirmations)

        val ready = combineInstallationHealth(
            outboxLoaded = true,
            outbox = zeros,
            outboxFailed = false,
            deviceLoaded = true,
            batteryRestricted = false,
            dismissedConfirmations = 0,
            deviceFailed = false,
        )
        assertEquals(
            InstallStatus.OK,
            summarizeInstallation(robot, ready.outbox, ready.batteryRestricted, ready.failed, ready.dismissedConfirmations).status,
        )
    }

    @Test
    fun `InstalacaoScreen reacts to uncertain outbox insertion and acknowledgement without polling`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val (settings, keysDir) = prepareHealthyRobot(context)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.awaitText("Tudo certo", absent = "Atenção")

            runBlocking {
                db.dao().enqueue(
                    OutboxEntity(
                        id = "unc-reativa-1",
                        conversationId = "chat-1",
                        body = "Horário confirmado",
                        deduplicationKey = "confirm:unc-reativa-1",
                        state = "UNCERTAIN",
                        attempts = 1,
                    ),
                )
            }
            activity.awaitText("Atenção", absent = "Tudo certo")
            activity.shows("Há 1 resposta com resultado incerto. Confira a conversa e marque Já conferi em Funcionamento.")

            runBlocking {
                assertEquals(1, db.dao().acknowledgeUncertainOutbox())
            }
            activity.awaitText("Tudo certo", absent = "Atenção")
        } finally {
            cleanupRobot(context, settings, keysDir)
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `InstalacaoScreen reacts to dismissed confirmation preference changes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val (settings, keysDir) = prepareHealthyRobot(context)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.awaitText("Tudo certo", absent = "Atenção")

            assertTrue(
                settings.recordDismissedConfirmationWarning(
                    message = "A resposta para Carla já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
                    atEpochMs = System.currentTimeMillis(),
                ),
            )
            activity.awaitText("Atenção", absent = "Tudo certo")
            activity.shows("Há 1 confirmação gravada na agenda que não foi enviada. Confira a conversa e marque Já conferi em Funcionamento.")

            assertEquals(1, settings.clearDismissedConfirmationWarnings())
            activity.awaitText("Tudo certo", absent = "Atenção")
        } finally {
            cleanupRobot(context, settings, keysDir)
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `InstalacaoScreen reevaluates battery warnings and deviceZone on ON_PAUSE ON_STOP to ON_RESUME`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val (settings, keysDir) = prepareHealthyRobot(context)
        val powerManager = context.getSystemService(PowerManager::class.java)
        val tzWarning = "O celular e a agenda estão em horários diferentes. Toque aqui para conferir."
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.awaitText("Tudo certo", absent = "Atenção")

            controller!!.pause(); controller!!.stop(); settle()
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
            controller!!.start(); controller!!.resume(); settle()
            activity.awaitText("Atenção", absent = "Tudo certo")
            activity.shows("A bateria está com restrição e pode parar o robô em segundo plano.")

            controller!!.pause(); controller!!.stop(); settle()
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            settings.recordDismissedConfirmationWarning(
                message = "A resposta para Bia já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
                atEpochMs = System.currentTimeMillis(),
            )
            controller!!.start(); controller!!.resume(); settle()
            activity.awaitText("Há 1 confirmação gravada na agenda que não foi enviada.", absent = "Tudo certo")

            controller!!.pause(); controller!!.stop(); settle()
            settings.clearDismissedConfirmationWarnings()
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            controller!!.start(); controller!!.resume(); settle()
            activity.awaitText(tzWarning, absent = "Tudo certo")

            controller!!.pause(); controller!!.stop(); settle()
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            controller!!.start(); controller!!.resume(); settle()
            activity.awaitText("Tudo certo", absent = "Atenção")
            activity.doesNotShow(tzWarning)
        } finally {
            cleanupRobot(context, settings, keysDir)
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test
    fun `InstalacaoScreen source stays reactive without 3s health polling and preserves contracts`() {
        val screenSrc = File(moduleDir, "src/main/java/com/barberflow/app/screens/InstalacaoScreen.kt")
            .readText()
            .replace("\r\n", "\n")
        val componentsSrc = File(moduleDir, "src/main/java/com/barberflow/app/instalacao/InstalacaoComponents.kt")
            .readText()
            .replace("\r\n", "\n")

        assertFalse("InstalacaoScreen não deve manter delay(3_000L)", screenSrc.contains("delay(3_000L)"))
        assertFalse("InstalacaoScreen não deve manter delay(3000L)", screenSrc.contains("delay(3000L)"))
        assertFalse("InstalacaoScreen não deve manter delay(3000)", screenSrc.contains("delay(3000)"))
        assertFalse("InstalacaoScreen não deve manter while (true)", screenSrc.contains("while (true)"))
        assertFalse("InstalacaoScreen não deve mais importar readInstallationHealth", screenSrc.contains("readInstallationHealth"))
        assertTrue("InstalacaoComponents deve preservar readInstallationHealth", componentsSrc.contains("internal suspend fun readInstallationHealth("))

        for (required in listOf(
            "outboxCountsFlow()",
            "repeatOnLifecycle(Lifecycle.State.RESUMED)",
            "OnSharedPreferenceChangeListener",
            "Channel.CONFLATED",
            "unregisterOnSharedPreferenceChangeListener",
            "ZoneId.systemDefault()",
            "Instant.now()",
            "Estilo, tempo de resposta e contagens",
        )) {
            assertTrue("InstalacaoScreen deve conter '$required'", screenSrc.contains(required))
        }

        val toggleBlock = screenSrc.substringAfter("val toggleRobot").substringBefore("Column(Modifier.fillMaxSize())")
        assertTrue("toggleRobot deve usar applicationContext", toggleBlock.contains("context.applicationContext ?: context"))
        assertTrue("toggleRobot deve envolver ligar/desligar em finishDespiteRotation", toggleBlock.contains("finishDespiteRotation {"))
        assertTrue("toggleRobot deve chamar ligarRobo(appContext, db)", toggleBlock.contains("ligarRobo(appContext, db)"))
        assertTrue("toggleRobot deve chamar desligarRobo(appContext)", toggleBlock.contains("desligarRobo(appContext)"))
    }
}
