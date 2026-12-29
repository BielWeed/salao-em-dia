package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.APPOINTMENT_TIME_CHANGED_MESSAGE
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.formatBookingDayChipDescription
import com.barberflow.app.agenda.formatFriendlyDate
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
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

/**
 * Regressões de `0.5.116` em `RemarcarSheet`:
 * - reset da seleção de remarcação no ciclo `RESCHEDULE -> SUMMARY -> RESCHEDULE` (e avanço para `D+5` em `SUMMARY`);
 * - preservação de `Amanhã` + `11:00` após rotação dentro de `RESCHEDULE`;
 * - reconhecimento quando o Flow pula `T1` e emite direto `T2` após duas remarcações seguidas (incluindo pós-rotação e controle negativo).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class RemarcarSheetResetAndAck05116Test {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
    private val dPlus2 = day.plusDays(2)
    private val dPlus5 = day.plusDays(5)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val start10 = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
    private val start11 = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
    private val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
    private val start15 = LocalDateTime.of(day, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
    private val start16 = LocalDateTime.of(day, LocalTime.of(16, 0)).atZone(zone).toInstant().toEpochMilli()
    private val duration = 1_800_000L

    private lateinit var hook: DbQueryHook
    private lateinit var db: AppDatabase
    private var controller: ActivityController<RemarcarSheetBusyTestActivity>? = null

    private class DbQueryHook {
        val watchOutsideTxReads = AtomicBoolean(false)
        val outsideTxReads = AtomicInteger(0)

        fun reset() {
            watchOutsideTxReads.set(false)
            outsideTxReads.set(0)
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context)
        hook = DbQueryHook()
        db = openHookedDatabase(context, hook)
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

    private fun openHookedDatabase(context: Context, queryHook: DbQueryHook): AppDatabase {
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            wrapHelper(delegateFactory.create(config), queryHook)
        }
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(factory)
            .build()
            .also { it.openHelper.writableDatabase }
    }

    private fun wrapHelper(delegate: SupportSQLiteOpenHelper, queryHook: DbQueryHook): SupportSQLiteOpenHelper {
        val lock = Any()
        var cachedRaw: SupportSQLiteDatabase? = null
        var cachedWrapped: SupportSQLiteDatabase? = null
        fun wrapped(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (cachedRaw === raw && cachedWrapped != null) {
                cachedWrapped!!
            } else {
                val created = wrapDatabase(raw, queryHook)
                cachedRaw = raw
                cachedWrapped = created
                created
            }
        }
        return Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getWritableDatabase" -> wrapped(delegate.writableDatabase)
                "getReadableDatabase" -> wrapped(delegate.readableDatabase)
                "toString" -> "RemarcarSheetResetAndAck05116HookedOpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase, queryHook: DbQueryHook): SupportSQLiteDatabase {
        val inTxDepth = ThreadLocal.withInitial { 0 }
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "beginTransaction",
                "beginTransactionWithListener",
                "beginTransactionNonExclusive",
                "beginTransactionWithListenerNonExclusive",
                -> {
                    val result = invokeTarget(delegate, method, args)
                    inTxDepth.set((inTxDepth.get() ?: 0) + 1)
                    result
                }
                "endTransaction" -> {
                    try {
                        invokeTarget(delegate, method, args)
                    } finally {
                        inTxDepth.set(((inTxDepth.get() ?: 0) - 1).coerceAtLeast(0))
                    }
                }
                "query" -> {
                    val sql = when (val first = args?.firstOrNull()) {
                        is SupportSQLiteQuery -> first.sql
                        is String -> first
                        else -> ""
                    }
                    val cursor = invokeTarget(delegate, method, args)
                    if (queryHook.watchOutsideTxReads.get() &&
                        (inTxDepth.get() ?: 0) == 0 &&
                        sql.contains("SELECT", ignoreCase = true) &&
                        sql.contains("FROM appointments WHERE id", ignoreCase = true)
                    ) {
                        queryHook.outsideTxReads.incrementAndGet()
                    }
                    cursor
                }
                "toString" -> "RemarcarSheetResetAndAck05116HookedDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase
    }

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (err: InvocationTargetException) {
        throw err.targetException ?: err
    }

    private fun epochMs(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun sampleMultiDayData(startDate: LocalDate): Pair<AppData, AppointmentEntity> {
        val client = ClientEntity("c1", "Maria", "34991234567")
        val professional = ProfessionalEntity("p1", "Rafael")
        val service = ServiceEntity("s1", "Corte", 30, 5_000L)
        val workingHours = (1..7).map { dow ->
            WorkingHoursEntity("w-$dow", professional.id, dow, 9 * 60, 12 * 60)
        }
        val start = epochMs(startDate, 10, 0)
        val appointment = AppointmentEntity("a1", client.id, professional.id, service.id, start, start + duration, "CONFIRMED")
        val data = AppData(
            services = listOf(service),
            professionals = listOf(professional),
            clients = listOf(client),
            appointments = listOf(appointment),
            workingHours = workingHours,
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
        return data to appointment
    }

    private fun seedFlowCase(initialAppointment: AppointmentEntity): Pair<MutableStateFlow<List<AppointmentEntity>>, OperationalDataFlows> {
        val client = ClientEntity("c1", "Davi Moura", "34991112222")
        val pro = ProfessionalEntity("p1", "Sérgio")
        val service = ServiceEntity("s1", "Corte social", 30, 5_000L)
        val wh = WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveProfessional(pro)
            db.dao().saveService(service)
            db.dao().saveWorkingHours(wh)
            db.dao().insertAppointment(initialAppointment)
        }
        val appointmentsFlow = MutableStateFlow(listOf(initialAppointment))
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
        return appointmentsFlow to flows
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
        while (!ok(value) && tries++ < 80) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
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
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 80) {
            Thread.sleep(25)
            settle()
            on = descriptions(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' nas descrições da tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun RemarcarSheetBusyTestActivity.clickByDescriptionContaining(expected: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { expected in it }
        } ?: error("nenhum botão com descrição contendo '$expected' na tela; tem: ${descriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$expected' recusou o toque" }
        settle()
    }

    private fun RemarcarSheetBusyTestActivity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 80) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun RemarcarSheetBusyTestActivity.mostraSoNaFolha(texto: String) {
        shows(texto)
        settle()
        val porJanela = roots(this).map { raiz ->
            raiz.walk().count { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto } }
        }
        assertTrue("a folha precisa estar aberta", porJanela.size > 1)
        assertEquals("'$texto' só na folha, uma vez; por janela: $porJanela", 1, porJanela.last())
        assertEquals("'$texto' não pode aparecer atrás da folha; por janela: $porJanela", 1, porJanela.sum())
    }

    private fun RemarcarSheetBusyTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun RemarcarSheetBusyTestActivity.isSelectedInTopWindow(label: String): Boolean =
        roots(this).last().walk().any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun RemarcarSheetBusyTestActivity.isSelectedByDescriptionInTopWindow(description: String): Boolean =
        roots(this).last().walk().any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        }

    private fun RemarcarSheetBusyTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    private fun RemarcarSheetBusyTestActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun RemarcarSheetBusyTestActivity.clickByDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
                }
        } ?: error("nenhum botão com descrição '$description' na tela; tem: ${descriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$description' recusou o toque" }
        settle()
    }

    private fun RemarcarSheetBusyTestActivity.scrollDayStripToStart() {
        val topRoot = roots(this).last()
        val dayStrip = topRoot.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollToIndex)
        } ?: throw AssertionError(
            "nenhuma faixa horizontal rolável encontrada no topo; " +
                "textos: ${texts(this)}",
        )
        val ok = dayStrip.config[SemanticsActions.ScrollToIndex].action?.invoke(0) == true
        assertTrue("ScrollToIndex(0) na faixa de dias foi recusado", ok)
        repeat(4) { settle() }
    }

    @Test
    fun `reschedule from D plus 2 resets date time and confirm button after returning to summary`() {
        val (data, appointment) = sampleMultiDayData(dPlus2)
        val dPlus2Desc = checkNotNull(formatBookingDayChipDescription(dPlus2, day))

        val activity = launch {
            RemarcarSheet(
                db = db,
                data = data,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                appointmentId = appointment.id,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        activity.shows("Confirmado", "Remarcar horário")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "11:00")
        awaitCondition("Remarcar deve abrir em D+2") {
            activity.isSelectedByDescriptionInTopWindow(dPlus2Desc)
        }
        assertTrue(activity.isDisabled("Confirmar novo horário"))

        activity.scrollDayStripToStart()
        activity.shows("Hoje")
        activity.click("Hoje")
        assertTrue(activity.isSelectedInTopWindow("Hoje"))
        activity.click("11:00")
        assertTrue(activity.isSelectedInTopWindow("11:00"))
        assertFalse(activity.isDisabled("Confirmar novo horário"))

        activity.clickByDescription("Voltar")
        activity.shows("Confirmado", "Remarcar horário")
        activity.doesNotShow("Confirmar novo horário")

        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "11:00")
        awaitCondition("ao reabrir Remarcar, deve voltar para D+2 com seleção limpa") {
            activity.isSelectedByDescriptionInTopWindow(dPlus2Desc) &&
                !activity.isSelectedInTopWindow("Hoje") &&
                !activity.isSelectedInTopWindow("11:00") &&
                activity.isDisabled("Confirmar novo horário")
        }
        activity.scrollDayStripToStart()
        activity.shows("Hoje")
        assertFalse(activity.isSelectedInTopWindow("Hoje"))
    }

    @Test
    fun `reschedule resets to D plus 5 when appointment moves while in summary`() {
        val (dataD2, appointmentD2) = sampleMultiDayData(dPlus2)
        val dPlus2Desc = checkNotNull(formatBookingDayChipDescription(dPlus2, day))
        val dPlus5Desc = checkNotNull(formatBookingDayChipDescription(dPlus5, day))
        val startD5 = epochMs(dPlus5, 10, 0)
        var data by mutableStateOf(dataD2)

        val activity = launch {
            RemarcarSheet(
                db = db,
                data = data,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                appointmentId = appointmentD2.id,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        activity.shows("Confirmado", "Remarcar horário")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "11:00")
        activity.scrollDayStripToStart()
        activity.shows("Hoje")
        activity.click("Hoje")
        activity.click("11:00")
        assertTrue(activity.isSelectedInTopWindow("Hoje"))
        assertTrue(activity.isSelectedInTopWindow("11:00"))

        activity.clickByDescription("Voltar")
        activity.shows("Confirmado", "Remarcar horário")

        data = dataD2.copy(
            appointments = listOf(appointmentD2.copy(startsAtEpochMs = startD5, endsAtEpochMs = startD5 + duration)),
        )
        Snapshot.sendApplyNotifications()
        settle()
        activity.shows(formatFriendlyDate(dPlus5, day))

        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "Marcado para ${formatFriendlyDate(dPlus5, day)} às 10:00", "11:00")
        awaitCondition("ao reabrir Remarcar após mudança externa para D+5, deve abrir em D+5") {
            activity.isSelectedByDescriptionInTopWindow(dPlus5Desc) &&
                !activity.isSelectedByDescriptionInTopWindow(dPlus2Desc) &&
                !activity.isSelectedInTopWindow("Hoje") &&
                !activity.isSelectedInTopWindow("11:00") &&
                activity.isDisabled("Confirmar novo horário")
        }
    }

    @Test
    fun `reschedule preserves Amanha and 11 00 across rotation while staying in reschedule step`() {
        val (data, appointment) = sampleMultiDayData(dPlus2)
        val dPlus2Desc = checkNotNull(formatBookingDayChipDescription(dPlus2, day))

        val activity = launch {
            RemarcarSheet(
                db = db,
                data = data,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                appointmentId = appointment.id,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        activity.shows("Confirmado", "Remarcar horário")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "11:00")
        activity.scrollDayStripToStart()
        activity.shows("Amanhã")
        activity.click("Amanhã")
        activity.click("11:00")
        assertTrue(activity.isSelectedInTopWindow("Amanhã"))
        assertTrue(activity.isSelectedInTopWindow("11:00"))
        assertFalse(activity.isDisabled("Confirmar novo horário"))

        val rotated = recreateActivity()
        rotated.shows("Confirmar novo horário", "Amanhã", "11:00")
        awaitCondition("rotação dentro de Remarcar deve preservar Amanhã e 11:00") {
            rotated.isSelectedInTopWindow("Amanhã") &&
                rotated.isSelectedInTopWindow("11:00") &&
                !rotated.isSelectedByDescriptionInTopWindow(dPlus2Desc) &&
                !rotated.isDisabled("Confirmar novo horário")
        }
    }

    @Test(timeout = 30_000)
    fun `two consecutive db reschedules before flow emits acknowledge T2 directly and allow immediate save`() {
        val apptT0 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val apptT1 = apptT0.copy(startsAtEpochMs = start15, endsAtEpochMs = start15 + duration)
        val apptT2 = apptT0.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
        val (appointmentsFlow, flows) = seedFlowCase(apptT0)
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        val activity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity.showsInDescription("Davi Moura")
        activity.clickByDescriptionContaining("Davi Moura")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "às 14:00", "10:00", "11:00")
        activity.click("10:00")

        // Banco avança T0 -> T1 com Flow ainda em T0; 1º toque acusa aviso e guarda pending=T1, baseline=T0.
        runBlocking { db.dao().updateAppointment(apptT1) }
        activity.click("Confirmar novo horário")
        activity.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        assertEquals(start15, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })

        // Antes de o Flow emitir T1, o banco avança T1 -> T2 e o Flow emite direto T2.
        runBlocking { db.dao().updateAppointment(apptT2) }
        appointmentsFlow.value = listOf(apptT2)
        settle()
        activity.shows("às 16:00")

        // Escolher novo horário e confirmar precisa gravar na hora sem falso aviso.
        activity.click("11:00")
        activity.click("Confirmar novo horário")

        assertEquals(
            "após Flow pular T1 e emitir direto T2, confirmar 11:00 deve gravar na hora",
            start11,
            awaitDb({ db.dao().appointment("a1")?.startsAtEpochMs }, { it == start11 }),
        )
        awaitCondition("folha deve fechar após gravar 11:00 sem falso aviso") {
            roots(activity).size == 1
        }
        activity.doesNotShow(APPOINTMENT_TIME_CHANGED_MESSAGE)
    }

    @Test(timeout = 30_000)
    fun `stale flow staying on T0 keeps refusing reschedule after first notice when db moves to T2`() {
        val apptT0 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val apptT1 = apptT0.copy(startsAtEpochMs = start15, endsAtEpochMs = start15 + duration)
        val apptT2 = apptT0.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
        val (_, flows) = seedFlowCase(apptT0)
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        val activity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity.showsInDescription("Davi Moura")
        activity.clickByDescriptionContaining("Davi Moura")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "às 14:00", "10:00")
        activity.click("10:00")

        runBlocking { db.dao().updateAppointment(apptT1) }
        activity.click("Confirmar novo horário")
        activity.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)

        // Banco avança para T2 mas Flow segue preso em T0: não pode liberar nem gravar por cima de T2.
        runBlocking { db.dao().updateAppointment(apptT2) }
        activity.click("Confirmar novo horário")
        awaitCondition("folha deve voltar a ficar livre após recusar enquanto Flow segue em T0") {
            !activity.isDisabled("Confirmar novo horário")
        }
        activity.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        assertEquals(
            "não pode gravar por cima de T2 enquanto o Flow continua em T0",
            start16,
            runBlocking { db.dao().appointment("a1")?.startsAtEpochMs },
        )
    }

    @Test(timeout = 30_000)
    fun `post rotation two consecutive db reschedules acknowledge T2 directly after saving baseline`() {
        val apptT0 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val apptT1 = apptT0.copy(startsAtEpochMs = start15, endsAtEpochMs = start15 + duration)
        val apptT2 = apptT0.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
        val (appointmentsFlow, flows) = seedFlowCase(apptT0)
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        val activity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity.showsInDescription("Davi Moura")
        activity.clickByDescriptionContaining("Davi Moura")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "às 14:00", "10:00", "11:00")
        activity.click("10:00")

        runBlocking { db.dao().updateAppointment(apptT1) }
        hook.reset()

        val rotated: RemarcarSheetBusyTestActivity
        val hold = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val blocker = thread { db.runInTransaction { holding.countDown(); hold.segura() } }
        try {
            assertTrue(holding.await(10, TimeUnit.SECONDS))
            activity.click("Confirmar novo horário")
            Thread.sleep(100)
            hook.watchOutsideTxReads.set(true)
            rotated = recreateActivity()
        } finally {
            hold.countDown()
            blocker.join(10_000)
        }

        rotated.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        awaitCondition("releitura pós-rotação precisa consultar T1 no banco antes de avançar para T2") {
            hook.outsideTxReads.get() >= 1
        }
        // Mantém watchOutsideTxReads ligado e drena a corrotina IO -> Main (acknowledgeTimeChangeNotice(T1)).
        repeat(10) {
            Thread.sleep(25)
            settle()
        }
        hook.outsideTxReads.set(0)

        // Banco avança T1 -> T2 com Flow ainda em T0; segunda rotação prova que baseline=T0 sobrevive em rememberSaveable
        // sem precisar reler T2 do banco via pendingDbAcknowledge.
        runBlocking { db.dao().updateAppointment(apptT2) }
        val rotatedAgain = recreateActivity()
        rotatedAgain.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        rotatedAgain.shows("às 14:00")
        settle()
        assertEquals(
            "após acknowledgeTimeChangeNotice(T1), a 2ª rotação não pode reler o banco via pendingDbAcknowledge",
            0,
            hook.outsideTxReads.get(),
        )
        hook.watchOutsideTxReads.set(false)

        appointmentsFlow.value = listOf(apptT2)
        settle()
        rotatedAgain.shows("às 16:00")

        rotatedAgain.click("11:00")
        rotatedAgain.click("Confirmar novo horário")

        assertEquals(
            "após rotação, Flow pulando T1 direto para T2 deve permitir gravar 11:00 na hora",
            start11,
            awaitDb({ db.dao().appointment("a1")?.startsAtEpochMs }, { it == start11 }),
        )
        awaitCondition("folha deve fechar após gravar 11:00 sem falso aviso") {
            roots(rotatedAgain).size == 1
        }
        rotatedAgain.doesNotShow(APPOINTMENT_TIME_CHANGED_MESSAGE)
    }
}
