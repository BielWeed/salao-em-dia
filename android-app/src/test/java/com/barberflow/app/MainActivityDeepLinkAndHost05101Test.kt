package com.barberflow.app

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.app.update.UpdateRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DeepLinkHost05101TestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class MainActivityDeepLinkAndHost05101Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val originalRebinder = AppStartup.listenerRebinder

    private lateinit var db: AppDatabase
    private var controller: ActivityController<out ComponentActivity>? = null

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        AppStartup.listenerRebinder = { }
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().clear().putBoolean("completed", true).commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        DeepLinkHost05101TestActivity.contentProvider = null
        db.close()
        UpdateRuntime.resetForTest()
        AppStartup.listenerRebinder = originalRebinder
    }

    @Test(timeout = 30_000)
    fun `OperationalApp busy queue navigates to Updates when Tab HOJE arrives before Updates`() {
        seedBookingFixtures()
        val initialInBooking = AppNavigationState()
            .navigate(Destination.Tab(MainTab.AGENDA))
            .navigate(Destination.NovoAgendamento(date = day.toString()))

        var openUpdatesRequest by mutableIntStateOf(0)
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)

        val activity = launchHost {
            OperationalApp(
                db = db,
                initialState = initialInBooking,
                openUpdatesRequest = openUpdatesRequest,
                openTabRequest = openTabRequest,
                openTab = openTab,
            )
        }
        activity.shows("Novo agendamento", "Maria", "10:00", "Confirmar agendamento")
        activity.click("Maria")
        activity.click("10:00")

        val hold = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val lockTimedOut = AtomicBoolean(false)
        val blocker = thread {
            db.runInTransaction {
                holding.countDown()
                if (!hold.await(20, TimeUnit.SECONDS)) {
                    lockTimedOut.set(true)
                }
            }
        }
        try {
            assertTrue(holding.await(10, TimeUnit.SECONDS))
            activity.click("Confirmar agendamento")
            assertTrue(
                "precisa estar ocupado enquanto o banco segura a gravação",
                findCloseButton(activity).config.contains(SemanticsProperties.Disabled),
            )

            // 1º pedido: aba HOJE; 2º pedido: Atualizações. Ao liberar busy, Atualizações precisa vencer.
            openTab = MainTab.HOJE
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle()

            openUpdatesRequest += 1
            Snapshot.sendApplyNotifications()
            settle()

            activity.shows("Novo agendamento", "Confirmar agendamento")
            activity.doesNotShow("PREVISTO NO DIA", "Versão do app")
        } finally {
            hold.countDown()
            blocker.join(10_000)
        }
        assertFalse("a trava do banco não pode vencer sozinha", lockTimedOut.get())

        activity.shows("Atualizações", "Versão do app")
        activity.doesNotShow("PREVISTO NO DIA", "Confirmar agendamento")
    }

    @Test(timeout = 30_000)
    fun `OperationalApp busy queue navigates to CLIENTES when Updates arrives before Tab CLIENTES`() {
        seedBookingFixtures()
        val initialInBooking = AppNavigationState()
            .navigate(Destination.Tab(MainTab.AGENDA))
            .navigate(Destination.NovoAgendamento(date = day.toString()))

        var openUpdatesRequest by mutableIntStateOf(0)
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)

        val activity = launchHost {
            OperationalApp(
                db = db,
                initialState = initialInBooking,
                openUpdatesRequest = openUpdatesRequest,
                openTabRequest = openTabRequest,
                openTab = openTab,
            )
        }
        activity.shows("Novo agendamento", "Maria", "10:00", "Confirmar agendamento")
        activity.click("Maria")
        activity.click("10:00")

        val hold = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val lockTimedOut = AtomicBoolean(false)
        val blocker = thread {
            db.runInTransaction {
                holding.countDown()
                if (!hold.await(20, TimeUnit.SECONDS)) {
                    lockTimedOut.set(true)
                }
            }
        }
        try {
            assertTrue(holding.await(10, TimeUnit.SECONDS))
            activity.click("Confirmar agendamento")
            assertTrue(
                "precisa estar ocupado enquanto o banco segura a gravação",
                findCloseButton(activity).config.contains(SemanticsProperties.Disabled),
            )

            // 1º pedido: Atualizações; 2º pedido: aba CLIENTES. Ao liberar busy, Clientes precisa vencer.
            openUpdatesRequest += 1
            Snapshot.sendApplyNotifications()
            settle()

            openTab = MainTab.CLIENTES
            openTabRequest += 1
            Snapshot.sendApplyNotifications()
            settle()

            activity.shows("Novo agendamento", "Confirmar agendamento")
            activity.doesNotShow("Versão do app", "1 CADASTRADO")
        } finally {
            hold.countDown()
            blocker.join(10_000)
        }
        assertFalse("a trava do banco não pode vencer sozinha", lockTimedOut.get())

        activity.shows("1 CADASTRADO")
        activity.showsUnmerged("Maria")
        activity.doesNotShow("Versão do app", "Confirmar agendamento")
    }

    @Test(timeout = 30_000)
    fun `MainActivity back-to-back onNewIntent preserves arrival order in both directions and across state save`() {
        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val activity = started.get()
        activity.shows("PREVISTO NO DIA")

        // Mesmo quadro (sem recomposição intermediária): Tab(HOJE) seguido de Updates -> Updates vence.
        started.newIntent(MainActivity.openTabIntent(context, MainTab.HOJE))
        started.newIntent(MainActivity.openUpdatesIntent(context))
        settle()
        activity.shows("Atualizações", "Versão do app")
        activity.doesNotShow("PREVISTO NO DIA")

        // Inverso no mesmo quadro: Updates seguido de Tab(CLIENTES) -> Clientes vence.
        started.newIntent(MainActivity.openUpdatesIntent(context))
        started.newIntent(MainActivity.openTabIntent(context, MainTab.CLIENTES))
        settle()
        activity.shows("Nenhum cliente ainda", "Cadastrar à mão")
        activity.doesNotShow("Versão do app")

        // Após salvar e restaurar o estado, a sequência monotônica continua crescendo sem colisão.
        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null

        val recreatedController = Robolectric.buildActivity(MainActivity::class.java).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()
        recreated.shows("Nenhum cliente ainda", "Cadastrar à mão")

        recreatedController.newIntent(MainActivity.openTabIntent(context, MainTab.HOJE))
        recreatedController.newIntent(MainActivity.openActivationIntent(context, source = "seq-after-restore"))
        settle()
        recreated.shows("Ativação", "Código deste aparelho")
        recreated.doesNotShow("PREVISTO NO DIA")
    }

    @Test(timeout = 30_000)
    fun `OpenRequestTrackerState orders same-frame monotonic seqs, independent frames, null tab fallback, and Saver round-trip`() {
        // 1) Mesmo quadro com sequência monotônica da MainActivity: Tab(1) depois Updates(2) -> Updates vence.
        val sameFrameUpdatesWins = OpenRequestTrackerState().observe(
            openUpdatesRequest = 2,
            openActivationRequest = 0,
            openRoboGuiaRequest = 0,
            openBateriaRequest = 0,
            openTabRequest = 1,
        )
        assertEquals(
            Destination.InstalacaoItem(InstallItem.ATUALIZACOES),
            sameFrameUpdatesWins.latestPendingDestination(
                openUpdatesRequest = 2,
                handledOpenUpdatesRequest = 0,
                openActivationRequest = 0,
                handledOpenActivationRequest = 0,
                openRoboGuiaRequest = 0,
                handledOpenRoboGuiaRequest = 0,
                openBateriaRequest = 0,
                handledOpenBateriaRequest = 0,
                openTabRequest = 1,
                handledOpenTabRequest = 0,
                openTab = MainTab.HOJE,
            ),
        )

        // 2) Contadores independentes (valor 1 nos dois) observados em quadros separados: o último observado vence.
        val afterTab = OpenRequestTrackerState().observe(0, 0, 0, 0, 1)
        val afterBateria = afterTab.observe(0, 0, 0, 1, 1)
        assertEquals(
            Destination.Bateria,
            afterBateria.latestPendingDestination(
                openUpdatesRequest = 0,
                handledOpenUpdatesRequest = 0,
                openActivationRequest = 0,
                handledOpenActivationRequest = 0,
                openRoboGuiaRequest = 0,
                handledOpenRoboGuiaRequest = 0,
                openBateriaRequest = 1,
                handledOpenBateriaRequest = 0,
                openTabRequest = 1,
                handledOpenTabRequest = 0,
                openTab = MainTab.HOJE,
            ),
        )

        // 3) Tab posterior com openTab == null não apaga destino válido pendente anterior.
        val afterUpdatesThenNullTab = OpenRequestTrackerState()
            .observe(1, 0, 0, 0, 0)
            .observe(1, 0, 0, 0, 2)
        assertEquals(
            Destination.InstalacaoItem(InstallItem.ATUALIZACOES),
            afterUpdatesThenNullTab.latestPendingDestination(
                openUpdatesRequest = 1,
                handledOpenUpdatesRequest = 0,
                openActivationRequest = 0,
                handledOpenActivationRequest = 0,
                openRoboGuiaRequest = 0,
                handledOpenRoboGuiaRequest = 0,
                openBateriaRequest = 0,
                handledOpenBateriaRequest = 0,
                openTabRequest = 2,
                handledOpenTabRequest = 0,
                openTab = null,
            ),
        )

        // 4) Sem pedido pendente ou apenas aba nula pendente -> retorna null.
        assertNull(
            OpenRequestTrackerState().observe(0, 0, 0, 0, 1).latestPendingDestination(
                openUpdatesRequest = 0,
                handledOpenUpdatesRequest = 0,
                openActivationRequest = 0,
                handledOpenActivationRequest = 0,
                openRoboGuiaRequest = 0,
                handledOpenRoboGuiaRequest = 0,
                openBateriaRequest = 0,
                handledOpenBateriaRequest = 0,
                openTabRequest = 1,
                handledOpenTabRequest = 0,
                openTab = null,
            ),
        )

        // 5) Round-trip do Saver e decodificação defensiva contra vetor inválido.
        val restored = OpenRequestTrackerState.decode(afterUpdatesThenNullTab.encode())
        assertEquals(afterUpdatesThenNullTab, restored)
        assertEquals(OpenRequestTrackerState(), OpenRequestTrackerState.decode(null))
        assertEquals(OpenRequestTrackerState(), OpenRequestTrackerState.decode(intArrayOf(1, 2, 3)))
    }

    @Test(timeout = 30_000)
    fun `purgeStaleExportTempFiles deletes stale past and far-future temps while preserving recent files within 5 min`() {
        val tempRoot = File(context.cacheDir, "purge-clock-05101-${System.nanoTime()}").apply { mkdirs() }
        // Arredondado ao segundo para evitar truncamento de mtime em sistemas de arquivos com granularidade de 1s.
        val nowMs = (System.currentTimeMillis() / 1_000L) * 1_000L

        val stalePast = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val boundaryPast = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val recentPast = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val recentNow = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val recentFuture = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val boundaryFuture = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val farFuture = File.createTempFile("barber-flow-export-", ".json.tmp", tempRoot)
        val unrelatedFuture = File(tempRoot, "other-export-${System.nanoTime()}.json.tmp")
        val futureDir = File(tempRoot, "barber-flow-export-dir-${System.nanoTime()}.json.tmp")

        try {
            listOf(stalePast, boundaryPast, recentPast, recentNow, recentFuture, boundaryFuture, farFuture, unrelatedFuture)
                .forEach { it.writeText("""{"tmp":true}""", Charsets.UTF_8) }
            assertTrue(futureDir.mkdir())

            assertTrue(stalePast.setLastModified(nowMs - EXPORT_TEMP_MAX_AGE_MS - 60_000L))
            assertTrue(boundaryPast.setLastModified(nowMs - EXPORT_TEMP_MAX_AGE_MS))
            assertTrue(recentPast.setLastModified(nowMs - 2 * 60_000L))
            assertTrue(recentNow.setLastModified(nowMs))
            assertTrue(recentFuture.setLastModified(nowMs + 2 * 60_000L))
            assertTrue(boundaryFuture.setLastModified(nowMs + FUTURE_EXPORT_TEMP_TOLERANCE_MS))
            assertTrue(farFuture.setLastModified(nowMs + FUTURE_EXPORT_TEMP_TOLERANCE_MS + 60_000L))
            assertTrue(unrelatedFuture.setLastModified(nowMs + 3 * FUTURE_EXPORT_TEMP_TOLERANCE_MS))
            assertTrue(futureDir.setLastModified(nowMs + 3 * FUTURE_EXPORT_TEMP_TOLERANCE_MS))

            purgeStaleExportTempFiles(tempRoot, nowMs = nowMs)

            assertFalse("temporário velho (> 1h) deve ser removido", stalePast.exists())
            assertFalse("temporário gravado muito no futuro (> +5 min após recuo de relógio) deve ser removido", farFuture.exists())
            assertTrue("temporário no limite exato de 1h no passado deve ser preservado", boundaryPast.exists())
            assertTrue("temporário recente (-2 min) deve ser preservado", recentPast.exists())
            assertTrue("temporário no instante atual deve ser preservado", recentNow.exists())
            assertTrue("temporário recente (+2 min dentro da tolerância de 5 min) deve ser preservado", recentFuture.exists())
            assertTrue("temporário no limite exato de +5 min deve ser preservado", boundaryFuture.exists())
            assertTrue("arquivo com outro prefixo no futuro não pode ser apagado", unrelatedFuture.exists())
            assertTrue("diretório com mesmo padrão no futuro não pode ser apagado", futureDir.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `distinctSafeDatabaseFlow suppresses identical consecutive emissions and preserves real changes and error contracts`() = runBlocking {
        val cut = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val beard = ServiceEntity("s2", "Barba", 20, 2_500L, active = true)

        // 1) Listas consecutivas estruturalmente iguais (instâncias distintas) emitem apenas uma vez.
        val emittedLists = distinctSafeDatabaseFlow(
            create = {
                flow {
                    emit(listOf(cut))
                    emit(listOf(cut.copy()))
                    emit(listOf(cut, beard))
                    emit(listOf(cut.copy(), beard.copy()))
                    emit(listOf(cut))
                }
            },
        ).toList()
        assertEquals(
            listOf(listOf(cut), listOf(cut, beard), listOf(cut)),
            emittedLists,
        )

        // 2) Flow anulável (como settings): primeiro null passa, nulls duplicados somem, duplicata de entidade some.
        val settingsA = BotSettingsEntity(singleton = 1, paused = false, timezone = "America/Sao_Paulo")
        val settingsB = BotSettingsEntity(singleton = 1, paused = true, timezone = "America/Manaus")
        val emittedSettings = distinctSafeDatabaseFlow<BotSettingsEntity?>(
            create = {
                flow {
                    emit(null)
                    emit(null)
                    emit(settingsA)
                    emit(settingsA.copy())
                    emit(settingsB)
                    emit(null)
                    emit(null)
                }
            },
        ).toList()
        assertEquals(
            listOf(null, settingsA, settingsB, null),
            emittedSettings,
        )

        // 3) Exceção de leitura continua chamando onFailure; CancellationException continua sendo relançada.
        val failures = AtomicInteger(0)
        val afterError = distinctSafeDatabaseFlow<List<ServiceEntity>>(
            create = {
                flow {
                    emit(listOf(cut))
                    throw IllegalStateException("forced read failure")
                }
            },
            onFailure = { failures.incrementAndGet() },
        ).toList()
        assertEquals(listOf(listOf(cut)), afterError)
        assertEquals(1, failures.get())

        var cancellationRethrown = false
        try {
            distinctSafeDatabaseFlow<List<ServiceEntity>>(
                create = { flow { throw CancellationException("cancelled") } },
                onFailure = { failures.incrementAndGet() },
            ).toList()
        } catch (_: CancellationException) {
            cancellationRethrown = true
        }
        assertTrue("distinctSafeDatabaseFlow deve relançar CancellationException", cancellationRethrown)
        assertEquals("CancellationException não pode acionar onFailure", 1, failures.get())
    }

    @Test(timeout = 30_000)
    fun `OperationalApp tolerates consecutive identical root flow emissions and reflects subsequent changes`() {
        val servicesFlow = MutableSharedFlow<List<ServiceEntity>>(replay = 1, extraBufferCapacity = 4)
        val settingsFlow = MutableSharedFlow<BotSettingsEntity?>(replay = 1, extraBufferCapacity = 4)
        val cut = ServiceEntity("s1", "Corte Clássico", 30, 3_500L, active = true)
        val beard = ServiceEntity("s2", "Barba Navalhada", 20, 2_500L, active = true)
        assertTrue(servicesFlow.tryEmit(listOf(cut)))
        assertTrue(settingsFlow.tryEmit(null))

        val initialConsumedCount = AtomicInteger(0)
        val flows = OperationalDataFlows(
            services = { servicesFlow },
            professionals = { flowOf(emptyList()) },
            clients = { flowOf(emptyList()) },
            appointments = { flowOf(emptyList()) },
            workingHours = { flowOf(emptyList()) },
            timeBlocks = { flowOf(emptyList()) },
            messagingBindings = { flowOf(emptyList()) },
            settings = { settingsFlow },
            professionalServices = { flowOf(emptyList()) },
            conversations = { flowOf(emptyList()) },
        )

        val activity = launchHost {
            OperationalApp(
                db = db,
                initialState = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                dataFlows = flows,
                onInitialStateConsumed = { initialConsumedCount.incrementAndGet() },
            )
        }
        activity.shows("Corte Clássico")
        assertEquals(1, initialConsumedCount.get())

        // Emissões duplicadas consecutivas em services e settings não quebram o estado nem reconsomem initialState.
        assertTrue(servicesFlow.tryEmit(listOf(cut.copy())))
        assertTrue(settingsFlow.tryEmit(null))
        settle()
        activity.shows("Corte Clássico")
        assertEquals(1, initialConsumedCount.get())

        // Mudança real continua sendo propagada normalmente.
        val updatedSettings = BotSettingsEntity(singleton = 1, paused = false, timezone = "America/Sao_Paulo")
        assertTrue(settingsFlow.tryEmit(updatedSettings))
        assertTrue(settingsFlow.tryEmit(updatedSettings.copy()))
        assertTrue(servicesFlow.tryEmit(listOf(cut, beard)))
        settle()
        activity.shows("Corte Clássico", "Barba Navalhada")
    }

    private fun seedBookingFixtures() {
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
        }
    }

    private fun launchHost(content: @Composable () -> Unit): DeepLinkHost05101TestActivity {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        DeepLinkHost05101TestActivity.contentProvider = content
        val started = Robolectric.buildActivity(DeepLinkHost05101TestActivity::class.java).setup()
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
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ComponentActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: ComponentActivity): List<String> =
        unmergedRoots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun ComponentActivity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ComponentActivity.showsUnmerged(vararg expected: String) {
        var on = unmergedRoots(this).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = unmergedRoots(this).flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        }
        for (text in expected) {
            assertTrue("esperava '$text' na árvore sem mesclar; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ComponentActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun ComponentActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun findCloseButton(activity: ComponentActivity): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Fechar")
                }
        } ?: error("nenhum botão 'Fechar' encontrado na tela; tem: ${texts(activity)}")
}
