package com.barberflow.app.instalacao

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.Destination
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class InstalacaoStatusA11y05101Test : ClientesHarness() {
    @get:Rule val temporary = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val activeRobot = RobotStatus(
        licensed = true,
        notificationPermission = true,
        listenerConnected = true,
        operationalConsent = true,
        paused = false,
    )

    private val cleanOutbox = DiagnosticOutboxCounts(
        pending = 0L,
        sent = 0L,
        failed = 0L,
        uncertain = 0L,
        cancelled = 0L,
        unknown = 0L,
    )

    @Before
    fun setUpState() {
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, false)
    }

    @After
    fun tearDownState() {
        fechaHarness()
        ActivationRuntime.resetForTest()
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
    }

    private fun prepareAllPrerequisitesExceptPaused(paused: Boolean) {
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val keys = TestKeys(temporary.newFolder("vault-${System.nanoTime()}"))
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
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
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            this.paused = paused
        }
    }

    private fun awaitCondition(description: String, check: () -> Boolean) {
        var tries = 0
        while (!check() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(description, check())
    }

    @Test(timeout = 30_000)
    fun `readEtapasPendentes treats ROBO as completed when prerequisites are ready even if paused is true`() {
        runBlocking {
            prepareAllPrerequisitesExceptPaused(paused = true)
            assertEquals(
                emptyList<EtapaInstalacao>(),
                readEtapasPendentes(context),
            )

            MessagingSettings(context).paused = false
            assertEquals(
                emptyList<EtapaInstalacao>(),
                readEtapasPendentes(context),
            )

            MessagingSettings(context).operationalEnabled = false
            assertEquals(
                listOf(EtapaInstalacao.ROBO),
                readEtapasPendentes(context),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `rememberEtapasPendentes returns null on transient read failure instead of emptyList`() {
        val observed = AtomicReference<List<EtapaInstalacao>?>(null)
        val observedHistory = CopyOnWriteArrayList<List<EtapaInstalacao>?>()
        val failureCalls = AtomicInteger(0)
        var useFailingContext by mutableStateOf(false)

        val failingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                failureCalls.incrementAndGet()
                throw IllegalStateException("falha transitória de leitura")
            }
        }

        mostrar {
            val activeContext = if (useFailingContext) failingContext else context
            CompositionLocalProvider(LocalContext provides activeContext) {
                val etapas = rememberEtapasPendentes()
                observed.set(etapas)
                observedHistory.add(etapas)
            }
        }

        awaitCondition("esperava leitura inicial com etapas pendentes") {
            observed.get()?.isNotEmpty() == true
        }

        useFailingContext = true
        settle()

        awaitCondition("esperava rememberEtapasPendentes retornar null na falha transitória") {
            failureCalls.get() >= 1 && observed.get() == null
        }

        assertNull(observed.get())
        assertFalse(
            "falha de leitura nunca deve emitir emptyList()",
            observedHistory.any { it != null && it.isEmpty() },
        )
    }

    @Test(timeout = 30_000)
    fun `rememberEtapasPendentes stays null when initial read fails`() {
        val observed = AtomicReference<List<EtapaInstalacao>?>(null)
        val observedHistory = CopyOnWriteArrayList<List<EtapaInstalacao>?>()
        val failureCalls = AtomicInteger(0)

        val failingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                failureCalls.incrementAndGet()
                throw IllegalStateException("falha inicial de leitura")
            }
        }

        mostrar {
            CompositionLocalProvider(LocalContext provides failingContext) {
                val etapas = rememberEtapasPendentes()
                observed.set(etapas)
                observedHistory.add(etapas)
            }
        }

        awaitCondition("esperava chamada inicial de readEtapasPendentes") {
            failureCalls.get() >= 1
        }
        repeat(4) {
            Thread.sleep(25)
            settle()
        }

        assertNull(observed.get())
        assertTrue(
            "falha inicial não pode trocar null por emptyList(); histórico: $observedHistory",
            observedHistory.all { it == null },
        )
    }

    @Test(timeout = 30_000)
    fun `InstalacaoSummaryCard exposes LiveRegionMode Polite`() {
        var summary by mutableStateOf(
            InstallSummary(
                status = InstallStatus.ATTENTION,
                title = "Atenção",
                detail = "Robô desligado. Ligue a chave abaixo para responder no WhatsApp.",
                actionDestination = Destination.RoboGuia,
            ),
        )

        mostrar {
            InstalacaoSummaryCard(
                summary = summary,
                onAction = {},
            )
        }

        val attentionPolite = allNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Atenção" }
                } &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                        it.text == "Robô desligado. Ligue a chave abaixo para responder no WhatsApp."
                    }
                }
        }
        assertTrue("InstalacaoSummaryCard em ATTENTION deve expor LiveRegionMode.Polite", attentionPolite)

        summary = InstallSummary(
            status = InstallStatus.OK,
            title = "Tudo certo",
            detail = "O robô está pronto para responder no WhatsApp.",
            actionDestination = null,
        )
        settle()

        val okPolite = allNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Tudo certo" }
                }
        }
        assertTrue("InstalacaoSummaryCard em OK deve expor LiveRegionMode.Polite", okPolite)
    }

    @Test(timeout = 30_000)
    fun `buildFuncionamentoStatusLines includes unknown_replies and inconsistent_diagnostic without breaking clean outbox`() {
        val cleanLines = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox,
            batteryRestricted = false,
        )
        assertEquals(4, cleanLines.size)
        assertTrue(cleanLines.none { it.id == "unknown_replies" || it.id == "inconsistent_diagnostic" })

        val oneUnknown = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(unknown = 1L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine(
                id = "unknown_replies",
                text = "1 registro de resposta não reconhecido — confira em Ferramentas de suporte",
                tone = FuncionamentoStatusTone.ATTENTION,
            ),
            oneUnknown.first { it.id == "unknown_replies" },
        )
        assertTrue(oneUnknown.none { it.id == "inconsistent_diagnostic" })

        val manyUnknown = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(unknown = 4L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine(
                id = "unknown_replies",
                text = "4 registros de resposta não reconhecidos — confira em Ferramentas de suporte",
                tone = FuncionamentoStatusTone.ATTENTION,
            ),
            manyUnknown.first { it.id == "unknown_replies" },
        )
        assertTrue(manyUnknown.none { it.id == "inconsistent_diagnostic" })

        val negativeUncertain = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(uncertain = -1L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine(
                id = "inconsistent_diagnostic",
                text = "Diagnóstico inconsistente — atualize em Ferramentas de suporte",
                tone = FuncionamentoStatusTone.ATTENTION,
            ),
            negativeUncertain.first { it.id == "inconsistent_diagnostic" },
        )
        assertTrue(negativeUncertain.none { it.id == "uncertain_replies" || it.id == "unknown_replies" })

        val negativeUnknown = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(unknown = -2L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine(
                id = "inconsistent_diagnostic",
                text = "Diagnóstico inconsistente — atualize em Ferramentas de suporte",
                tone = FuncionamentoStatusTone.ATTENTION,
            ),
            negativeUnknown.first { it.id == "inconsistent_diagnostic" },
        )
        assertTrue(negativeUnknown.none { it.id == "unknown_replies" })

        val failedDiagnostic = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(unknown = 2L, uncertain = -1L),
            batteryRestricted = false,
            diagnosticFailed = true,
        )
        assertTrue(failedDiagnostic.none { it.id == "unknown_replies" || it.id == "inconsistent_diagnostic" })
    }
}
