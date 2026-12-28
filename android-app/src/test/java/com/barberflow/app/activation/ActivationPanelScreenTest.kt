package com.barberflow.app.activation

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlertKind
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.ui.DOUBLE_TAP_GUARD_MS
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.licensing.DeviceCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ActivationPanelTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BarberTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val activeKeyboard = keyboardController
                    if (activeKeyboard != null) {
                        CompositionLocalProvider(LocalSoftwareKeyboardController provides activeKeyboard) {
                            ActivationPanel(zone = zoneState, playDistribution = playDistribution)
                        }
                    } else {
                        ActivationPanel(zone = zoneState, playDistribution = playDistribution)
                    }
                }
            }
        }
    }

    companion object {
        /** Versão Google Play na tela (sem o botão de enviar). Volta a `false` no fim de cada teste que liga. */
        @Volatile
        var playDistribution: Boolean = false

        @Volatile
        var keyboardController: SoftwareKeyboardController? = null

        var zoneState: ZoneId by mutableStateOf(DEFAULT_STORE_ZONE)
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ActivationPanelScreenTest {
    private var controller: ActivityController<ActivationPanelTestActivity>? = null

    @Before
    fun setUp() {
        ActivationPanelTestActivity.playDistribution = false
        ActivationPanelTestActivity.keyboardController = null
        ActivationPanelTestActivity.zoneState = DEFAULT_STORE_ZONE
        ActivationRuntime.resetForTest()
        ActivationUiAttemptState.resetForTest()
        resetShareDeviceCodeTapGuardForTest()
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        ActivationPanelTestActivity.playDistribution = false
        ActivationPanelTestActivity.keyboardController = null
        ActivationPanelTestActivity.zoneState = DEFAULT_STORE_ZONE
        ActivationRuntime.resetForTest()
        ActivationUiAttemptState.resetForTest()
        resetShareDeviceCodeTapGuardForTest()
    }

    private fun launch(): ActivationPanelTestActivity {
        val started = Robolectric.buildActivity(ActivationPanelTestActivity::class.java).setup()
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

    private fun awaitLoaded(activity: ComponentActivity): List<String> {
        var texts = allTexts(activity)
        var tries = 0
        while (texts.none { it == "Código deste aparelho" } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            texts = allTexts(activity)
        }
        assertTrue("ActivationPanel deveria terminar de carregar; textos: $texts", texts.any { it == "Código deste aparelho" })
        return texts
    }

    private fun awaitText(activity: ComponentActivity, expected: String): List<String> {
        var texts = allTexts(activity)
        var tries = 0
        while (texts.none { it.contains(expected) } && tries++ < 80) {
            Thread.sleep(25)
            settle()
            texts = allTexts(activity)
        }
        assertTrue("esperava '$expected' na tela; textos: $texts", texts.any { it.contains(expected) })
        return texts
    }

    private fun editableFieldNode(activity: ComponentActivity, label: String): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; textos: ${allTexts(activity)}")

    private fun setText(activity: ComponentActivity, label: String, value: String) {
        val node = editableFieldNode(activity, label)
        check(node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "campo '$label' recusou texto"
        }
        settle()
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

    private fun textColor(activity: ComponentActivity, exactText: String): Color {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == exactText } &&
                candidate.config.contains(SemanticsActions.GetTextLayoutResult)
        } ?: error("nenhum texto '$exactText' com TextLayoutResult na tela; textos: ${allTexts(activity)}")
        val layoutResults = mutableListOf<TextLayoutResult>()
        val gotLayout = node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layoutResults) == true
        assertTrue("esperava TextLayoutResult para '$exactText'", gotLayout && layoutResults.isNotEmpty())
        return layoutResults.first().layoutInput.style.color
    }

    @Test(timeout = 30_000)
    fun `when device code is missing shows error once and hides activation form`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, null)

        val activity = launch()
        val texts = awaitLoaded(activity)
        val noDeviceMessage = activationMessage(ActivationResult.NO_DEVICE_ID)

        assertEquals(
            "A mensagem de código do aparelho ausente deve aparecer uma única vez; textos: $texts",
            1,
            texts.count { it == noDeviceMessage },
        )
        assertTrue(
            "Deve explicar que não dá para ativar sem o código do aparelho; textos: $texts",
            texts.any { it == ACTIVATION_NO_DEVICE_CODE_HINT },
        )
        assertFalse("Campo Código de ativação deve ficar escondido sem deviceCode; textos: $texts", texts.any { it == "Código de ativação" })
        assertFalse("Botão Colar deve ficar escondido sem deviceCode; textos: $texts", texts.any { it == "Colar" })
        assertFalse("Botão Ativar deve ficar escondido sem deviceCode; textos: $texts", texts.any { it == "Ativar" })
        assertTrue(
            "Não deve existir campo editável sem deviceCode",
            roots(activity).flatMap { it.walk().toList() }.none { it.config.contains(SemanticsActions.SetText) },
        )
    }

    @Test(timeout = 30_000)
    fun `when device code is available shows device code and activation form`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val expectedCode = DeviceCode.format(DeviceCode.deviceIdFor("0123456789abcdef", context.packageName))

        val activity = launch()
        val texts = awaitLoaded(activity)

        assertTrue("Deve exibir o código do aparelho; textos: $texts", texts.any { it == expectedCode })
        assertFalse(
            "Não deve exibir erro de código ausente quando há deviceCode; textos: $texts",
            texts.any { it == activationMessage(ActivationResult.NO_DEVICE_ID) },
        )
        assertFalse(
            "Não deve exibir aviso de bloqueio sem deviceCode; textos: $texts",
            texts.any { it == ACTIVATION_NO_DEVICE_CODE_HINT },
        )
        assertTrue("Campo Código de ativação deve aparecer com deviceCode; textos: $texts", texts.any { it == "Código de ativação" })
        assertTrue("Botão Colar deve aparecer com deviceCode; textos: $texts", texts.any { it == "Colar" })
        assertTrue("Botão Ativar deve aparecer com deviceCode; textos: $texts", texts.any { it == "Ativar" })
        assertTrue(
            "Campo editável deve existir com deviceCode",
            roots(activity).flatMap { it.walk().toList() }.any { it.config.contains(SemanticsActions.SetText) },
        )
    }

    @Test(timeout = 30_000)
    fun `activating with robot already enabled restarts keep-alive, arms watchdog, and clears activation alert`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val originalEnabled = KeepAlive.enabled
        val originalStarter = KeepAlive.starter
        val starts = CopyOnWriteArrayList<Intent>()
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val validToken = keys.issuer().issue(deviceId)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            ActivationRuntime.setForTest(activationController)

            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            KeepAlive.resetPendingForTest()
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent -> starts += intent }
            MessagingSettings(context).apply {
                operationalEnabled = true
                paused = false
            }
            RobotWatchdog.cancel(context)
            shadowOf(alarmManager).scheduledAlarms.clear()
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.ATIVACAO))
            assertNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID))

            val activity = launch()
            awaitLoaded(activity)
            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")
            awaitText(activity, activationMessage(ActivationResult.ACTIVATED))

            val deadline = System.currentTimeMillis() + 5_000L
            while ((starts.isEmpty() || shadowOf(alarmManager).scheduledAlarms.isEmpty()) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(25)
                settle()
            }
            assertEquals("ativação com robô ligado deve religar o serviço em primeiro plano", 1, starts.size)
            assertEquals("ativação com robô ligado deve rearmar o vigia", 1, shadowOf(alarmManager).scheduledAlarms.size)
            assertNull(
                "ativação deve limpar o aviso de falta de ativação na bandeja",
                shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID),
            )
        } finally {
            KeepAlive.enabled = originalEnabled
            KeepAlive.starter = originalStarter
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            notifications.cancelAll()
            keysDir?.deleteRecursively()
        }
    }

    // ---- teste grátis na tela de Ativação (desenho 19/12/2026, emenda 1) ----

    private val trialStart = java.time.Instant.parse("2026-12-19T12:00:00Z")
    private val trialEnd = trialStart.plus(Duration.ofDays(7)) // sábado, 26/12, 09:00 em São Paulo
    private var trialNow = trialStart

    /** Monta a ativação real com relógio falso e entrega o aparelho e as chaves. */
    private fun withTrialRuntime(block: (keys: TestKeys, deviceId: java.util.UUID, controller: ActivationController) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            trialNow = trialStart
            val activation = ActivationController(
                MemoryActivationStore(), keys.verifier, { deviceId }, MemoryClockStore(),
            ) { trialNow }
            ActivationRuntime.setForTest(activation)
            block(keys, deviceId, activation)
        } finally {
            keysDir?.deleteRecursively()
        }
    }

    private fun activateTrialNow(keys: TestKeys, deviceId: java.util.UUID, activation: ActivationController) {
        kotlinx.coroutines.runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.trialToken(deviceId, trialStart, trialEnd)))
        }
    }

    @Test(timeout = 60_000)
    fun `during the trial the status shows the end day and the activation field stays visible`() {
        withTrialRuntime { keys, deviceId, activation ->
            activateTrialNow(keys, deviceId, activation)
            val texts = awaitLoaded(launch())
            assertTrue("Faixa com dia e data; textos: $texts", texts.any { it == "Teste grátis até sábado, 26/12" })
            assertFalse("Não diz 'Ativado ✓' durante o teste; textos: $texts", texts.any { it.startsWith("Ativado neste aparelho") })
            assertTrue("Campo de colar segue à vista; textos: $texts", texts.any { it == "Código de ativação" })
            assertTrue(texts.any { it == "Colar" })
            assertTrue(texts.any { it == "Ativar" })
            assertTrue("Botão de enviar o código do aparelho; textos: $texts", texts.any { it == "Enviar pelo WhatsApp" })
        }
    }

    @Test(timeout = 60_000)
    fun `play version hides the send button and shows the contact text`() {
        ActivationPanelTestActivity.playDistribution = true
        try {
            withTrialRuntime { keys, deviceId, activation ->
                activateTrialNow(keys, deviceId, activation)
                val texts = awaitLoaded(launch())
                assertFalse("Sem botão de enviar na versão Play; textos: $texts", texts.any { it == "Enviar pelo WhatsApp" })
                assertTrue("Copiar continua; textos: $texts", texts.any { it == "Copiar" })
                assertTrue("Texto de contato; textos: $texts", texts.any { it == PLAY_DEVICE_CODE_HINT })
                assertTrue("Campo de colar segue à vista; textos: $texts", texts.any { it == "Código de ativação" })
            }
        } finally {
            ActivationPanelTestActivity.playDistribution = false
        }
    }

    @Test(timeout = 60_000)
    fun `when the trial ends with the screen open the panel changes to the ended state without restarting`() {
        withTrialRuntime { keys, deviceId, activation ->
            activateTrialNow(keys, deviceId, activation)
            val activity = launch()
            awaitText(activity, "Teste grátis até sábado, 26/12")
            trialNow = trialEnd.plusSeconds(5)
            val texts = awaitText(activity, TRIAL_OVER_STATUS)
            assertTrue("Frase do desenho; textos: $texts", texts.any { it == TRIAL_EXPIRED_MESSAGE })
            assertTrue("Código do aparelho à vista; textos: $texts", texts.any { it == DeviceCode.format(deviceId) })
            assertTrue("Botão de enviar o código do aparelho; textos: $texts", texts.any { it == "Enviar pelo WhatsApp" })
            assertTrue("Campo de colar o permanente; textos: $texts", texts.any { it == "Código de ativação" })
            assertFalse(texts.any { it.startsWith("Ativado neste aparelho") })
        }
    }

    @Test(timeout = 60_000)
    fun `pasting the permanent code over an ended trial activates it for good`() {
        withTrialRuntime { keys, deviceId, activation ->
            activateTrialNow(keys, deviceId, activation)
            trialNow = trialEnd.plus(Duration.ofDays(3))
            val activity = launch()
            awaitText(activity, TRIAL_OVER_STATUS)
            setText(activity, "Código de ativação", keys.issuer().issue(deviceId))
            click(activity, "Ativar")
            val texts = awaitText(activity, activationMessage(ActivationResult.ACTIVATED))
            assertTrue(texts.any { it.startsWith("Ativado neste aparelho") })
            assertFalse("O campo some depois do permanente; textos: $texts", texts.any { it == "Código de ativação" })
            assertTrue(activation.view().automationAllowed)
        }
    }

    @Test(timeout = 60_000)
    fun `a trial code pasted over a permanent answers already activated and keeps the permanent`() {
        withTrialRuntime { keys, deviceId, activation ->
            kotlinx.coroutines.runBlocking {
                activation.initialize()
                assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.issuer().issue(deviceId)))
            }
            val activity = launch()
            awaitText(activity, "Ativado neste aparelho")
            // O campo some com o permanente; o teste é colado por quem chega com a tela em estado antigo.
            kotlinx.coroutines.runBlocking {
                assertEquals(
                    ActivationResult.ALREADY_PERMANENT,
                    activation.activate(keys.trialToken(deviceId, trialStart, trialEnd)),
                )
            }
            assertEquals(ActivationPlan.LIFETIME, activation.view().plan)
            assertTrue(activation.view().automationAllowed)
            assertEquals(
                "Este aparelho já está ativado para sempre; o código de teste não é necessário.",
                activationMessage(ActivationResult.ALREADY_PERMANENT),
            )
        }
    }

    @Test(timeout = 60_000)
    fun `an expired trial code pasted on the screen says it expired and writes nothing`() {
        withTrialRuntime { keys, deviceId, activation ->
            kotlinx.coroutines.runBlocking { activation.initialize() }
            val activity = launch()
            awaitLoaded(activity)
            val expired = keys.trialToken(deviceId, trialStart.minus(Duration.ofDays(10)), trialStart.minus(Duration.ofDays(3)))
            setText(activity, "Código de ativação", expired)
            click(activity, "Ativar")
            awaitText(activity, "Este código de teste já venceu. Peça um novo para quem te vendeu.")
            assertFalse(activation.view().automationAllowed)
            assertNull("nada foi guardado", activation.view().plan)
        }
    }

    @Test(timeout = 60_000)
    fun `pasting a valid trial code activates it and says until when`() {
        withTrialRuntime { keys, deviceId, activation ->
            kotlinx.coroutines.runBlocking { activation.initialize() }
            val activity = launch()
            awaitLoaded(activity)
            setText(activity, "Código de ativação", keys.trialToken(deviceId, trialStart, trialEnd))
            click(activity, "Ativar")
            val texts = awaitText(activity, "Pronto! Teste grátis ativado até sábado, 26/12.")
            assertTrue(texts.any { it == "Teste grátis até sábado, 26/12" })
            assertTrue(activation.view().automationAllowed)
        }
    }

    @Test(timeout = 60_000)
    fun `extending the trial with a later trial code removes the old trial reminder from the tray`() {
        withTrialRuntime { keys, deviceId, activation ->
            val context = ApplicationProvider.getApplicationContext<Context>()
            val notifications = context.getSystemService(NotificationManager::class.java)
            activateTrialNow(keys, deviceId, activation)
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            // O lembrete do teste antigo ("termina sábado, 26/12") está na bandeja.
            trialNow = trialEnd.minus(java.time.Duration.ofDays(1))
            assertTrue(com.barberflow.app.messaging.TrialReminder(context).notifyIfDue(activation.view(), trialNow))
            assertNotNull(shadowOf(notifications).getNotification(com.barberflow.app.messaging.TrialReminder.NOTIFICATION_ID))
            try {
                val activity = launch()
                awaitLoaded(activity)
                val laterEnd = trialEnd.plus(java.time.Duration.ofDays(7))
                setText(activity, "Código de ativação", keys.trialToken(deviceId, trialNow, laterEnd))
                click(activity, "Ativar")
                awaitText(activity, "Pronto! Teste grátis ativado até sábado, 02/01.")
                val deadline = System.currentTimeMillis() + 5_000L
                while (shadowOf(notifications).getNotification(com.barberflow.app.messaging.TrialReminder.NOTIFICATION_ID) != null &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(25)
                    settle()
                }
                assertNull(
                    "o lembrete com a data antiga não pode ficar na bandeja depois do teste prorrogado",
                    shadowOf(notifications).getNotification(com.barberflow.app.messaging.TrialReminder.NOTIFICATION_ID),
                )
            } finally {
                notifications.cancelAll()
            }
        }
    }

    // ---- plano pago com prazo na tela de Ativação ----

    private val paidStart = java.time.Instant.parse("2026-03-18T15:00:00Z") // quarta, 18/03/2026 12:00 em SP

    @Test(timeout = 60_000)
    fun `during a paid plan the status always shows the end day and the activation field stays visible`() {
        withTrialRuntime { keys, deviceId, activation ->
            trialNow = paidStart
            val issued = keys.issuer(issuedAt = paidStart).issuePaid(deviceId, 1, null) // vence sábado, 18/04 às 23:59:59 SP
            kotlinx.coroutines.runBlocking {
                activation.initialize()
                assertEquals(ActivationResult.ACTIVATED, activation.activate(issued.token))
            }
            val texts = awaitLoaded(launch())
            assertTrue("Status sempre mostra até quando; textos: $texts", texts.any { it == "Plano pago até sábado, 18/04" })
            assertFalse("Não diz 'Ativado ✓' durante plano com prazo; textos: $texts", texts.any { it.startsWith("Ativado neste aparelho") })
            assertTrue("Campo de colar segue à vista para renovar ou virar permanente; textos: $texts", texts.any { it == "Código de ativação" })
            assertTrue(texts.any { it == "Colar" })
            assertTrue(texts.any { it == "Ativar" })
        }
    }

    @Test(timeout = 60_000)
    fun `when a paid plan ends with the screen open it switches to the ended message without restarting`() {
        withTrialRuntime { keys, deviceId, activation ->
            trialNow = paidStart
            val issued = keys.issuer(issuedAt = paidStart).issuePaid(deviceId, 1, null)
            kotlinx.coroutines.runBlocking {
                activation.initialize()
                assertEquals(ActivationResult.ACTIVATED, activation.activate(issued.token))
            }
            val activity = launch()
            awaitText(activity, "Plano pago até sábado, 18/04")
            trialNow = issued.expiresAt.plusSeconds(5)
            val texts = awaitText(activity, PAID_OVER_STATUS)
            assertTrue(
                "Frase do fim do plano com a data; textos: $texts",
                texts.any {
                    it == "Seu plano terminou em 18/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
                },
            )
            assertTrue("Código do aparelho à vista; textos: $texts", texts.any { it == DeviceCode.format(deviceId) })
            assertTrue("Botão de enviar o código; textos: $texts", texts.any { it == "Enviar pelo WhatsApp" })
            assertTrue("Campo de colar renovação; textos: $texts", texts.any { it == "Código de ativação" })
        }
    }

    @Test(timeout = 60_000)
    fun `pasting valid paid, expired paid, and trial over paid show the exact approved messages`() {
        withTrialRuntime { keys, deviceId, activation ->
            trialNow = paidStart
            kotlinx.coroutines.runBlocking { activation.initialize() }
            val activity = launch()
            awaitLoaded(activity)

            // 1) Código pago vencido: recusado e nada gravado.
            val expiredPaid = keys.paidToken(
                deviceId,
                paidStart.minus(Duration.ofDays(40)),
                paidStart.minus(Duration.ofDays(10)),
            )
            setText(activity, "Código de ativação", expiredPaid)
            click(activity, "Ativar")
            awaitText(activity, "Este código já venceu. Peça um novo para quem te vendeu.")
            assertFalse(activation.view().automationAllowed)
            assertNull(activation.view().plan)

            // 2) Código pago válido (do gerador real): ativa e mostra até quando.
            val issued = keys.issuer(issuedAt = paidStart).issuePaid(deviceId, 1, null)
            setText(activity, "Código de ativação", issued.token)
            click(activity, "Ativar")
            val activeTexts = awaitText(activity, "Pronto! Plano pago ativado até sábado, 18/04.")
            assertTrue(activeTexts.any { it == "Plano pago até sábado, 18/04" })
            assertTrue(activation.view().paidActive)

            // 3) Código de teste por cima de pago: recusado com a frase aprovada.
            val trialCode = keys.trialToken(deviceId, paidStart, paidStart.plus(Duration.ofDays(7)))
            setText(activity, "Código de ativação", trialCode)
            click(activity, "Ativar")
            awaitText(activity, "Este aparelho já tem plano pago; o código de teste não é necessário.")
            assertTrue(activation.view().paidActive)
        }
    }

    @Test(timeout = 30_000)
    fun `editing or pasting directly in the activation field clears previous error feedback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")

        val activity = launch()
        awaitLoaded(activity)

        setText(activity, "Código de ativação", "codigo-invalido")
        click(activity, "Ativar")
        val invalidMessage = activationMessage(ActivationResult.INVALID_CODE)
        awaitText(activity, invalidMessage)

        setText(activity, "Código de ativação", "codigo-invalido")
        assertTrue(
            "repetir o mesmo texto sem alteração deve preservar o erro atual",
            allTexts(activity).any { it == invalidMessage },
        )

        setText(activity, "Código de ativação", "codigo-editado")
        val afterEdit = allTexts(activity)
        assertFalse(
            "editar o campo deve limpar o erro antigo; textos: $afterEdit",
            afterEdit.any { it == invalidMessage },
        )

        click(activity, "Colar")
        val emptyClipboardMessage = "Nada para colar. Copie o código de ativação primeiro."
        awaitText(activity, emptyClipboardMessage)

        setText(activity, "Código de ativação", "codigo-colado-direto")
        val afterDirectPaste = allTexts(activity)
        assertFalse(
            "colar/digitar direto no campo deve limpar erro de área de transferência vazia; textos: $afterDirectPaste",
            afterDirectPaste.any { it == emptyClipboardMessage },
        )
    }

    @Test(timeout = 30_000)
    fun `activation field caps height at five lines and clears focus and hides keyboard on ime done`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")

        var hideCalls = 0
        ActivationPanelTestActivity.keyboardController = object : SoftwareKeyboardController {
            override fun show() = Unit
            override fun hide() {
                hideCalls++
            }
        }

        val activity = launch()
        awaitLoaded(activity)

        val heightThreeLines = editableFieldNode(activity, "Código de ativação").boundsInRoot.height
        setText(activity, "Código de ativação", (1..5).joinToString("\n") { "LINHA-$it" })
        val heightFiveLines = editableFieldNode(activity, "Código de ativação").boundsInRoot.height
        assertTrue(
            "campo com 5 linhas deve crescer acima de minLines=3 (3=$heightThreeLines, 5=$heightFiveLines)",
            heightFiveLines > heightThreeLines,
        )

        setText(activity, "Código de ativação", (1..20).joinToString("\n") { "LINHA-$it" })
        val nodeWithTwentyLines = editableFieldNode(activity, "Código de ativação")
        val heightTwentyLines = nodeWithTwentyLines.boundsInRoot.height
        assertTrue(
            "campo com 20 linhas deve limitar a altura em 5 linhas (5=$heightFiveLines, 20=$heightTwentyLines)",
            heightTwentyLines <= heightFiveLines + 1f,
        )

        assertEquals(
            "campo deve declarar ImeAction.Done",
            ImeAction.Done,
            nodeWithTwentyLines.config.getOrNull(SemanticsProperties.ImeAction),
        )

        check(nodeWithTwentyLines.config[SemanticsActions.RequestFocus].action!!.invoke()) {
            "campo deveria aceitar foco"
        }
        settle()
        assertEquals(
            true,
            editableFieldNode(activity, "Código de ativação").config.getOrNull(SemanticsProperties.Focused),
        )

        val onImeAction = editableFieldNode(activity, "Código de ativação").config[SemanticsActions.OnImeAction].action!!
        assertTrue("ação Done do teclado deve ser tratada", onImeAction.invoke())
        settle()

        assertFalse(
            "ação Done deve tirar o foco do campo para revelar o botão Ativar",
            editableFieldNode(activity, "Código de ativação").config.getOrNull(SemanticsProperties.Focused) == true,
        )
        assertEquals("ação Done deve esconder o teclado", 1, hideCalls)
    }

    @Test(timeout = 60_000)
    fun `polling pauses when activity stops and resumes on start`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clockCalls = java.util.concurrent.atomic.AtomicInteger(0)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            trialNow = trialStart
            val activation = ActivationController(
                MemoryActivationStore(),
                keys.verifier,
                { deviceId },
                MemoryClockStore(),
            ) {
                clockCalls.incrementAndGet()
                trialNow
            }
            ActivationRuntime.setForTest(activation)
            activateTrialNow(keys, deviceId, activation)

            val activity = launch()
            awaitText(activity, "Teste grátis até sábado, 26/12")

            controller!!.pause().stop()
            repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
            val callsWhenStopped = clockCalls.get()

            repeat(25) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
            assertEquals("polling deve pausar quando a tela sai de RESUMED", callsWhenStopped, clockCalls.get())

            trialNow = trialEnd.plusSeconds(5)
            controller!!.start().resume()
            awaitText(activity, TRIAL_OVER_STATUS)
            assertTrue("polling deve retomar quando a tela volta a RESUMED", clockCalls.get() > callsWhenStopped)
        } finally {
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `shareDeviceCode debounces rapid double taps and keeps 2-arg compatibility and failure fallback`() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val startedIntents = mutableListOf<Intent>()
        val recordingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                if (intent != null) startedIntents += intent
            }
        }
        val failingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: Intent?) {
                throw ActivityNotFoundException("no chooser")
            }
        }

        // Chamada de 2 argumentos (contrato de HojeScreen.kt) protege contra duplo-toque rápido.
        resetShareDeviceCodeTapGuardForTest()
        assertTrue(shareDeviceCode(recordingContext, "ABCD-1234"))
        assertTrue(shareDeviceCode(recordingContext, "ABCD-1234"))
        assertEquals("duplo-toque imediato não deve abrir segundo chooser", 1, startedIntents.size)
        assertEquals(Intent.ACTION_CHOOSER, startedIntents[0].action)

        // Relógio controlado: bloqueia abaixo de DOUBLE_TAP_GUARD_MS e libera ao atingir a janela.
        startedIntents.clear()
        val guard = AtomicLong(-1L)
        var now = 1_000L
        assertTrue(shareDeviceCode(recordingContext, "WXYZ-5678", nowMs = { now }, tapGuard = guard))
        assertEquals(1, startedIntents.size)

        now = 1_000L + DOUBLE_TAP_GUARD_MS - 1L
        assertTrue(
            "duplo-toque absorvido deve retornar true para não disparar fallback de erro ou navegação",
            shareDeviceCode(recordingContext, "WXYZ-5678", nowMs = { now }, tapGuard = guard),
        )
        assertEquals(1, startedIntents.size)

        now = 1_000L + DOUBLE_TAP_GUARD_MS
        assertTrue(shareDeviceCode(recordingContext, "WXYZ-5678", nowMs = { now }, tapGuard = guard))
        assertEquals(2, startedIntents.size)

        // Falha real ao abrir chooser retorna false e não trava a tentativa seguinte como falso sucesso.
        val failureGuard = AtomicLong(-1L)
        assertFalse(shareDeviceCode(failingContext, "WXYZ-5678", nowMs = { now }, tapGuard = failureGuard))
        assertFalse(shareDeviceCode(failingContext, "WXYZ-5678", nowMs = { now }, tapGuard = failureGuard))
    }

    @Test(timeout = 30_000)
    fun `action buttons in ActivationPanel meet 48dp minimum touch height`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")

        val activity = launch()
        awaitLoaded(activity)
        setText(activity, "Código de ativação", "TOKEN-DE-TESTE")
        val density = activity.resources.displayMetrics.density

        for (label in listOf("Copiar", "Enviar pelo WhatsApp", "Colar", "Ativar")) {
            val buttonNode = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                    }
            } ?: error("botão '$label' não encontrado; textos: ${allTexts(activity)}")
            val heightDp = buttonNode.size.height / density
            assertTrue(
                "botão '$label' precisa ter altura mínima de 48dp (teve ${heightDp}dp)",
                heightDp >= 47.9f,
            )
        }
    }

    @Test(timeout = 30_000)
    fun `standalone ActivationPanel blocks system back and marks busy progress as polite live region`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-busy-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val validToken = keys.issuer().issue(deviceId)
            val blockingStore = object : ActivationStore {
                @Volatile
                private var stored: String? = null

                override fun read(): String? = stored

                override fun write(value: String) {
                    writeEntered.countDown()
                    check(releaseWrite.await(15, TimeUnit.SECONDS)) { "releaseWrite expirou" }
                    stored = value
                }

                override fun clear() {
                    stored = null
                }
            }
            val activation = ActivationController(
                blockingStore,
                keys.verifier,
                { deviceId },
                MemoryClockStore(),
            )
            ActivationRuntime.setForTest(activation)

            val activity = launch()
            awaitLoaded(activity)
            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")

            assertTrue("ativação deve entrar em store.write", writeEntered.await(10, TimeUnit.SECONDS))
            settle()

            val busyProgress = roots(activity).flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsProperties.ProgressBarRangeInfo) &&
                    node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
            }
            assertNotNull(
                "LinearProgressIndicator durante ativação deve expor LiveRegionMode.Polite",
                busyProgress,
            )

            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertFalse(
                "BackHandler standalone de ActivationPanel deve absorver Voltar enquanto busy=true",
                activity.isFinishing,
            )

            releaseWrite.countDown()
            awaitText(activity, activationMessage(ActivationResult.ACTIVATED))

            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertTrue(
                "Voltar standalone deve encerrar normalmente após concluir a ativação",
                activity.isFinishing,
            )
        } finally {
            releaseWrite.countDown()
            Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, previousScale)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `error feedback uses error color for rejection empty paste and storage errors while success keeps default color`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-feedback-color-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val validToken = keys.issuer().issue(deviceId)
            var writeFails = false
            val store = object : ActivationStore {
                private var stored: String? = null

                override fun read(): String? = stored

                override fun write(value: String) {
                    if (writeFails) throw ActivationStorageException()
                    stored = value
                }

                override fun clear() {
                    stored = null
                }
            }
            val activation = ActivationController(store, keys.verifier, { deviceId }, MemoryClockStore())
            ActivationRuntime.setForTest(activation)

            val activity = launch()
            awaitLoaded(activity)
            val defaultTextColor = textColor(activity, "Código deste aparelho")
            assertNotEquals(
                "controle negativo: botão Copiar não pode usar cor de erro",
                BarberColorScheme.error,
                textColor(activity, "Copiar"),
            )

            click(activity, "Colar")
            val emptyPasteMessage = "Nada para colar. Copie o código de ativação primeiro."
            awaitText(activity, emptyPasteMessage)
            assertEquals(BarberColorScheme.error, textColor(activity, emptyPasteMessage))

            setText(activity, "Código de ativação", "codigo-invalido")
            click(activity, "Ativar")
            val invalidMessage = activationMessage(ActivationResult.INVALID_CODE)
            awaitText(activity, invalidMessage)
            assertEquals(BarberColorScheme.error, textColor(activity, invalidMessage))

            writeFails = true
            setText(activity, "Código de ativação", validToken)
            click(activity, "Ativar")
            val storageMessage = activationMessage(ActivationResult.STORAGE)
            awaitText(activity, storageMessage)
            assertEquals(BarberColorScheme.error, textColor(activity, storageMessage))

            click(activity, "Copiar")
            val copiedMessage = "Código do aparelho copiado."
            awaitText(activity, copiedMessage)
            assertEquals(defaultTextColor, textColor(activity, copiedMessage))
            assertNotEquals(BarberColorScheme.error, textColor(activity, copiedMessage))

            writeFails = false
            click(activity, "Ativar")
            val activatedMessage = activationMessage(ActivationResult.ACTIVATED)
            awaitText(activity, activatedMessage)
            assertEquals(defaultTextColor, textColor(activity, activatedMessage))
            assertNotEquals(BarberColorScheme.error, textColor(activity, activatedMessage))
        } finally {
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 60_000)
    fun `trial and paid success feedback clears when license expires while keeping freshly emitted feedback`() {
        withTrialRuntime { keys, deviceId, activation ->
            kotlinx.coroutines.runBlocking { activation.initialize() }
            val activity = launch()
            awaitLoaded(activity)

            setText(activity, "Código de ativação", keys.trialToken(deviceId, trialStart, trialEnd))
            click(activity, "Ativar")
            val trialSuccess = "Pronto! Teste grátis ativado até sábado, 26/12."
            val afterTrialActivation = awaitText(activity, trialSuccess)
            assertTrue(
                "feedback recém-emitido do teste deve permanecer visível",
                afterTrialActivation.any { it == trialSuccess },
            )
            assertTrue(afterTrialActivation.any { it == "Teste grátis até sábado, 26/12" })

            trialNow = trialEnd.plusSeconds(5)
            val afterTrialExpired = awaitText(activity, TRIAL_OVER_STATUS)
            assertFalse(
                "feedback de sucesso do teste deve sumir quando o teste vence; textos: $afterTrialExpired",
                afterTrialExpired.any { it == trialSuccess },
            )
            assertTrue(afterTrialExpired.any { it == TRIAL_EXPIRED_MESSAGE })

            val issuedPaid = keys.issuer(issuedAt = trialNow).issuePaid(deviceId, 1, null)
            setText(activity, "Código de ativação", issuedPaid.token)
            click(activity, "Ativar")
            val paidSuccess = "Pronto! Plano pago ativado até terça-feira, 26/01."
            val afterPaidActivation = awaitText(activity, paidSuccess)
            assertTrue(
                "feedback recém-emitido do plano pago deve permanecer visível",
                afterPaidActivation.any { it == paidSuccess },
            )
            assertTrue(afterPaidActivation.any { it == "Plano pago até terça-feira, 26/01" })

            trialNow = issuedPaid.expiresAt.plusSeconds(5)
            val afterPaidExpired = awaitText(activity, PAID_OVER_STATUS)
            assertFalse(
                "feedback de sucesso do plano pago deve sumir quando o plano vence; textos: $afterPaidExpired",
                afterPaidExpired.any { it == paidSuccess },
            )
            assertTrue(
                afterPaidExpired.any {
                    it == "Seu plano terminou em 26/01. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
                },
            )
        }
    }

    @Test(timeout = 60_000)
    fun `success feedback clears when zone changes and preserves new feedback on upgrade or error feedback`() {
        withTrialRuntime { keys, deviceId, activation ->
            kotlinx.coroutines.runBlocking { activation.initialize() }
            val activity = launch()
            awaitLoaded(activity)

            setText(activity, "Código de ativação", keys.trialToken(deviceId, trialStart, trialEnd))
            click(activity, "Ativar")
            val trialSuccess = "Pronto! Teste grátis ativado até sábado, 26/12."
            awaitText(activity, trialSuccess)

            val issuedPaid = keys.issuer(issuedAt = trialStart).issuePaid(deviceId, 1, null)
            setText(activity, "Código de ativação", issuedPaid.token)
            click(activity, "Ativar")
            val paidSuccess = "Pronto! Plano pago ativado até terça-feira, 19/01."
            val afterUpgrade = awaitText(activity, paidSuccess)
            assertTrue(
                "upgrade para plano pago na mesma sessão deve preservar o novo feedback de sucesso",
                afterUpgrade.any { it == paidSuccess },
            )
            assertTrue(afterUpgrade.any { it == "Plano pago até terça-feira, 19/01" })

            ActivationPanelTestActivity.zoneState = ZoneOffset.UTC
            val afterZoneToUtc = awaitText(activity, "Plano pago até quarta-feira, 20/01")
            assertFalse(
                "mudar o fuso deve limpar feedback de sucesso com data do fuso anterior; textos: $afterZoneToUtc",
                afterZoneToUtc.any { it == paidSuccess },
            )

            setText(activity, "Código de ativação", "codigo-invalido")
            click(activity, "Ativar")
            val invalidMessage = activationMessage(ActivationResult.INVALID_CODE)
            awaitText(activity, invalidMessage)
            assertEquals(BarberColorScheme.error, textColor(activity, invalidMessage))

            ActivationPanelTestActivity.zoneState = DEFAULT_STORE_ZONE
            val afterZoneBack = awaitText(activity, "Plano pago até terça-feira, 19/01")
            assertTrue(
                "mudar o fuso não deve apagar feedback de erro; textos: $afterZoneBack",
                afterZoneBack.any { it == invalidMessage },
            )
            assertEquals(BarberColorScheme.error, textColor(activity, invalidMessage))
        }
    }
}

