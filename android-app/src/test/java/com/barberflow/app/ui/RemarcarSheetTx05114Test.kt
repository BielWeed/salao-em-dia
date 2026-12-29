package com.barberflow.app.ui

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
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
import com.barberflow.app.agenda.CANCEL_NOT_FOUND_MESSAGE
import com.barberflow.app.agenda.RESCHEDULE_CANCELLED_OR_MISSING_MESSAGE
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.formatRescheduleSuccessMessage
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ReminderStore
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class RemarcarSheetTx05114Test {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 12)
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

    private class QueryHoldGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class DbQueryHook {
        val appointmentSelectCount = AtomicInteger(0)
        val pendingReminderCountQueries = AtomicInteger(0)
        val failOutsideTxAppointmentReads = AtomicInteger(0)
        val outsideTxFailedReads = AtomicInteger(0)
        val outsideTxSucceededReads = AtomicInteger(0)
        val gateOutsideTxFailureAfterRescheduleTx = AtomicBoolean(false)
        val afterRescheduleTxFinished = AtomicBoolean(false)
        val activeHoldGate = AtomicReference<QueryHoldGate?>()
        val releaseLatches = ConcurrentLinkedQueue<CountDownLatch>()

        fun armHoldGate(): QueryHoldGate = QueryHoldGate().also {
            releaseLatches.add(it.release)
            activeHoldGate.set(it)
        }

        fun releaseHoldGate(gate: QueryHoldGate) {
            activeHoldGate.compareAndSet(gate, null)
            gate.release.countDown()
        }

        fun releaseAll() {
            activeHoldGate.getAndSet(null)?.release?.countDown()
            releaseLatches.forEach { it.countDown() }
            releaseLatches.clear()
        }

        fun resetCounters() {
            appointmentSelectCount.set(0)
            pendingReminderCountQueries.set(0)
            failOutsideTxAppointmentReads.set(0)
            outsideTxFailedReads.set(0)
            outsideTxSucceededReads.set(0)
            gateOutsideTxFailureAfterRescheduleTx.set(false)
            afterRescheduleTxFinished.set(false)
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
        hook.releaseAll()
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
                "toString" -> "RemarcarSheetTx05114HookedOpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase, queryHook: DbQueryHook): SupportSQLiteDatabase {
        val inTxDepth = ThreadLocal.withInitial { 0 }
        val txSawAppointmentSelect = ThreadLocal.withInitial { false }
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
                    val depth = inTxDepth.get() ?: 0
                    if (depth == 0) txSawAppointmentSelect.set(false)
                    inTxDepth.set(depth + 1)
                    result
                }
                "endTransaction" -> {
                    try {
                        invokeTarget(delegate, method, args)
                    } finally {
                        val depth = (inTxDepth.get() ?: 0) - 1
                        if (depth <= 0) {
                            inTxDepth.set(0)
                            if (txSawAppointmentSelect.get() == true) {
                                txSawAppointmentSelect.set(false)
                                queryHook.afterRescheduleTxFinished.set(true)
                            }
                        } else {
                            inTxDepth.set(depth)
                        }
                    }
                }
                "query" -> {
                    val sql = when (val first = args?.firstOrNull()) {
                        is SupportSQLiteQuery -> first.sql
                        is String -> first
                        else -> ""
                    }
                    if (sql.contains("COUNT(*)", ignoreCase = true) && sql.contains("FROM reminders", ignoreCase = true)) {
                        queryHook.pendingReminderCountQueries.incrementAndGet()
                    }
                    if (sql.contains("SELECT", ignoreCase = true) && sql.contains("FROM appointments WHERE id", ignoreCase = true)) {
                        queryHook.appointmentSelectCount.incrementAndGet()
                        val depth = inTxDepth.get() ?: 0
                        if (depth > 0) {
                            txSawAppointmentSelect.set(true)
                            val gate = if (Looper.myLooper() != Looper.getMainLooper()) {
                                queryHook.activeHoldGate.get()
                            } else {
                                null
                            }
                            if (gate != null &&
                                queryHook.activeHoldGate.compareAndSet(gate, null)
                            ) {
                                gate.entered.countDown()
                                gate.release.segura()
                            }
                        } else {
                            val gated = !queryHook.gateOutsideTxFailureAfterRescheduleTx.get() ||
                                queryHook.afterRescheduleTxFinished.get()
                            if (gated && queryHook.failOutsideTxAppointmentReads.get() > 0) {
                                val remaining = queryHook.failOutsideTxAppointmentReads.decrementAndGet()
                                if (remaining >= 0) {
                                    queryHook.outsideTxFailedReads.incrementAndGet()
                                    throw SQLiteException("transient appointment read failure")
                                }
                            }
                            if (gated) {
                                queryHook.outsideTxSucceededReads.incrementAndGet()
                            }
                        }
                    }
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "RemarcarSheetTx05114HookedDatabase"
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
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { expected in it }
        } ?: error("nenhum botão com descrição contendo '$expected' na tela; tem: ${descriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$expected' recusou o toque" }
        settle()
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

    private fun RemarcarSheetBusyTestActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun seedBase(
        appointments: List<AppointmentEntity>,
        extraClients: List<ClientEntity> = emptyList(),
    ): OperationalDataFlows {
        val client1 = ClientEntity("c1", "Davi Moura", "34991112222")
        val clients = listOf(client1) + extraClients
        val pro = ProfessionalEntity("p1", "Sérgio")
        val service = ServiceEntity("s1", "Corte social", 30, 5_000L)
        val wh = WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)
        runBlocking {
            clients.forEach { db.dao().saveClient(it) }
            db.dao().saveProfessional(pro)
            db.dao().saveService(service)
            db.dao().saveWorkingHours(wh)
            appointments.forEach { db.dao().insertAppointment(it) }
        }
        return OperationalDataFlows(
            services = { MutableStateFlow(listOf(service)) },
            professionals = { MutableStateFlow(listOf(pro)) },
            clients = { MutableStateFlow(clients) },
            appointments = { MutableStateFlow(appointments) },
            workingHours = { MutableStateFlow(listOf(wh)) },
            timeBlocks = { MutableStateFlow(emptyList()) },
            messagingBindings = { MutableStateFlow(emptyList()) },
            settings = { MutableStateFlow(null) },
        )
    }

    @Test(timeout = 30_000)
    fun `reschedule uses transactional cancelled reminder count without external pendingReminderCount query`() {
        val client2 = ClientEntity("c2", "Osvaldo Melo", "34993334444")
        val appt1 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val appt2 = AppointmentEntity("a2", "c2", "p1", "s1", start15, start15 + duration, "CONFIRMED")
        val flows = seedBase(listOf(appt1, appt2), extraClients = listOf(client2))
        val pendingA1 = runBlocking {
            ReminderStore(db).create("a1", start14 - 30 * 60_000L, "req-a1", fakeNow)!!
        }
        val doneA2 = runBlocking {
            val created = ReminderStore(db).create("a2", start15 - 30 * 60_000L, "req-a2", fakeNow)!!
            assertTrue(ReminderStore(db).markDone(created.id))
            created
        }
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        // 1) Com lembrete PENDING cancelado na própria transação: exibe aviso de lembrete cancelado sem query prévia.
        hook.resetCounters()
        val activity1 = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity1.showsInDescription("Davi Moura")
        activity1.clickByDescriptionContaining("Davi Moura")
        activity1.click("Remarcar horário")
        activity1.click("10:00")
        activity1.click("Confirmar novo horário")

        assertEquals(start10, awaitDb({ db.dao().appointment("a1")?.startsAtEpochMs }, { it == start10 }))
        activity1.shows(formatRescheduleSuccessMessage(cancelledPendingReminder = true))
        assertEquals(
            "RemarcarSheet não pode consultar pendingReminderCount fora da transação",
            0,
            hook.pendingReminderCountQueries.get(),
        )
        assertEquals("CANCELLED", runBlocking { db.dao().reminder(pendingA1.id)?.status })

        // 2) Só lembrete DONE: mensagem comum sem aviso de cancelamento de lembrete.
        hook.resetCounters()
        val activity2 = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity2.showsInDescription("Osvaldo Melo")
        activity2.clickByDescriptionContaining("Osvaldo Melo")
        activity2.click("Remarcar horário")
        activity2.click("11:00")
        activity2.click("Confirmar novo horário")

        assertEquals(start11, awaitDb({ db.dao().appointment("a2")?.startsAtEpochMs }, { it == start11 }))
        activity2.shows(formatRescheduleSuccessMessage(cancelledPendingReminder = false))
        activity2.doesNotShow(formatRescheduleSuccessMessage(cancelledPendingReminder = true))
        assertEquals(0, hook.pendingReminderCountQueries.get())
        assertEquals("DONE", runBlocking { db.dao().reminder(doneA2.id)?.status })
    }

    @Test(timeout = 30_000)
    fun `reschedule closes sheet with faithful warning when cancelled or deleted concurrently and keeps unavailable for conflict`() {
        val appt = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val flows = seedBase(listOf(appt))
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
        val missingOrCancelledMessage = "Este agendamento foi cancelado ou não existe mais. Confira a agenda."
        val unavailableMessage = "Horário indisponível; agendamento original preservado."

        // 1) Conflito enquanto a1 segue CONFIRMED -> mantém folha aberta com "Horário indisponível...".
        val conflictActivity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        conflictActivity.showsInDescription("Davi Moura")
        conflictActivity.clickByDescriptionContaining("Davi Moura")
        conflictActivity.click("Remarcar horário")
        conflictActivity.click("10:00")
        runBlocking {
            db.dao().insertAppointment(
                AppointmentEntity("a-conflict", "c1", "p1", "s1", start10, start10 + duration, "CONFIRMED"),
            )
        }
        conflictActivity.click("Confirmar novo horário")
        conflictActivity.mostraSoNaFolha(unavailableMessage)
        conflictActivity.doesNotShow(missingOrCancelledMessage, "Agendamento atualizado.")
        assertEquals(start14, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })
        db.openHelper.writableDatabase.execSQL("DELETE FROM appointments WHERE id = 'a-conflict'")

        // 2) Cancelado em paralelo -> fecha folha e avisa fielmente.
        val cancelRaceActivity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        cancelRaceActivity.showsInDescription("Davi Moura")
        cancelRaceActivity.clickByDescriptionContaining("Davi Moura")
        cancelRaceActivity.click("Remarcar horário")
        cancelRaceActivity.click("10:00")
        runBlocking { assertTrue(BookingStore(db).cancel("a1")) }
        cancelRaceActivity.click("Confirmar novo horário")
        awaitCondition("folha deve fechar quando o agendamento foi cancelado em paralelo") {
            roots(cancelRaceActivity).size == 1
        }
        cancelRaceActivity.shows(missingOrCancelledMessage)
        cancelRaceActivity.doesNotShow(unavailableMessage, "Agendamento atualizado.")
        assertEquals("CANCELLED", runBlocking { db.dao().appointment("a1")?.status })

        // 3) Apagado em paralelo -> fecha folha e avisa fielmente.
        runBlocking { db.dao().updateAppointment(appt) }
        val deleteRaceActivity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        deleteRaceActivity.showsInDescription("Davi Moura")
        deleteRaceActivity.clickByDescriptionContaining("Davi Moura")
        deleteRaceActivity.click("Remarcar horário")
        deleteRaceActivity.click("10:00")
        db.openHelper.writableDatabase.execSQL("DELETE FROM appointments WHERE id = 'a1'")
        deleteRaceActivity.click("Confirmar novo horário")
        awaitCondition("folha deve fechar quando o agendamento foi apagado em paralelo") {
            roots(deleteRaceActivity).size == 1
        }
        deleteRaceActivity.shows(missingOrCancelledMessage)
        deleteRaceActivity.doesNotShow(unavailableMessage, "Agendamento atualizado.")
        assertNull(runBlocking { db.dao().appointment("a1") })
    }

    @Test(timeout = 30_000)
    fun `cancel uses CancelResult without external reread and keeps sheet open on transient SQLite error`() {
        val appt14 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val appt16 = appt14.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
        val flows = seedBase(listOf(appt14))
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        // 1) Horário mudou antes de cancelar -> apenas 1 SELECT (dentro da TX), folha continua aberta com aviso.
        val timeChangedActivity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        timeChangedActivity.showsInDescription("Davi Moura")
        timeChangedActivity.clickByDescriptionContaining("Davi Moura")
        timeChangedActivity.click("Cancelar agendamento")
        timeChangedActivity.shows("Confirmar cancelamento")
        runBlocking { db.dao().updateAppointment(appt16) }
        hook.resetCounters()
        timeChangedActivity.click("Confirmar cancelamento")
        timeChangedActivity.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        timeChangedActivity.doesNotShow("Agendamento não encontrado. Confira a agenda.", "Agendamento cancelado.")
        assertEquals("cancelWithResult não deve fazer releitura externa", 1, hook.appointmentSelectCount.get())
        val afterTimeChanged = runBlocking { db.dao().appointment("a1") }
        assertEquals("CONFIRMED", afterTimeChanged?.status)
        assertEquals(start16, afterTimeChanged?.startsAtEpochMs)

        // 2) Falha transitória na TX de cancelamento -> mostra erro de gravação e nunca diz "não encontrado".
        runBlocking { db.dao().updateAppointment(appt14) }
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_cancel_tx05114 BEFORE UPDATE ON appointments BEGIN SELECT RAISE(ABORT, 'forced'); END",
        )
        try {
            val errorActivity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
            errorActivity.showsInDescription("Davi Moura")
            errorActivity.clickByDescriptionContaining("Davi Moura")
            errorActivity.click("Cancelar agendamento")
            errorActivity.shows("Confirmar cancelamento")
            errorActivity.click("Confirmar cancelamento")
            errorActivity.mostraSoNaFolha("Não foi possível salvar. Seus dados anteriores foram preservados.")
            errorActivity.doesNotShow("Agendamento não encontrado. Confira a agenda.", "Agendamento cancelado.")
            assertEquals("CONFIRMED", runBlocking { db.dao().appointment("a1")?.status })
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_cancel_tx05114")
        }
    }

    @Test(timeout = 30_000)
    fun `changeClient uses transactional currentStartsAtEpochMs without external reread and allows retry after sync`() {
        val appt14 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val appt16 = appt14.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
        val appointmentsFlow = MutableStateFlow(listOf(appt14))
        val client2 = ClientEntity("c2", "Pedro Alves", "34992223333")
        val baseFlows = seedBase(listOf(appt14), extraClients = listOf(client2))
        val flows = OperationalDataFlows(
            services = baseFlows.services,
            professionals = baseFlows.professionals,
            clients = baseFlows.clients,
            appointments = { appointmentsFlow },
            workingHours = baseFlows.workingHours,
            timeBlocks = baseFlows.timeBlocks,
            messagingBindings = baseFlows.messagingBindings,
            settings = baseFlows.settings,
        )
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        val activity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity.showsInDescription("Davi Moura")
        activity.clickByDescriptionContaining("Davi Moura")
        activity.click("Trocar cliente")
        activity.click("Pedro Alves")
        activity.shows("Passar horário")
        runBlocking { db.dao().updateAppointment(appt16) }
        hook.resetCounters()
        activity.click("Passar horário")

        activity.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        assertEquals("changeClient não deve fazer releitura externa", 1, hook.appointmentSelectCount.get())
        assertEquals("c1", runBlocking { db.dao().appointment("a1")?.clientId })

        appointmentsFlow.value = listOf(appt16)
        settle()
        activity.click("Pedro Alves")
        activity.click("Passar horário")

        assertEquals("c2", awaitDb({ db.dao().appointment("a1")?.clientId }, { it == "c2" }))
        awaitCondition("folha deve fechar após concluir a troca sincronizada") { roots(activity).size == 1 }
    }

    @Test(timeout = 30_000)
    fun `post-rotation pendingDbAcknowledge survives transient read failure and acknowledges once updated flow arrives`() {
        val appt14 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val appt16 = appt14.copy(startsAtEpochMs = start16, endsAtEpochMs = start16 + duration)
        val appointmentsFlow = MutableStateFlow(listOf(appt14))
        val baseFlows = seedBase(listOf(appt14))
        val flows = OperationalDataFlows(
            services = baseFlows.services,
            professionals = baseFlows.professionals,
            clients = baseFlows.clients,
            appointments = { appointmentsFlow },
            workingHours = baseFlows.workingHours,
            timeBlocks = baseFlows.timeBlocks,
            messagingBindings = baseFlows.messagingBindings,
            settings = baseFlows.settings,
        )
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        val activity = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows) }
        activity.showsInDescription("Davi Moura")
        activity.clickByDescriptionContaining("Davi Moura")
        activity.click("Remarcar horário")
        activity.shows("Confirmar novo horário", "às 14:00", "10:00")
        activity.click("10:00")

        // Banco avança para 16:00 enquanto o Flow ainda exibe 14:00.
        runBlocking { db.dao().updateAppointment(appt16) }
        hook.resetCounters()
        hook.gateOutsideTxFailureAfterRescheduleTx.set(true)
        hook.failOutsideTxAppointmentReads.set(1)

        val rotated: RemarcarSheetBusyTestActivity
        val gate = hook.armHoldGate()
        try {
            activity.click("Confirmar novo horário")
            assertTrue(
                "esperava a remarcação consultar o agendamento na transação",
                gate.entered.await(10, TimeUnit.SECONDS),
            )
            rotated = recreateActivity()
        } finally {
            hook.releaseHoldGate(gate)
        }

        rotated.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)
        awaitCondition("esperava falha transitória na releitura pós-rotação") {
            hook.outsideTxFailedReads.get() == 1
        }
        assertEquals(0, hook.outsideTxSucceededReads.get())
        rotated.mostraSoNaFolha(APPOINTMENT_TIME_CHANGED_MESSAGE)

        // Quando o Flow traz 16:00, pendingDbAcknowledge continua armado, relê o banco com sucesso e libera o 2º toque.
        appointmentsFlow.value = listOf(appt16)
        awaitCondition("esperava nova leitura bem-sucedida após manter pendingDbAcknowledge") {
            hook.outsideTxSucceededReads.get() >= 1
        }
        rotated.shows("às 16:00", APPOINTMENT_TIME_CHANGED_MESSAGE)
        settle()

        rotated.click("Confirmar novo horário")
        assertEquals(
            "após nova leitura bem-sucedida, a segunda confirmação deve gravar 10:00",
            start10,
            awaitDb({ db.dao().appointment("a1")?.startsAtEpochMs }, { it == start10 }),
        )
        awaitCondition("folha deve fechar após gravar 10:00") { roots(rotated).size == 1 }
        rotated.doesNotShow(APPOINTMENT_TIME_CHANGED_MESSAGE)
    }

    @Test(timeout = 30_000)
    fun `rotated terminal reschedule and cancel notices survive stale CONFIRMED flow transitioning to CANCELLED or missing`() {
        val appt14 = AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED")
        val baseFlows = seedBase(listOf(appt14))
        val initialInAgenda = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))

        // 1) Remarcar gira enquanto o Flow segue em CONFIRMED e o banco já está CANCELLED.
        val appointmentsFlow1 = MutableStateFlow(listOf(appt14))
        val flows1 = OperationalDataFlows(
            services = baseFlows.services,
            professionals = baseFlows.professionals,
            clients = baseFlows.clients,
            appointments = { appointmentsFlow1 },
            workingHours = baseFlows.workingHours,
            timeBlocks = baseFlows.timeBlocks,
            messagingBindings = baseFlows.messagingBindings,
            settings = baseFlows.settings,
        )
        val activity1 = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows1) }
        activity1.showsInDescription("Davi Moura")
        activity1.clickByDescriptionContaining("Davi Moura")
        activity1.click("Remarcar horário")
        activity1.click("10:00")
        runBlocking { assertTrue(BookingStore(db).cancel("a1")) }

        val rotated1: RemarcarSheetBusyTestActivity
        val gate1 = hook.armHoldGate()
        try {
            activity1.click("Confirmar novo horário")
            assertTrue(
                "esperava a remarcação consultar o agendamento na transação",
                gate1.entered.await(10, TimeUnit.SECONDS),
            )
            rotated1 = recreateActivity()
        } finally {
            hook.releaseHoldGate(gate1)
        }

        awaitCondition("folha deve fechar após aviso terminal de remarcação no giro") {
            roots(rotated1).size == 1
        }
        rotated1.shows(RESCHEDULE_CANCELLED_OR_MISSING_MESSAGE)
        rotated1.doesNotShow("Horário indisponível; agendamento original preservado.", "Agendamento atualizado.")

        appointmentsFlow1.value = listOf(appt14.copy(status = "CANCELLED"))
        settle()
        rotated1.shows(RESCHEDULE_CANCELLED_OR_MISSING_MESSAGE)

        // 2) Cancelar gira enquanto o Flow segue em CONFIRMED e o banco já apagou o agendamento.
        runBlocking { db.dao().updateAppointment(appt14) }
        val appointmentsFlow2 = MutableStateFlow(listOf(appt14))
        val flows2 = OperationalDataFlows(
            services = baseFlows.services,
            professionals = baseFlows.professionals,
            clients = baseFlows.clients,
            appointments = { appointmentsFlow2 },
            workingHours = baseFlows.workingHours,
            timeBlocks = baseFlows.timeBlocks,
            messagingBindings = baseFlows.messagingBindings,
            settings = baseFlows.settings,
        )
        val activity2 = launch { OperationalApp(db = db, initialState = initialInAgenda, dataFlows = flows2) }
        activity2.showsInDescription("Davi Moura")
        activity2.clickByDescriptionContaining("Davi Moura")
        activity2.click("Cancelar agendamento")
        activity2.shows("Confirmar cancelamento")
        db.openHelper.writableDatabase.execSQL("DELETE FROM appointments WHERE id = 'a1'")

        val rotated2: RemarcarSheetBusyTestActivity
        val gate2 = hook.armHoldGate()
        try {
            activity2.click("Confirmar cancelamento")
            assertTrue(
                "esperava o cancelamento consultar o agendamento na transação",
                gate2.entered.await(10, TimeUnit.SECONDS),
            )
            rotated2 = recreateActivity()
        } finally {
            hook.releaseHoldGate(gate2)
        }

        awaitCondition("folha deve fechar após aviso terminal de cancelamento no giro") {
            roots(rotated2).size == 1
        }
        rotated2.shows(CANCEL_NOT_FOUND_MESSAGE)
        rotated2.doesNotShow("Agendamento cancelado.")

        appointmentsFlow2.value = emptyList()
        settle()
        rotated2.shows(CANCEL_NOT_FOUND_MESSAGE)
    }
}
