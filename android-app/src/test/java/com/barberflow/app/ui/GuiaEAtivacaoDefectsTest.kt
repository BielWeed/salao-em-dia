package com.barberflow.app.ui

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.activation.ACTIVATION_NO_DEVICE_CODE_HINT
import com.barberflow.app.activation.ActivationAttemptPollResult
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationUiAttemptState
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.activation.activationMessage
import com.barberflow.app.agenda.AgendaTimePickerDialog
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.onboardingErrorMessage
import com.barberflow.app.readIgnoringBatteryOptimizations
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

class GuiaDefectsTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BarberTheme {
                content()
            }
        }
    }

    companion object {
        @Volatile
        var content: @Composable () -> Unit = {}
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-port-xhdpi")
class GuiaEAtivacaoDefectsTest {
    private var controller: ActivityController<GuiaDefectsTestActivity>? = null
    private val moduleDir: File = listOf(File("."), File("android-app"))
        .first { File(it, "src/main/AndroidManifest.xml").isFile }

    @Before
    fun setUp() {
        ActivationRuntime.resetForTest()
        ActivationUiAttemptState.resetForTest()
        GuiaDefectsTestActivity.content = {}
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        ActivationRuntime.resetForTest()
        ActivationUiAttemptState.resetForTest()
        GuiaDefectsTestActivity.content = {}
    }

    private fun launch(content: @Composable () -> Unit): GuiaDefectsTestActivity {
        GuiaDefectsTestActivity.content = content
        val started = Robolectric.buildActivity(GuiaDefectsTestActivity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = controller?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: ComponentActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun allTexts(activity: ComponentActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun awaitText(activity: ComponentActivity, expected: String): List<String> {
        var texts = allTexts(activity)
        var tries = 0
        while (texts.none { it == expected } && tries++ < 60) {
            Thread.sleep(25)
            settle()
            texts = allTexts(activity)
        }
        assertTrue("esperava '$expected' na tela; textos: $texts", texts.any { it == expected })
        return texts
    }

    private fun click(activity: ComponentActivity, label: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' na tela; textos: ${allTexts(activity)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "botão '$label' recusou o toque" }
        settle()
    }

    @Test(timeout = 30_000)
    fun `non-compact AgendaTimePickerDialog displays resultLabel 24_00 and omits prefix when blank`() {
        var blankLabel by mutableStateOf(false)
        val activity = launch {
            AgendaTimePickerDialog(
                initialTime = LocalTime.MIDNIGHT,
                onDismiss = {},
                onSelect = {},
                title = "Fechamento",
                resultLabel = { picked ->
                    if (blankLabel) ""
                    else if (picked == LocalTime.MIDNIGHT) "24:00"
                    else "%02d:%02d".format(picked.hour, picked.minute)
                },
            )
        }

        val withLabel = awaitText(activity, "Vai ficar 24:00")
        assertTrue(withLabel.any { it == "Selecionar" })
        assertTrue(withLabel.any { it == "Cancelar" })

        blankLabel = true
        settle()
        val withoutLabel = allTexts(activity)
        assertFalse(
            "não deve exibir 'Vai ficar' quando resultLabel retorna vazio; textos: $withoutLabel",
            withoutLabel.any { it.startsWith("Vai ficar") },
        )
    }

    @Test(timeout = 30_000)
    fun `ActivationPanel shows paste field in playDistribution even when ANDROID_ID is missing`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, null)

        val playActivity = launch {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ActivationPanel(playDistribution = true)
            }
        }
        val playTexts = awaitText(playActivity, "Código deste aparelho")
        assertTrue(playTexts.any { it == activationMessage(ActivationResult.NO_DEVICE_ID) })
        assertTrue(playTexts.any { it == ACTIVATION_NO_DEVICE_CODE_HINT })
        assertTrue(
            "versão Play deve exibir campo Código de ativação sem ANDROID_ID; textos: $playTexts",
            playTexts.any { it == "Código de ativação" },
        )
        assertTrue(playTexts.any { it == "Colar" })
        assertTrue(playTexts.any { it == "Ativar" })
        assertTrue(
            "deve existir campo editável na versão Play sem ANDROID_ID",
            roots(playActivity).flatMap { it.walk().toList() }.any { it.config.contains(SemanticsActions.SetText) },
        )
    }

    @Test
    fun `readIgnoringBatteryOptimizations returns null without throwing when PowerManager is absent and runs off caller thread`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val caller = Thread.currentThread()
        var queriedOn: Thread? = null
        val noPowerContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) {
                    queriedOn = Thread.currentThread()
                    return null
                }
                return super.getSystemService(name)
            }
        }

        val result = runBlocking { readIgnoringBatteryOptimizations(noPowerContext) }
        assertNull(result)
        assertNotEquals("consulta ao PowerManager não deve rodar na thread chamadora", caller, queriedOn)
        assertTrue("deve rodar no pool de IO (thread=$queriedOn)", queriedOn?.name?.contains("DefaultDispatcher") == true)
    }

    @Test(timeout = 30_000)
    fun `OnboardingPanel shows visible statusError when readOnboardingRuntimeStatus fails and clears on retry`() {
        assertNull(onboardingErrorMessage(catalogError = false, statusError = false))
        assertEquals(
            "Não foi possível ler seus cadastros.",
            onboardingErrorMessage(catalogError = true, statusError = false),
        )
        assertEquals(
            "Não foi possível verificar a ativação e o estado do robô.",
            onboardingErrorMessage(catalogError = false, statusError = true),
        )
        assertEquals(
            "Não foi possível ler seus cadastros nem o estado do robô.",
            onboardingErrorMessage(catalogError = true, statusError = true),
        )

        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        val shouldFail = AtomicBoolean(true)
        val failingContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver {
                if (shouldFail.get()) throw SecurityException("falha simulada")
                return super.getContentResolver()
            }
        }
        try {
            val activity = launch {
                CompositionLocalProvider(LocalContext provides failingContext) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        OnboardingPanel(
                            db = db,
                            onNavigate = {},
                            onOpenBarbearia = {},
                            onFinish = {},
                        )
                    }
                }
            }

            val expectedError = "Não foi possível verificar a ativação e o estado do robô."
            val texts = awaitText(activity, expectedError)
            assertTrue(texts.any { it == "Tentar de novo" })

            shouldFail.set(false)
            click(activity, "Tentar de novo")
            var after = allTexts(activity)
            var tries = 0
            while (after.any { it == expectedError } && tries++ < 60) {
                Thread.sleep(25)
                settle()
                after = allTexts(activity)
            }
            assertFalse(
                "aviso de erro deve sumir após nova tentativa bem-sucedida; textos: $after",
                after.any { it == expectedError },
            )
        } finally {
            controller?.let { runCatching { it.pause().stop().destroy() } }
            controller = null
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun `RoboGuiaScreen preserves licencaAtiva across rotation without flashing CONFERINDO_ATIVACAO`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
            }
            ActivationRuntime.setForTest(activationController)

            val waInfo = PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply {
                    packageName = WHATSAPP_BUSINESS_PACKAGE
                    enabled = true
                }
            }
            shadowOf(context.packageManager).installPackage(waInfo)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.operationalEnabled = true
            settings.paused = true
            settings.setListenerConnected(true)

            val activity = launch { RoboGuiaScreen(onBack = {}) }
            awaitText(activity, "Falta só ligar o robô.")

            val active = requireNotNull(controller)
            active.recreate()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
            flushPendingLayout()
            val firstFrameTexts = allTexts(active.get())
            assertFalse(
                "licencaAtiva deve sobreviver à rotação sem piscar Conferindo a ativação; textos: $firstFrameTexts",
                firstFrameTexts.any { it.contains("Conferindo a ativação") },
            )
            assertTrue(
                "tela deve continuar em Falta só ligar o robô; textos: $firstFrameTexts",
                firstFrameTexts.any { it == "Falta só ligar o robô." },
            )
        } finally {
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir?.deleteRecursively()
        }
    }

    @Test
    fun `RoboGuiaScreen ActivationPanel and OperationalApp satisfy rotation and IO safety contracts`() {
        val roboGuia = File(moduleDir, "src/main/java/com/barberflow/app/instalacao/RoboGuiaScreen.kt")
            .readText().replace("\r\n", "\n")
        val onResumeBlock = roboGuia.substringAfter("Lifecycle.Event.ON_RESUME").substringBefore("onDispose")
        assertFalse("ON_RESUME não deve limpar erroLigar incondicionalmente", onResumeBlock.contains("erroLigar = null"))
        assertTrue(
            "licencaAtiva deve usar rememberSaveable sem chave context",
            roboGuia.contains("var licencaAtiva by rememberSaveable { mutableStateOf<Boolean?>(null) }"),
        )
        assertTrue(
            "erroLigar deve limpar quando estadoFinal sai de PRONTO_PARA_LIGAR",
            roboGuia.contains("if (progresso.estadoFinal != EstadoFinalRoboGuia.PRONTO_PARA_LIGAR)"),
        )
        assertTrue(
            "AppStartup.rebindListener deve rodar em Dispatchers.IO com appContext",
            roboGuia.contains("withContext(Dispatchers.IO) { AppStartup.rebindListener(appContext) }"),
        )
        val ligarBlock = roboGuia.substringAfter("val ligarRobo").substringBefore("val perguntarAvisos")
        assertTrue(
            "ligarRobo deve limpar erroLigar antes de scope.launch",
            ligarBlock.indexOf("erroLigar = null") in 0 until ligarBlock.indexOf("scope.launch"),
        )
        assertTrue("ligarRobo deve proteger gravação com finishDespiteRotation", ligarBlock.contains("finishDespiteRotation"))
        val aceitoBlock = roboGuia.substringAfter("label = \"Aceito\"").substringBefore("GuiaStepCard(")
        assertTrue(
            "salvandoTermo = true deve ocorrer antes de scope.launch",
            aceitoBlock.indexOf("salvandoTermo = true") in 0 until aceitoBlock.indexOf("scope.launch"),
        )
        assertTrue("botão Aceito deve proteger gravação com finishDespiteRotation", aceitoBlock.contains("finishDespiteRotation"))
        val lerLicencaBlock = roboGuia.substringAfter("private suspend fun lerLicencaAtiva")
        assertTrue(
            "lerLicencaAtiva deve usar applicationContext",
            lerLicencaBlock.contains("context.applicationContext ?: context"),
        )

        val activation = File(moduleDir, "src/main/java/com/barberflow/app/activation/ActivationPanel.kt")
            .readText().replace("\r\n", "\n")
        assertTrue(
            "ActivationPanel deve exibir campo quando playDistribution mesmo sem deviceCode",
            activation.contains("if (!permanent && (deviceCode != null || playDistribution))"),
        )
        assertTrue("ActivationPanel deve observar mudança de licença ativa", activation.contains("LaunchedEffect(activeLicenseKey)"))
        assertTrue("ActivationPanel deve usar poll atômico em memória fora da Activity", activation.contains("ActivationUiAttemptState.poll("))
        assertTrue("ActivationPanel deve proteger consumo inline com isActive", activation.contains("if (isActive)"))
        assertFalse("ActivationPanel não deve manter activationAttemptPending em rememberSaveable", activation.contains("activationAttemptPending"))
        assertTrue("ActivationPanel deve proteger ativação e limpezas com finishDespiteRotation", activation.contains("finishDespiteRotation {"))
        assertTrue("ActivationPanel deve limpar alertas com appContext", activation.contains("RobotAlerts(appContext).clearActivationAlert()"))
        assertTrue("ActivationPanel deve cancelar TrialReminder com appContext", activation.contains("TrialReminder(appContext).cancel()"))
        assertTrue("ActivationPanel deve cancelar PaidReminder com appContext", activation.contains("PaidReminder(appContext).cancel()"))
        assertTrue("ActivationPanel deve reconciliar extras com appContext", activation.contains("reconcileRobotExtras(appContext)"))

        val agendaComponents = File(moduleDir, "src/main/java/com/barberflow/app/agenda/AgendaComponents.kt")
            .readText().replace("\r\n", "\n")
        assertEquals(
            "Os dois ramos de AgendaTimePickerDialog devem guardar resultLabel com isNotBlank()",
            2,
            Regex("""if \(formattedResult\.isNotBlank\(\)\)""").findAll(agendaComponents).count(),
        )

        val operational = File(moduleDir, "src/main/java/com/barberflow/app/OperationalApp.kt")
            .readText().replace("\r\n", "\n")
        val markBlock = operational.substringAfter("val markOnboardingCompleted").substringBefore("val go:")
        assertTrue("markOnboardingCompleted deve usar apply()", markBlock.contains(".apply()"))
        assertFalse("markOnboardingCompleted não deve usar commit() síncrono", markBlock.contains(".commit()"))
    }

    @Test
    fun `ActivationUiAttemptState delivers failed or succeeded result once and ignores stale ids`() {
        val failedId = ActivationUiAttemptState.start()
        assertEquals(ActivationAttemptPollResult.InFlight, ActivationUiAttemptState.poll(failedId))

        ActivationUiAttemptState.finish(failedId, ActivationResult.INVALID_CODE, null)
        val failed = ActivationUiAttemptState.poll(failedId) as? ActivationAttemptPollResult.Completed
        assertEquals(ActivationResult.INVALID_CODE, failed?.snapshot?.result)
        assertEquals(
            "resultado deve ser consumido uma única vez",
            ActivationAttemptPollResult.Missing,
            ActivationUiAttemptState.poll(failedId),
        )

        val successId = ActivationUiAttemptState.start()
        assertEquals(
            "id antigo não deve consumir tentativa nova",
            ActivationAttemptPollResult.Missing,
            ActivationUiAttemptState.poll(failedId),
        )
        ActivationUiAttemptState.finish(successId, ActivationResult.ACTIVATED, null)
        val success = ActivationUiAttemptState.poll(successId) as? ActivationAttemptPollResult.Completed
        assertEquals(ActivationResult.ACTIVATED, success?.snapshot?.result)
        assertEquals(ActivationAttemptPollResult.Missing, ActivationUiAttemptState.poll(successId))
    }
}
