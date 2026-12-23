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
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.theme.BarberTheme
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
        RemarcarSheetBusyTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(RemarcarSheetBusyTestActivity::class.java).setup()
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

    @Test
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

    @Test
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

    @Test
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

    @Test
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

    @Test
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
        activity.shows("Buscar por nome", "Maria")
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
}
