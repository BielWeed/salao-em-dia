package com.barberflow.app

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationAttemptPollResult
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationUiAttemptState
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.launchActivationAttempt
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.ui.DOUBLE_TAP_GUARD_MS
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.app.ui.tryAcquireTapWindow
import com.barberflow.app.update.InstallCallbackEvent
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateCheckState
import com.barberflow.app.update.UpdateCleanup
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateInstaller
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ActUpdateBackHealth0591TestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent {
            BarberTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    content()
                }
            }
        }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ActUpdateBackHealth0591Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val nowMs = 1_800_000_000_000L
    private lateinit var testConfig: UpdateConfiguration
    private lateinit var db: AppDatabase
    private var controller: ActivityController<ActUpdateBackHealth0591TestActivity>? = null

    @Before
    fun setUp() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        ActivationUiAttemptState.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateCleanup.updatesDir(context).deleteRecursively()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        shadowOf(Looper.getMainLooper()).idle()
        ActUpdateBackHealth0591TestActivity.contentProvider = null
        ActivationUiAttemptState.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(context).deleteRecursively()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        db.close()
    }

    private fun sampleUpdate(versionCode: Int = BuildConfig.VERSION_CODE + 1): VerifiedUpdate =
        VerifiedUpdate(
            versionCode = versionCode,
            versionName = "0.5.91",
            downloadUrl = "https://updates.example.test/v$versionCode.apk",
            sha256 = "a".repeat(64),
            expiresAt = nowMs + 86_400_000L,
        )

    private fun launchContent(content: @Composable () -> Unit): ActUpdateBackHealth0591TestActivity {
        ActUpdateBackHealth0591TestActivity.contentProvider = content
        val started = Robolectric.buildActivity(ActUpdateBackHealth0591TestActivity::class.java).setup()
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
        findRoot(activity.window.decorView)?.measureAndLayoutForTest()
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

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun nodes(): List<SemanticsNode> {
        val activity = controller?.get() ?: return emptyList()
        return findRoot(activity.window.decorView)?.semanticsOwner?.rootSemanticsNode?.walk()?.toList().orEmpty()
    }

    private fun texts(): List<String> =
        nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun waitUntil(message: () -> String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message(), condition())
    }

    private fun runAndDrainMain(block: suspend () -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        val job = CoroutineScope(Dispatchers.Default).launch {
            try {
                block()
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        val deadline = System.currentTimeMillis() + 5_000L
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val timedOut = !job.isCompleted
        job.cancel()
        assertFalse("corrotina deve concluir dentro do prazo", timedOut)
        failure.get()?.let { throw it }
    }

    // ---------- 1. ActivationPanel: cancelamento antes de NonCancellable e guarda de duplo-toque ----------

    @Test(timeout = 15_000)
    fun `activation attempt cancelled before dispatch clears attemptId and avoids busy deadlock`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val attemptId = ActivationUiAttemptState.start()
            val runCalls = AtomicInteger(0)
            val job = launchActivationAttempt(
                scope = scope,
                attemptId = attemptId,
                start = CoroutineStart.LAZY,
                runAttempt = {
                    runCalls.incrementAndGet()
                    ActivationResult.ACTIVATED to null
                },
            )
            assertEquals(ActivationAttemptPollResult.InFlight, ActivationUiAttemptState.poll(attemptId))
            job.cancel()
            assertEquals(0, runCalls.get())
            assertEquals(
                "cancelamento antes de entrar em NonCancellable deve limpar attemptId",
                ActivationAttemptPollResult.Missing,
                ActivationUiAttemptState.poll(attemptId),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `activation attempt launched on already cancelled scope clears attemptId immediately`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.cancel()
        val attemptId = ActivationUiAttemptState.start()
        val runCalls = AtomicInteger(0)
        launchActivationAttempt(
            scope = scope,
            attemptId = attemptId,
            runAttempt = {
                runCalls.incrementAndGet()
                ActivationResult.ACTIVATED to null
            },
        )
        assertEquals(0, runCalls.get())
        assertEquals(
            "escopo já cancelado não pode deixar attemptId preso em InFlight",
            ActivationAttemptPollResult.Missing,
            ActivationUiAttemptState.poll(attemptId),
        )
    }

    @Test(timeout = 15_000)
    fun `activation attempt cancelled after entering NonCancellable preserves completed snapshot`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val expectedView = ActivationView(
            initialized = true,
            deviceCode = "ABCD-1234",
            activated = true,
            problem = null,
            plan = ActivationPlan.LIFETIME,
        )
        val completedInline = AtomicBoolean(false)
        try {
            val attemptId = ActivationUiAttemptState.start()
            val job = launchActivationAttempt(
                scope = scope,
                attemptId = attemptId,
                runAttempt = {
                    entered.countDown()
                    release.await()
                    ActivationResult.ACTIVATED to expectedView
                },
                onCompleted = { completedInline.set(true) },
            )
            assertTrue("tentativa deve entrar em NonCancellable", entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            release.complete(Unit)
            runBlocking { job.join() }

            assertFalse("Activity cancelada não deve consumir inline", completedInline.get())
            val polled = ActivationUiAttemptState.poll(attemptId)
            assertTrue("snapshot Completed deve sobreviver para a nova Activity", polled is ActivationAttemptPollResult.Completed)
            val snapshot = (polled as ActivationAttemptPollResult.Completed).snapshot
            assertEquals(ActivationResult.ACTIVATED, snapshot.result)
            assertEquals(expectedView, snapshot.view)
        } finally {
            release.complete(Unit)
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `activation attempt clears attemptId when runAttempt throws an Error before finish`() {
        val caught = AtomicReference<Throwable?>(null)
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error -> caught.set(error) },
        )
        try {
            val attemptId = ActivationUiAttemptState.start()
            val job = launchActivationAttempt(
                scope = scope,
                attemptId = attemptId,
                runAttempt = { throw AssertionError("falha inesperada") },
            )
            runBlocking { job.join() }
            assertTrue(caught.get() is AssertionError)
            assertEquals(
                "Error antes de finish deve limpar attemptId",
                ActivationAttemptPollResult.Missing,
                ActivationUiAttemptState.poll(attemptId),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `tryAcquireTapWindow blocks double taps within window including clock starting at zero`() {
        val guard = AtomicLong(-1L)
        assertTrue("primeiro toque em t=0 deve passar", tryAcquireTapWindow(guard, 0L))
        assertFalse("segundo toque imediato deve ser bloqueado", tryAcquireTapWindow(guard, 0L))
        assertFalse("toque antes de 800ms deve ser bloqueado", tryAcquireTapWindow(guard, DOUBLE_TAP_GUARD_MS - 1L))
        assertTrue("toque após 800ms deve liberar", tryAcquireTapWindow(guard, DOUBLE_TAP_GUARD_MS))
        assertFalse("novo duplo-toque logo após liberar deve ser bloqueado", tryAcquireTapWindow(guard, DOUBLE_TAP_GUARD_MS + 100L))
        assertTrue("retrocesso de relógio deve liberar", tryAcquireTapWindow(guard, 10L))
    }

    // ---------- 2. UpdateRuntime: duplo-toque em AwaitingConfirmation e Permitir atualizações ----------

    @Test(timeout = 15_000)
    fun `double tap on Try again in AwaitingConfirmation does not abandon active session`() {
        var elapsed = 100L
        val abandoned = mutableListOf<Int>()
        val installCalls = AtomicInteger(0)
        UpdateRuntime.elapsedClock = { elapsed }
        UpdateRuntime.sessionAbandoner = { _, sessionId -> abandoned += sessionId }
        UpdateRuntime.apkInstaller = { _, _, _, _, _ ->
            installCalls.incrementAndGet()
            error("não deveria reiniciar instalação no duplo-toque")
        }

        val update = sampleUpdate()
        UpdateRuntime.onResumeInUpdatePanel(context)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 91)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(91, Intent("test.confirm.91"), launchedFromReceiver = true),
        )

        var startActivityCalls = 0
        val concurrentTapFinished = AtomicBoolean(false)
        val probeContext = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                val currentCall = ++startActivityCalls
                if (currentCall == 1) {
                    val selfContext = this
                    val concurrentTap = Thread {
                        // Enquanto confirmationLaunchInFlight == true, o 2º toque deve ser ignorado.
                        UpdateRuntime.onSecondaryAction(selfContext)
                        concurrentTapFinished.set(true)
                    }
                    concurrentTap.start()
                    concurrentTap.join(5_000L)
                    assertFalse(concurrentTap.isAlive)
                }
            }
        }

        UpdateRuntime.onSecondaryAction(probeContext)
        // 2º toque imediato logo após startActivity (ainda dentro do cooldown de 1000ms).
        elapsed += 150L
        UpdateRuntime.onSecondaryAction(probeContext)
        // 3º toque ainda dentro da janela.
        elapsed += UpdateRuntime.CONFIRM_LAUNCH_COOLDOWN_MS - 200L
        UpdateRuntime.onSecondaryAction(probeContext)

        assertEquals(1, startActivityCalls)
        assertTrue(concurrentTapFinished.get())
        assertTrue("sessão ativa não pode ser abandonada por duplo-toque: $abandoned", abandoned.isEmpty())
        assertEquals(0, installCalls.get())
        assertEquals(UpdateCheckState.AwaitingConfirmation(update), UpdateRuntime.state.value)

        // Após vencer a janela de cooldown (1000ms), recuperação manual volta a funcionar.
        UpdateRuntime.canInstallChecker = { false }
        elapsed += 50L
        UpdateRuntime.onSecondaryAction(probeContext)
        assertEquals(listOf(91), abandoned)
        assertEquals(UpdateCheckState.NeedsPermission(update), UpdateRuntime.state.value)
    }

    @Test(timeout = 15_000)
    fun `openPermissionSettingsFromUi blocks concurrent calls and unlocks after returning without permission`() {
        val update = sampleUpdate()
        val openerCalls = AtomicInteger(0)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.setAvailableUpdateForTest(update)
        UpdateRuntime.startUpdate(context, update)
        assertEquals(UpdateCheckState.NeedsPermission(update), UpdateRuntime.state.value)

        UpdateRuntime.permissionSettingsOpener = {
            val call = openerCalls.incrementAndGet()
            if (call == 1) {
                val duplicate = Thread {
                    runBlocking { UpdateRuntime.openPermissionSettingsFromUi(context) }
                }
                duplicate.start()
                duplicate.join(5_000L)
                assertFalse("chamada duplicada não pode ficar presa", duplicate.isAlive)
            }
            true
        }

        runAndDrainMain { UpdateRuntime.openPermissionSettingsFromUi(context) }
        assertEquals("duplo-toque simultâneo deve abrir Ajustes uma única vez", 1, openerCalls.get())

        // Volta de Ajustes ainda sem permitir: não pode ficar travado para sempre.
        UpdateRuntime.onResumeInUpdatePanel(context)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = true),
            UpdateRuntime.state.value,
        )

        runAndDrainMain { UpdateRuntime.openPermissionSettingsFromUi(context) }
        assertEquals("nova tentativa após voltar de Ajustes deve abrir novamente", 2, openerCalls.get())
    }

    // ---------- 3. OperationalApp: duplo-toque no Voltar fecha apenas 1 tela ----------

    @Test
    fun `backTargetFrom pops only one screen on rapid double tap across shell destinations`() {
        val cases = listOf(
            AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)).navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)) to
                Destination.Instalacao,
            AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)).navigate(Destination.Instalacao) to
                Destination.Tab(MainTab.CLIENTES),
            AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)).navigate(Destination.Bateria) to
                Destination.Instalacao,
            AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)).navigate(Destination.RoboGuia) to
                Destination.Instalacao,
        )

        for ((start, expectedAfterFirst) in cases) {
            val expectedScreen = start.destination
            val first = backTargetFrom(start, expectedScreen)
            assertNotNull("primeiro voltar de $expectedScreen deve navegar", first)
            assertEquals(expectedAfterFirst, first!!.destination)
            assertNull(
                "segundo voltar imediato com destino esperado $expectedScreen não pode pular outra tela",
                backTargetFrom(first, expectedScreen),
            )
        }
    }

    @Test
    fun `backTargetFrom rejects stale InstalacaoItem destination`() {
        val current = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO))
        assertNull(backTargetFrom(current, Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        assertEquals(
            Destination.Instalacao,
            backTargetFrom(current, Destination.InstalacaoItem(InstallItem.ATIVACAO))?.destination,
        )
    }

    // ---------- 4. HealthPanel: relê snapshot quando hostBusy transita true -> false ----------

    @Test
    fun `shouldRefreshAfterHostBusy triggers only on true to false transition`() {
        assertFalse(shouldRefreshAfterHostBusy(null, false))
        assertFalse(shouldRefreshAfterHostBusy(null, true))
        assertFalse(shouldRefreshAfterHostBusy(false, false))
        assertFalse(shouldRefreshAfterHostBusy(false, true))
        assertFalse(shouldRefreshAfterHostBusy(true, true))
        assertTrue(shouldRefreshAfterHostBusy(true, false))
    }

    @Test
    fun `health panel rereads snapshot and hides Ja conferi card when hostBusy transitions true to false`() {
        runBlocking {
            db.dao().enqueue(
                OutboxEntity(
                    id = "uncertain-0591",
                    conversationId = "conv-0591",
                    body = "Resposta pendente",
                    deduplicationKey = "reply:0591",
                    state = "UNCERTAIN",
                ),
            )
        }
        val hostBusy = mutableStateOf(true)
        launchContent {
            HealthPanel(db = db, hostBusy = hostBusy.value)
        }

        waitUntil({ "esperava cartão 'Já conferi' na tela; textos: ${texts()}" }) {
            texts().any { it == "Já conferi" } && texts().any { it.contains("1 incerta") }
        }

        runBlocking {
            assertEquals(1, db.dao().acknowledgeUncertainOutbox())
        }
        settle()
        assertTrue("enquanto hostBusy=true o cartão ainda reflete a leitura anterior", texts().any { it == "Já conferi" })

        hostBusy.value = false
        settle()

        waitUntil({ "esperava cartão 'Já conferi' sumir após hostBusy true -> false; textos: ${texts()}" }) {
            texts().none { it == "Já conferi" } && texts().any { it.contains("0 incertas") }
        }
        assertFalse(texts().any { it == "Já conferi" })
        assertTrue(texts().any { it.contains("1 falha") && it.contains("0 incertas") })
    }
}
