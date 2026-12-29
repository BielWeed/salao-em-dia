package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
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
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.APPOINTMENT_TIME_CHANGED_MESSAGE
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RemarcarSheetBusyTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/**
 * Testes em Robolectric/Compose para H2:
 * RemarcarSheet não pode ser fechada (voltar, dismiss da folha ou botão "Fechar") enquanto `host.busy` está ativo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class RemarcarSheetBusyDismissTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()

    private lateinit var db: AppDatabase
    private var controller: ActivityController<RemarcarSheetBusyTestActivity>? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean("completed", true).commit()
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        RemarcarSheetBusyTestActivity.contentProvider = null
        db.close()
        confereTrava()
    }

    private class QueryGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class ApptSelectDb(context: Context) {
        private val activeGate = AtomicReference<QueryGate?>()
        private val allReleases = ConcurrentLinkedQueue<CountDownLatch>()
        val selectCount = AtomicInteger(0)
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    val normalized = sql.trimStart()
                    if (normalized.startsWith("SELECT", ignoreCase = true) &&
                        normalized.contains("FROM appointments WHERE id", ignoreCase = true)
                    ) {
                        selectCount.incrementAndGet()
                        val gate = if (Looper.myLooper() != Looper.getMainLooper()) {
                            activeGate.get()
                        } else {
                            null
                        }
                        if (gate != null && activeGate.compareAndSet(gate, null)) {
                            gate.entered.countDown()
                            gate.release.segura()
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
            .also { it.openHelper.writableDatabase }

        fun armSelectGate(): QueryGate = QueryGate().also {
            allReleases.add(it.release)
            activeGate.set(it)
        }

        fun release(gate: QueryGate) {
            activeGate.compareAndSet(gate, null)
            gate.release.countDown()
        }

        fun releaseAll() {
            activeGate.getAndSet(null)?.release?.countDown()
            allReleases.forEach { it.countDown() }
            allReleases.clear()
        }
    }

    private fun sampleData(status: String): Pair<AppData, AppointmentEntity> {
        val client = ClientEntity("c1", "Maria", "34991234567")
        val professional = ProfessionalEntity("p1", "Rafael")
        val service = ServiceEntity("s1", "Corte", 30, 5_000L)
        val workingHours = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
        val appointment = AppointmentEntity("a1", client.id, professional.id, service.id, start12, start12 + 1_800_000L, status)
        val data = AppData(
            services = listOf(service),
            professionals = listOf(professional),
            clients = listOf(client),
            appointments = listOf(appointment),
            workingHours = listOf(workingHours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        return data to appointment
    }

    private fun launch(content: @Composable () -> Unit): RemarcarSheetBusyTestActivity {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        RemarcarSheetBusyTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(RemarcarSheetBusyTestActivity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun recreateActivity(): RemarcarSheetBusyTestActivity {
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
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
    private fun roots(activity: RemarcarSheetBusyTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: RemarcarSheetBusyTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun descriptions(activity: RemarcarSheetBusyTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

    private fun RemarcarSheetBusyTestActivity.showsInDescription(vararg expected: String) {
        var on = descriptions(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = descriptions(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' nas descrições da tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun RemarcarSheetBusyTestActivity.clickByDescriptionContaining(expected: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { expected in it }
        } ?: error("nenhum botão com descrição contendo '$expected' na tela; tem: ${descriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$expected' recusou o toque" }
        settle()
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedTexts(activity: RemarcarSheetBusyTestActivity): List<String> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    }

    private fun RemarcarSheetBusyTestActivity.shows(vararg expected: String) {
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

    /** O texto aparece uma vez só, e dentro da janela da frente (a folha): atrás dela ninguém o vê. */
    private fun RemarcarSheetBusyTestActivity.mostraSoNaFolha(texto: String) {
        shows(texto)
        settle()
        val porJanela = roots(this).map { raiz ->
            raiz.walk().count { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto } }
        }
        assertTrue("a folha precisa estar aberta", porJanela.size > 1)
        assertEquals("'$texto' só na folha, uma vez; por janela, de trás para a frente: $porJanela", 1, porJanela.last())
        assertEquals("'$texto' não pode estar atrás da folha; por janela: $porJanela", 1, porJanela.sum())
    }

    private fun RemarcarSheetBusyTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun RemarcarSheetBusyTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    /** A folha que desliza para fora (o defeito) muda este número, mesmo com o texto ainda montado. */
    private fun RemarcarSheetBusyTestActivity.topOf(label: String): Float =
        roots(this).asReversed().flatMap { it.walk().toList() }
            .first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label } }
            .boundsInWindow.top

    private fun RemarcarSheetBusyTestActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun findClickableByDescription(activity: RemarcarSheetBusyTestActivity, description: String): SemanticsNode {
        fun SemanticsNode.isMatch() = config.contains(SemanticsActions.OnClick) &&
            walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        return roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.isMatch() && node.walk().none { it !== node && it.isMatch() }
        } ?: error("nenhum botão com descrição '$description' na tela; tem: ${texts(activity)}")
    }

    private fun RemarcarSheetBusyTestActivity.findSearchField(): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            // Sem exigir SetText: durante a gravação o campo fica desabilitado e perde essa ação.
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; tem: ${texts(this)}")

    private fun RemarcarSheetBusyTestActivity.setSearchQuery(value: String) {
        val ok = findSearchField().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo de busca recusou '$value'" }
        settle()
    }

    @Test(timeout = 30_000)
    fun `H2 RemarcarSheet ignores back and sheet dismiss while busy and closes when idle`() {
        val (data, appointment) = sampleData(status = "CONFIRMED")
        var busy by mutableStateOf(true)
        var open by mutableStateOf(true)
        var dismissCount = 0

        val activity = launch {
            if (open) {
                RemarcarSheet(
                    db = db,
                    data = data,
                    host = ScreenHost(
                        busy = busy,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    appointmentId = appointment.id,
                    onDismiss = {
                        dismissCount += 1
                        open = false
                    },
                    appointmentsLoaded = true,
                )
            }
        }

        activity.shows("Confirmado", "Maria", "Remarcar horário")
        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", sheetDialog)

        // Voltar e dismiss da folha não podem fechar enquanto busy = true.
        repeat(5) { settle() }
        val topBeforeBack = activity.topOf("Confirmado")
        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        assertEquals("a folha não pode deslizar para fora no voltar enquanto salva", topBeforeBack, activity.topOf("Confirmado"), 1f)
        assertEquals("voltar não pode fechar RemarcarSheet enquanto busy = true", 0, dismissCount)
        assertTrue(open)
        activity.shows("Confirmado", "Maria")

        roots(activity).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertEquals("dismiss da folha não pode fechar RemarcarSheet enquanto busy = true", 0, dismissCount)
        assertTrue(open)
        activity.shows("Confirmado", "Maria")

        // Ao terminar o salvamento (busy = false), voltar volta a fechar a folha normalmente.
        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        val activeDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet ainda aberto ao liberar busy", activeDialog)
        activeDialog!!.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve chamar onDismiss quando busy = false") { dismissCount == 1 && !open }
        activity.doesNotShow("Confirmado", "Remarcar horário")
    }

    @Test(timeout = 30_000)
    fun `H2 RemarcarSheet disables Fechar button for cancelled appointment while busy`() {
        val (data, appointment) = sampleData(status = "CANCELLED")
        var busy by mutableStateOf(true)
        var open by mutableStateOf(true)
        var dismissCount = 0

        val activity = launch {
            if (open) {
                RemarcarSheet(
                    db = db,
                    data = data,
                    host = ScreenHost(
                        busy = busy,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    appointmentId = appointment.id,
                    onDismiss = {
                        dismissCount += 1
                        open = false
                    },
                    appointmentsLoaded = true,
                )
            }
        }

        activity.shows("Cancelado", "Maria", "Fechar")
        assertTrue("botão Fechar precisa ficar desabilitado enquanto busy = true", activity.isDisabled("Fechar"))

        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", sheetDialog)
        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, dismissCount)
        assertTrue(open)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("botão Fechar precisa habilitar quando busy = false", activity.isDisabled("Fechar"))
        activity.click("Fechar")
        assertEquals(1, dismissCount)
        assertFalse(open)
        activity.doesNotShow("Fechar")
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet displays snapshotted appointment price instead of repriced service and falls back when zero`() {
        val client = ClientEntity("c1", "Maria", "34991234567")
        val professional = ProfessionalEntity("p1", "Rafael")
        val repricedService = ServiceEntity("s1", "Corte", 30, 5_000L)
        val workingHours = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
        val snapshotted = AppointmentEntity("a-snap", client.id, professional.id, repricedService.id, start12, start12 + 1_800_000L, "CONFIRMED", priceCents = 3_500L)
        val legacyZero = AppointmentEntity("a-zero", client.id, professional.id, repricedService.id, start12 + 3_600_000L, start12 + 5_400_000L, "CONFIRMED", priceCents = 0L)
        val data = AppData(
            services = listOf(repricedService),
            professionals = listOf(professional),
            clients = listOf(client),
            appointments = listOf(snapshotted, legacyZero),
            workingHours = listOf(workingHours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        var currentId by mutableStateOf(snapshotted.id)

        val activity = launch {
            RemarcarSheet(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = false,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                appointmentId = currentId,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        activity.shows("Corte · Rafael · R$ 35")
        assertTrue("não deveria mostrar o preço novo R$ 50 para agendamento guardado em R$ 35", texts(activity).none { it.contains("R$ 50") })

        currentId = legacyZero.id
        Snapshot.sendApplyNotifications()
        settle()
        activity.shows("Corte · Rafael · R$ 50")
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet shows R$ 0 for deleted service with frozen zero price and explains missing client`() {
        val professional = ProfessionalEntity("p1", "Rafael")
        val workingHours = WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
        val orphanFrozenZero = AppointmentEntity(
            "a-orphan-zero",
            "missing-client",
            professional.id,
            "missing-service",
            start12,
            start12 + 1_800_000L,
            "CONFIRMED",
            priceCents = 0L,
            priceFrozen = true,
        )
        val activeService = ServiceEntity("s1", "Corte", 30, 3_500L)
        val missingClientOnly = AppointmentEntity(
            "a-missing-client",
            "missing-client",
            professional.id,
            activeService.id,
            start12 + 3_600_000L,
            start12 + 5_400_000L,
            "CONFIRMED",
            priceCents = 3_500L,
            priceFrozen = true,
        )
        val data = AppData(
            services = listOf(activeService),
            professionals = listOf(professional),
            clients = emptyList(),
            appointments = listOf(orphanFrozenZero, missingClientOnly),
            workingHours = listOf(workingHours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        var currentId by mutableStateOf(orphanFrozenZero.id)

        val activity = launch {
            RemarcarSheet(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = false,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                appointmentId = currentId,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        activity.shows("R$ 0")
        activity.shows("Serviço, profissional ou cliente indisponível — não é possível remarcar.")

        currentId = missingClientOnly.id
        Snapshot.sendApplyNotifications()
        settle()
        activity.shows("Cliente não encontrado — não é possível remarcar.")
        activity.doesNotShow("Serviço ou profissional inativo — não é possível remarcar.")
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet back button returns to summary from Remarcar and Trocar cliente and stays blocked while busy`() {
        val (baseData, appointment) = sampleData(status = "CONFIRMED")
        val data = baseData.copy(
            clients = baseData.clients + ClientEntity("c2", "João", "34998887777"),
        )
        var busy by mutableStateOf(false)
        var open by mutableStateOf(true)
        var dismissCount = 0

        val activity = launch {
            if (open) {
                RemarcarSheet(
                    db = db,
                    data = data,
                    host = ScreenHost(
                        busy = busy,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    appointmentId = appointment.id,
                    onDismiss = {
                        dismissCount += 1
                        open = false
                    },
                    appointmentsLoaded = true,
                )
            }
        }

        val pressSheetBack = {
            val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
            assertNotNull("esperava ModalBottomSheet aberto", dialog)
            dialog!!.onBackPressedDispatcher.onBackPressed()
            repeat(5) { settle() }
        }

        // 1) Em "Remarcar horário": voltar fica bloqueado enquanto grava, e quando livre volta ao resumo sem fechar a folha.
        activity.shows("Confirmado", "Remarcar horário", "Trocar cliente")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário")

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        pressSheetBack()
        assertEquals("voltar não pode fechar enquanto grava em Remarcar", 0, dismissCount)
        assertTrue(open)
        activity.shows("Confirmar novo horário")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        pressSheetBack()
        assertEquals("voltar de Remarcar deve retornar ao resumo sem fechar a folha", 0, dismissCount)
        assertTrue(open)
        activity.shows("Confirmado", "Remarcar horário", "Trocar cliente", "Cancelar agendamento")
        activity.doesNotShow("Confirmar novo horário")

        // 2) Em "Trocar cliente": voltar fica bloqueado enquanto grava, e quando livre volta ao resumo sem fechar a folha.
        activity.click("Trocar cliente")
        activity.shows("ESCOLHA O CLIENTE", "João")

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        pressSheetBack()
        assertEquals("voltar não pode fechar enquanto grava em Trocar cliente", 0, dismissCount)
        assertTrue(open)
        activity.shows("ESCOLHA O CLIENTE", "João")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        pressSheetBack()
        assertEquals("voltar de Trocar cliente deve retornar ao resumo sem fechar a folha", 0, dismissCount)
        assertTrue(open)
        activity.shows("Confirmado", "Remarcar horário", "Trocar cliente", "Cancelar agendamento")
        activity.doesNotShow("ESCOLHA O CLIENTE")

        // 3) No resumo, voltar fecha a folha normalmente.
        pressSheetBack()
        awaitCondition("no resumo, voltar deve fechar a folha") { dismissCount == 1 && !open }
    }

    @Test(timeout = 30_000)
    fun `TrocarCliente disables Limpar busca while busy`() {
        val (baseData, appointment) = sampleData(status = "CONFIRMED")
        val manyClients = baseData.clients + (2..9).map { index ->
            ClientEntity("c$index", "Cliente $index", "3499000000$index")
        }
        val data = baseData.copy(clients = manyClients)
        var busy by mutableStateOf(false)

        val activity = launch {
            RemarcarSheet(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                appointmentId = appointment.id,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        activity.shows("Trocar cliente")
        activity.click("Trocar cliente")
        activity.shows("Maria")
        assertTrue("dica 'Buscar por nome' precisa aparecer na árvore sem mesclar", "Buscar por nome" in unmergedTexts(activity))
        activity.setSearchQuery("Mar")
        assertFalse("Limpar busca começa habilitado", findClickableByDescription(activity, "Limpar busca").config.contains(SemanticsProperties.Disabled))

        busy = true
        Snapshot.sendApplyNotifications()
        settle()
        val disabledClear = findClickableByDescription(activity, "Limpar busca")
        assertTrue("Limpar busca precisa ficar desabilitado enquanto busy = true", disabledClear.config.contains(SemanticsProperties.Disabled))
        disabledClear.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        assertEquals("Mar", activity.findSearchField().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertTrue("a busca precisa ficar desabilitada enquanto busy = true", activity.findSearchField().config.contains(SemanticsProperties.Disabled))

        busy = false
        Snapshot.sendApplyNotifications()
        settle()
        val enabledClear = findClickableByDescription(activity, "Limpar busca")
        assertFalse("Limpar busca precisa reabilitar quando busy = false", enabledClear.config.contains(SemanticsProperties.Disabled))
        check(enabledClear.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        assertEquals("", activity.findSearchField().config.getOrNull(SemanticsProperties.EditableText)?.text)
    }

    @Test(timeout = 30_000)
    fun `rotating while rescheduling keeps Confirmar novo horario disabled and finishes without time changed error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gated = ApptSelectDb(context)
        val dbLocal = gated.db
        try {
            val start10 = LocalDateTime.of(day, LocalTime.of(10, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val start14 = LocalDateTime.of(day, LocalTime.of(14, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val duration = 1_800_000L
            val client = ClientEntity("c1", "Sérgio Lemos", "11900001111")
            val pro = ProfessionalEntity("p1", "Caio")
            val service = ServiceEntity("s1", "Degradê", 30, 5_000L)
            val wh = WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val initialAppt = AppointmentEntity(
                "a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED",
            )
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(wh)
                dbLocal.dao().insertAppointment(initialAppt)
            }
            // onStart entrega o retrato atual durante o lock em memória
            // e depois segue recebendo o Flow real do Room.
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = {
                    dbLocal.dao().appointments().onStart { emit(listOf(initialAppt)) }
                },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
            val activity = launch {
                OperationalApp(db = dbLocal, initialState = initialInAgenda, dataFlows = flows)
            }
            activity.showsInDescription("Sérgio Lemos")
            activity.clickByDescriptionContaining("Sérgio Lemos")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "10:00", "11:00")
            activity.click("10:00")

            val rotated: RemarcarSheetBusyTestActivity
            val gate = gated.armSelectGate()
            try {
                activity.click("Confirmar novo horário")
                assertTrue(
                    "esperava a remarcação consultar o agendamento",
                    gate.entered.await(10, TimeUnit.SECONDS),
                )
                rotated = recreateActivity()
                rotated.shows("Confirmar novo horário", "11:00")
                assertTrue(
                    "Confirmar novo horário precisa continuar desabilitado no giro enquanto grava",
                    rotated.isDisabled("Confirmar novo horário"),
                )
                assertTrue(
                    "outro horário precisa ficar desabilitado após giro enquanto grava",
                    rotated.isDisabled("11:00"),
                )
                // Mesmo tentando escolher outro horário, confirmar de novo ou voltar,
                // a folha ignora enquanto grava.
                rotated.click("11:00")
                rotated.click("Confirmar novo horário")
                val sheetDialog = ShadowDialog.getShownDialogs()
                    .lastOrNull { it.isShowing } as? ComponentDialog
                assertNotNull("esperava ModalBottomSheet aberto após giro", sheetDialog)
                sheetDialog!!.onBackPressedDispatcher.onBackPressed()
                settle()
                rotated.shows("Confirmar novo horário")
            } finally {
                gated.release(gate)
            }

            assertEquals(
                "o horário original da remarcação (10:00) deve prevalecer",
                start10,
                awaitDb({ dbLocal.dao().appointment("a1")?.startsAtEpochMs }, { it == start10 }),
            )
            awaitCondition("folha de remarcar precisa fechar quando a gravação conclui") {
                texts(rotated).none { it == "Confirmar novo horário" || it == "Remarcar horário" }
            }
            rotated.doesNotShow(
                "O cliente mudou este horário agora há pouco. Confira antes de alterar.",
            )
            rotated.shows("10:00")
            rotated.showsInDescription("Sérgio Lemos")
        } finally {
            gated.releaseAll()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while reschedule or cancel fails shows error and disarms saving markers`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gated = ApptSelectDb(context)
        val dbLocal = gated.db
        try {
            val start11 = LocalDateTime.of(day, LocalTime.of(11, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val start14 = LocalDateTime.of(day, LocalTime.of(14, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val start15 = LocalDateTime.of(day, LocalTime.of(15, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val duration = 1_800_000L
            val expectedError = "Não foi possível salvar. Seus dados anteriores foram preservados."
            val client1 = ClientEntity("c1", "Vagner Couto", "11911112222")
            val client2 = ClientEntity("c2", "Osvaldo Melo", "11933334444")
            val pro = ProfessionalEntity("p1", "Natan")
            val service = ServiceEntity("s1", "Navalhado", 30, 5_000L)
            val wh = WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val appt1 = AppointmentEntity(
                "a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED",
            )
            val appt2 = AppointmentEntity(
                "a2", "c2", "p1", "s1", start15, start15 + duration, "CONFIRMED",
            )
            runBlocking {
                dbLocal.dao().saveClient(client1)
                dbLocal.dao().saveClient(client2)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(wh)
                dbLocal.dao().insertAppointment(appt1)
                dbLocal.dao().insertAppointment(appt2)
            }
            fun flowsWithSnapshot(snapshot: List<AppointmentEntity>) = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client1, client2)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(snapshot) } },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
            val sqlDb = dbLocal.openHelper.writableDatabase
            val triggerSql = "CREATE TRIGGER fail_appt_update_rotate BEFORE UPDATE ON " +
                "appointments BEGIN SELECT RAISE(ABORT, 'forced'); END"
            try {
                // 1) Remarcar falha durante o giro: mostra erro na tela nova
                // e solta savingRescheduleStartEpochMs.
                sqlDb.execSQL(triggerSql)
                val rescheduleFlows = flowsWithSnapshot(listOf(appt1, appt2))
                val rescheduleActivity = launch {
                    OperationalApp(
                        db = dbLocal,
                        initialState = initialInAgenda,
                        dataFlows = rescheduleFlows,
                    )
                }
                rescheduleActivity.showsInDescription("Vagner Couto")
                rescheduleActivity.clickByDescriptionContaining("Vagner Couto")
                rescheduleActivity.click("Remarcar horário")
                rescheduleActivity.shows("Confirmar novo horário", "11:00")
                rescheduleActivity.click("11:00")

                val rotatedReschedule: RemarcarSheetBusyTestActivity
                val rescheduleGate = gated.armSelectGate()
                try {
                    rescheduleActivity.click("Confirmar novo horário")
                    assertTrue(
                        "esperava a remarcação consultar o agendamento",
                        rescheduleGate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotatedReschedule = recreateActivity()
                    rotatedReschedule.shows("Confirmar novo horário")
                    assertTrue(
                        "Confirmar novo horário precisa continuar desabilitado após giro",
                        rotatedReschedule.isDisabled("Confirmar novo horário"),
                    )
                } finally {
                    gated.release(rescheduleGate)
                }

                rotatedReschedule.shows("Confirmar novo horário")
                rotatedReschedule.mostraSoNaFolha(expectedError)
                awaitCondition(
                    "Confirmar novo horário precisa voltar a habilitar após falha durante giro",
                ) {
                    !rotatedReschedule.isDisabled("Confirmar novo horário")
                }
                assertEquals(
                    start14,
                    runBlocking { dbLocal.dao().appointment("a1")?.startsAtEpochMs },
                )

                // Mais tarde o robô move a1 para 11:00: com o marcador solto,
                // a folha não pode fechar sozinha.
                sqlDb.execSQL("DROP TRIGGER fail_appt_update_rotate")
                runBlocking {
                    assertTrue(
                        BookingStore(dbLocal).reschedule(
                            "a1",
                            start11,
                            start11 + duration,
                            "robot-later-move",
                        ),
                    )
                }
                rotatedReschedule.shows(
                    "Confirmar novo horário",
                    "Marcado para Hoje, 12 de fev às 11:00",
                )
                repeat(3) { settle() }
                rotatedReschedule.shows(
                    "Confirmar novo horário",
                    "Marcado para Hoje, 12 de fev às 11:00",
                )

                // 2) Cancelar falha durante o giro: mostra erro na tela nova e solta savingCancel.
                sqlDb.execSQL(triggerSql)
                val cancelSnapshot = runBlocking { dbLocal.dao().appointments().first() }
                val cancelFlows = flowsWithSnapshot(cancelSnapshot)
                val cancelActivity = launch {
                    OperationalApp(
                        db = dbLocal,
                        initialState = initialInAgenda,
                        dataFlows = cancelFlows,
                    )
                }
                cancelActivity.showsInDescription("Osvaldo Melo")
                cancelActivity.clickByDescriptionContaining("Osvaldo Melo")
                cancelActivity.shows("Confirmado", "Cancelar agendamento")
                cancelActivity.click("Cancelar agendamento")
                cancelActivity.shows("Confirmar cancelamento")

                val rotatedCancel: RemarcarSheetBusyTestActivity
                val cancelGate = gated.armSelectGate()
                try {
                    cancelActivity.click("Confirmar cancelamento")
                    assertTrue(
                        "esperava o cancelamento consultar o agendamento",
                        cancelGate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotatedCancel = recreateActivity()
                    rotatedCancel.shows("Confirmado", "Cancelar agendamento")
                    assertTrue(
                        "Cancelar agendamento precisa continuar desabilitado após giro",
                        rotatedCancel.isDisabled("Cancelar agendamento"),
                    )
                } finally {
                    gated.release(cancelGate)
                }

                rotatedCancel.shows("Cancelar agendamento")
                rotatedCancel.mostraSoNaFolha(expectedError)
                awaitCondition(
                    "Cancelar agendamento precisa voltar a habilitar após falha durante giro",
                ) {
                    !rotatedCancel.isDisabled("Cancelar agendamento")
                }
                assertEquals("CONFIRMED", runBlocking { dbLocal.dao().appointment("a2")?.status })

                // Mais tarde o cliente cancela a2 pelo WhatsApp: com savingCancel solto,
                // a folha não pode fechar sozinha.
                sqlDb.execSQL("DROP TRIGGER fail_appt_update_rotate")
                runBlocking { assertTrue(BookingStore(dbLocal).cancel("a2")) }
                rotatedCancel.shows("Cancelado", "Fechar")
                repeat(3) { settle() }
                rotatedCancel.shows("Cancelado", "Fechar")

                // 3) Trocar o cliente falha durante o giro: o erro também aparece dentro da folha.
                sqlDb.execSQL(triggerSql)
                val changeFlows = flowsWithSnapshot(
                    runBlocking { dbLocal.dao().appointments().first() },
                )
                val changeActivity = launch {
                    OperationalApp(
                        db = dbLocal,
                        initialState = initialInAgenda,
                        dataFlows = changeFlows,
                    )
                }
                changeActivity.showsInDescription("Vagner Couto")
                changeActivity.clickByDescriptionContaining("Vagner Couto")
                changeActivity.click("Trocar cliente")
                changeActivity.click("Osvaldo Melo")
                changeActivity.shows("Passar horário")
                val rotatedChange: RemarcarSheetBusyTestActivity
                val changeGate = gated.armSelectGate()
                try {
                    changeActivity.click("Passar horário")
                    assertTrue(
                        "esperava a troca de cliente consultar o agendamento",
                        changeGate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotatedChange = recreateActivity()
                } finally {
                    gated.release(changeGate)
                }
                rotatedChange.mostraSoNaFolha(expectedError)
                assertEquals("c1", runBlocking { dbLocal.dao().appointment("a1")?.clientId })
            } finally {
                sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_appt_update_rotate")
            }
        } finally {
            gated.releaseAll()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `tapping a notification while reschedule fails with or without rotation navigates and shows the error once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gated = ApptSelectDb(context)
        val dbLocal = gated.db
        try {
            val start11 = LocalDateTime.of(day, LocalTime.of(11, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val start14 = LocalDateTime.of(day, LocalTime.of(14, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val duration = 1_800_000L
            val expectedError = "Não foi possível salvar. Seus dados anteriores foram preservados."
            val client = ClientEntity("c1", "Rui Bastos", "11944445555")
            val pro = ProfessionalEntity("p1", "Breno")
            val service = ServiceEntity("s1", "Corte tesoura", 30, 4_500L)
            val wh = WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val appt = AppointmentEntity(
                "a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED",
            )
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(wh)
                dbLocal.dao().insertAppointment(appt)
            }
            fun flowsWithSnapshot(snapshot: List<AppointmentEntity>) = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(snapshot) } },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
            val sqlDb = dbLocal.openHelper.writableDatabase
            val triggerSql = "CREATE TRIGGER fail_appt_update_notif BEFORE UPDATE ON " +
                "appointments BEGIN SELECT RAISE(ABORT, 'forced'); END"
            try {
                // 1) Com giro: Remarcar -> Confirmar -> girar -> tocar no aviso antes de terminar
                // -> gravação falha.
                sqlDb.execSQL(triggerSql)
                var openUpdatesRequest by mutableIntStateOf(0)
                val rotatedFlows = flowsWithSnapshot(listOf(appt))
                val activity = launch {
                    OperationalApp(
                        db = dbLocal,
                        initialState = initialInAgenda,
                        dataFlows = rotatedFlows,
                        openUpdatesRequest = openUpdatesRequest,
                    )
                }
                activity.showsInDescription("Rui Bastos")
                activity.clickByDescriptionContaining("Rui Bastos")
                activity.click("Remarcar horário")
                activity.shows("Confirmar novo horário", "11:00")
                activity.click("11:00")

                val rotated: RemarcarSheetBusyTestActivity
                val gate = gated.armSelectGate()
                try {
                    activity.click("Confirmar novo horário")
                    assertTrue(
                        "esperava a remarcação consultar o agendamento",
                        gate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotated = recreateActivity()
                    rotated.shows("Confirmar novo horário")
                    openUpdatesRequest += 1
                    Snapshot.sendApplyNotifications()
                    settle()
                    rotated.shows("Confirmar novo horário")
                    rotated.doesNotShow("Versão do app")
                } finally {
                    gated.release(gate)
                }

                rotated.shows("Atualizações", "Versão do app", expectedError)
                awaitCondition("a folha de remarcar precisa fechar ao navegar pelo aviso") {
                    roots(rotated).size == 1
                }
                val errorCountRotated = roots(rotated).single().walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == expectedError }
                }
                assertEquals(
                    "o erro precisa aparecer uma vez só após a navegação",
                    1,
                    errorCountRotated,
                )
                rotated.doesNotShow("Confirmar novo horário")
                assertEquals(
                    start14,
                    runBlocking { dbLocal.dao().appointment("a1")?.startsAtEpochMs },
                )

                // Dispensar o erro e girar de novo: não pode reaparecer.
                rotated.click(expectedError)
                rotated.doesNotShow(expectedError)
                val rotatedAgain = recreateActivity()
                rotatedAgain.shows("Atualizações", "Versão do app")
                rotatedAgain.doesNotShow(expectedError)

                // 2) Sem giro: Remarcar -> Confirmar -> tocar no aviso antes de terminar
                // -> gravação falha.
                var openTabRequest by mutableIntStateOf(0)
                var openTab by mutableStateOf<MainTab?>(null)
                val noRotateFlows = flowsWithSnapshot(listOf(appt))
                val noRotateActivity = launch {
                    OperationalApp(
                        db = dbLocal,
                        initialState = initialInAgenda,
                        dataFlows = noRotateFlows,
                        openTabRequest = openTabRequest,
                        openTab = openTab,
                    )
                }
                noRotateActivity.showsInDescription("Rui Bastos")
                noRotateActivity.clickByDescriptionContaining("Rui Bastos")
                noRotateActivity.click("Remarcar horário")
                noRotateActivity.shows("Confirmar novo horário", "11:00")
                noRotateActivity.click("11:00")

                val gateNoRotate = gated.armSelectGate()
                try {
                    noRotateActivity.click("Confirmar novo horário")
                    assertTrue(
                        "esperava a remarcação consultar o agendamento",
                        gateNoRotate.entered.await(10, TimeUnit.SECONDS),
                    )
                    openTab = MainTab.CLIENTES
                    openTabRequest += 1
                    Snapshot.sendApplyNotifications()
                    settle()
                    noRotateActivity.shows("Confirmar novo horário")
                    noRotateActivity.doesNotShow("1 CADASTRADO")
                } finally {
                    gated.release(gateNoRotate)
                }

                noRotateActivity.shows("1 CADASTRADO", expectedError)
                assertTrue(
                    "esperava 'Rui Bastos' na árvore sem mesclar após navegar para Clientes",
                    unmergedTexts(noRotateActivity).any { it.contains("Rui Bastos") },
                )
                awaitCondition("a folha de remarcar precisa fechar ao navegar sem giro") {
                    roots(noRotateActivity).size == 1
                }
                val errorCountNoRotate = roots(noRotateActivity).single().walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == expectedError }
                }
                assertEquals(
                    "sem giro o erro também precisa aparecer uma vez só",
                    1,
                    errorCountNoRotate,
                )
                noRotateActivity.doesNotShow("Confirmar novo horário")

                // 3) Controle de sucesso com giro + aviso: navega, grava e não vira aviso repetido.
                sqlDb.execSQL("DROP TRIGGER fail_appt_update_notif")
                var openUpdatesSuccess by mutableIntStateOf(0)
                val successFlows = flowsWithSnapshot(listOf(appt))
                val successActivity = launch {
                    OperationalApp(
                        db = dbLocal,
                        initialState = initialInAgenda,
                        dataFlows = successFlows,
                        openUpdatesRequest = openUpdatesSuccess,
                    )
                }
                successActivity.showsInDescription("Rui Bastos")
                successActivity.clickByDescriptionContaining("Rui Bastos")
                successActivity.click("Remarcar horário")
                successActivity.shows("Confirmar novo horário", "11:00")
                successActivity.click("11:00")

                val rotatedSuccess: RemarcarSheetBusyTestActivity
                val gateSuccess = gated.armSelectGate()
                try {
                    successActivity.click("Confirmar novo horário")
                    assertTrue(
                        "esperava a remarcação consultar o agendamento",
                        gateSuccess.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotatedSuccess = recreateActivity()
                    rotatedSuccess.shows("Confirmar novo horário")
                    openUpdatesSuccess += 1
                    Snapshot.sendApplyNotifications()
                    settle()
                } finally {
                    gated.release(gateSuccess)
                }

                assertEquals(
                    start11,
                    awaitDb(
                        { dbLocal.dao().appointment("a1")?.startsAtEpochMs },
                        { it == start11 },
                    ),
                )
                rotatedSuccess.shows("Atualizações", "Versão do app")
                rotatedSuccess.doesNotShow(
                    "Confirmar novo horário",
                    expectedError,
                    "Agendamento atualizado.",
                )
                val rotatedSuccessAgain = recreateActivity()
                rotatedSuccessAgain.shows("Atualizações", "Versão do app")
                rotatedSuccessAgain.doesNotShow(expectedError, "Agendamento atualizado.")
            } finally {
                sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_appt_update_notif")
            }
        } finally {
            gated.releaseAll()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotated reschedule with stale flow succeeds on second confirmation once updated time arrives and never overwrites unseen change`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gated = ApptSelectDb(context)
        val dbLocal = gated.db
        try {
            val start10 = LocalDateTime.of(day, LocalTime.of(10, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val start14 = LocalDateTime.of(day, LocalTime.of(14, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val start16 = LocalDateTime.of(day, LocalTime.of(16, 0))
                .atZone(zone).toInstant().toEpochMilli()
            val duration = 1_800_000L
            val client = ClientEntity("c1", "Davi Moura", "34995550101")
            val pro = ProfessionalEntity("p1", "Sérgio")
            val service = ServiceEntity("s1", "Corte social", 30, 5_000L)
            val wh = WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val appt14 = AppointmentEntity(
                "a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED",
            )
            val appt16 = appt14.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(wh)
                dbLocal.dao().insertAppointment(appt14)
            }
            val appointmentsFlow = MutableStateFlow(listOf(appt14))
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { appointmentsFlow },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

            fun abrirEGirarComClienteMudandoPara16(): RemarcarSheetBusyTestActivity {
                val activity = launch {
                    OperationalApp(db = dbLocal, initialState = initialInAgenda, dataFlows = flows)
                }
                activity.showsInDescription("Davi Moura")
                activity.clickByDescriptionContaining("Davi Moura")
                activity.click("Remarcar horário")
                activity.shows("Confirmar novo horário", "às 14:00", "10:00")
                activity.click("10:00")

                // Cliente muda o horário no banco para 16:00,
                // mas o Flow da tela ainda entrega 14:00.
                runBlocking { dbLocal.dao().updateAppointment(appt16) }

                val rotated: RemarcarSheetBusyTestActivity
                val selectsBeforeConfirm = gated.selectCount.get()
                val gate = gated.armSelectGate()
                try {
                    activity.click("Confirmar novo horário")
                    assertTrue(
                        "esperava a remarcação consultar o agendamento",
                        gate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotated = recreateActivity()
                } finally {
                    gated.release(gate)
                }
                rotated.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
                // Aguarda a transação + releitura pós-rotação enquanto o Flow ainda mostra 14:00.
                awaitCondition("esperava a releitura pós-rotação concluir") {
                    gated.selectCount.get() >= selectsBeforeConfirm + 2
                }
                repeat(3) { settle() }
                rotated.shows("às 14:00")
                assertTrue(
                    "a tela ainda não mostrou 16:00",
                    texts(rotated).none { it.contains("às 16:00") },
                )
                return rotated
            }

            // 1) Quando o Flow finalmente traz 16:00, a segunda confirmação passa direto
            // sem exigir uma terceira.
            val rotated = abrirEGirarComClienteMudandoPara16()
            appointmentsFlow.value = listOf(appt16)
            settle()
            rotated.shows("às 16:00", APPOINTMENT_TIME_CHANGED_MESSAGE)

            rotated.click("Confirmar novo horário")
            assertEquals(
                "segunda confirmação tem de gravar o novo horário",
                start10,
                awaitDb({ dbLocal.dao().appointment("a1")?.startsAtEpochMs }, { it == start10 }),
            )
            awaitCondition("a folha fecha após a segunda confirmação") { roots(rotated).size == 1 }
            rotated.doesNotShow(APPOINTMENT_TIME_CHANGED_MESSAGE)

            // 2) Antes de o Flow trazer 16:00, confirmar de novo continua recusando
            // e preserva 16:00 no banco.
            runBlocking { dbLocal.dao().updateAppointment(appt14) }
            appointmentsFlow.value = listOf(appt14)
            val rotatedStale = abrirEGirarComClienteMudandoPara16()
            rotatedStale.click("Confirmar novo horário")
            awaitCondition("a folha volta a ficar livre após recusar a confirmação sem ver 16:00") {
                !rotatedStale.isDisabled("Confirmar novo horário")
            }
            rotatedStale.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
            assertEquals(
                "não pode gravar por cima de mudança que a pessoa ainda não viu",
                start16,
                runBlocking { dbLocal.dao().appointment("a1")?.startsAtEpochMs },
            )
        } finally {
            gated.releaseAll()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while rescheduling closes sheet and shows Agendamento atualizado once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarUpdate = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (sql.startsWith("UPDATE", ignoreCase = true) &&
                        sql.contains("appointments", ignoreCase = true) &&
                        segurarUpdate.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val start10 = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
            val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
            val duration = 1_800_000L
            val client = ClientEntity("c-rem", "Otávio Mendes", "34993334455")
            val pro = ProfessionalEntity("p-rem", "Breno")
            val service = ServiceEntity("s-rem", "Corte degradê", 30, 4_500L)
            val wh = WorkingHoursEntity("w-rem", "p-rem", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val appt = AppointmentEntity("a-rem", "c-rem", "p-rem", "s-rem", start14, start14 + duration, "CONFIRMED")
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(wh)
                dbLocal.dao().insertAppointment(appt)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(listOf(appt)) } },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
            val activity = launch { OperationalApp(db = dbLocal, initialState = initialInAgenda, dataFlows = flows) }
            activity.showsInDescription("Otávio Mendes")
            activity.clickByDescriptionContaining("Otávio Mendes")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "10:00")
            activity.click("10:00")

            val rotated: RemarcarSheetBusyTestActivity
            try {
                segurarUpdate.set(true)
                activity.click("Confirmar novo horário")
                assertTrue("esperava a remarcação entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
                rotated.shows("Confirmar novo horário")
                assertTrue(
                    "Confirmar novo horário precisa continuar desabilitado enquanto grava após o giro",
                    rotated.isDisabled("Confirmar novo horário"),
                )
            } finally {
                soltar.countDown()
            }

            assertEquals(
                start10,
                awaitDb({ dbLocal.dao().appointment("a-rem")?.startsAtEpochMs }, { it == start10 }),
            )
            rotated.shows("10:00", "Agendamento atualizado.")
            rotated.showsInDescription("Otávio Mendes")
            awaitCondition("folha de remarcar precisa fechar sozinha após concluir a gravação") {
                roots(rotated).size == 1 && texts(rotated).none { it == "Confirmar novo horário" || it == "Remarcar horário" }
            }
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Agendamento atualizado." }
                }
            }
            assertEquals("o aviso precisa aparecer uma vez só", 1, noticeCount)

            // Dispensar o aviso e girar de novo: não reaparece, e abrir outra folha depois não a fecha sozinha.
            rotated.click("Agendamento atualizado.")
            rotated.doesNotShow("Agendamento atualizado.")
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("10:00")
            rotatedAgain.showsInDescription("Otávio Mendes")
            rotatedAgain.doesNotShow("Agendamento atualizado.")
            rotatedAgain.clickByDescriptionContaining("Otávio Mendes")
            rotatedAgain.shows("Confirmado", "Remarcar horário")
            settle()
            rotatedAgain.shows("Confirmado", "Remarcar horário")
        } finally {
            soltar.countDown()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while cancelling closes sheet and shows Agendamento cancelado once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarUpdate = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (sql.startsWith("UPDATE", ignoreCase = true) &&
                        sql.contains("appointments", ignoreCase = true) &&
                        segurarUpdate.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val start15 = LocalDateTime.of(day, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
            val duration = 1_800_000L
            val client = ClientEntity("c-can", "Renato Viana", "34994445566")
            val pro = ProfessionalEntity("p-can", "Igor")
            val service = ServiceEntity("s-can", "Barba completa", 30, 3_500L)
            val wh = WorkingHoursEntity("w-can", "p-can", day.dayOfWeek.value, 9 * 60, 18 * 60)
            val appt = AppointmentEntity("a-can", "c-can", "p-can", "s-can", start15, start15 + duration, "CONFIRMED")
            runBlocking {
                dbLocal.dao().saveClient(client)
                dbLocal.dao().saveProfessional(pro)
                dbLocal.dao().saveService(service)
                dbLocal.dao().saveWorkingHours(wh)
                dbLocal.dao().insertAppointment(appt)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(service)) },
                professionals = { MutableStateFlow(listOf(pro)) },
                clients = { MutableStateFlow(listOf(client)) },
                appointments = { dbLocal.dao().appointments().onStart { emit(listOf(appt)) } },
                workingHours = { MutableStateFlow(listOf(wh)) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
            val activity = launch { OperationalApp(db = dbLocal, initialState = initialInAgenda, dataFlows = flows) }
            activity.showsInDescription("Renato Viana")
            activity.clickByDescriptionContaining("Renato Viana")
            activity.shows("Confirmado", "Cancelar agendamento")
            activity.click("Cancelar agendamento")
            activity.shows("Confirmar cancelamento")

            val rotated: RemarcarSheetBusyTestActivity
            try {
                segurarUpdate.set(true)
                activity.click("Confirmar cancelamento")
                assertTrue("esperava o cancelamento entrar no banco", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
                rotated.shows("Confirmado", "Cancelar agendamento")
                assertTrue(
                    "Cancelar agendamento precisa continuar desabilitado enquanto grava após o giro",
                    rotated.isDisabled("Cancelar agendamento"),
                )
            } finally {
                soltar.countDown()
            }

            assertEquals(
                "CANCELLED",
                awaitDb({ dbLocal.dao().appointment("a-can")?.status }, { it == "CANCELLED" }),
            )
            rotated.shows("Agendamento cancelado.")
            awaitCondition("folha de cancelar precisa fechar sozinha após concluir a gravação") {
                roots(rotated).size == 1 && texts(rotated).none { it == "Cancelar agendamento" || it == "Confirmar cancelamento" }
            }
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Agendamento cancelado." }
                }
            }
            assertEquals("o aviso precisa aparecer uma vez só", 1, noticeCount)

            // Dispensar o aviso e girar de novo: não pode reaparecer.
            rotated.click("Agendamento cancelado.")
            rotated.doesNotShow("Agendamento cancelado.")
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("Dia", "Semana")
            rotatedAgain.doesNotShow("Agendamento cancelado.")
        } finally {
            soltar.countDown()
            controller?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            controller = null
            dbLocal.close()
        }
    }
}
