package com.barberflow.app.ui

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.scopedReminderRequestKey
import com.barberflow.app.history.buildHistoryScreenModel
import com.barberflow.app.history.collectHistoryReferencedAppointmentIds
import com.barberflow.app.history.collectHistoryReferencedClientIds
import com.barberflow.app.history.reminderRequestKey
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

class HumanSessionsHistoryTestActivity : ComponentActivity() {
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
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class HumanSessionsAndHistoryPerf0597Test {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val baseDate = LocalDate.of(2026, 12, 20)
    private lateinit var db: AppDatabase
    private val executedSql = CopyOnWriteArrayList<String>()
    private var controller: ActivityController<HumanSessionsHistoryTestActivity>? = null
    private var previousAnimatorScale = 1f

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        previousAnimatorScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        // Com loadScoped suspenso em gate.await(), o LinearProgressIndicator indeterminado anima sem fim se a escala != 0f.
        preparaTrava(context, semAnimacao = true)
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean("completed", true).commit()
        executedSql.clear()
        db = buildTrackedDb(context, executedSql)
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        HumanSessionsHistoryTestActivity.contentProvider = null
        db.close()
        Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            previousAnimatorScale,
        )
        confereTrava()
    }

    private fun buildTrackedDb(context: Context, log: CopyOnWriteArrayList<String>): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ -> log.add(sql) },
                Executor { it.run() },
            )
            .build()
            .also { it.openHelper.writableDatabase }

    private fun normalizeSql(sql: String): String =
        sql.trim().replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)

    private fun queryPlanDetails(database: SupportSQLiteDatabase, sql: String): String =
        database.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            buildString {
                while (cursor.moveToNext()) {
                    if (isNotEmpty()) append('\n')
                    append(cursor.getString(3))
                }
            }
        }

    private fun epochMs(date: LocalDate, time: LocalTime): Long =
        LocalDateTime.of(date, time).atZone(zone).toInstant().toEpochMilli()

    private fun session(
        id: String,
        step: String,
        updatedAt: Long,
        clientId: String = "c-$id",
        paused: Boolean = false,
    ): ConversationSessionEntity = ConversationSessionEntity(
        conversationId = id,
        clientId = clientId,
        step = step,
        service = null,
        professional = null,
        date = null,
        time = null,
        paused = paused,
        updatedAt = updatedAt,
        bookingKey = "bk-$id",
    )

    private fun launchContent(content: @Composable () -> Unit): HumanSessionsHistoryTestActivity {
        HumanSessionsHistoryTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(HumanSessionsHistoryTestActivity::class.java).setup()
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
    private fun roots(activity: HumanSessionsHistoryTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: HumanSessionsHistoryTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun HumanSessionsHistoryTestActivity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 200) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun HumanSessionsHistoryTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun HumanSessionsHistoryTestActivity.click(label: String) {
        fun button() = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(label) }
                }
        }
        var found = button()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = button()
        }
        val node = found ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun assertNoUnboundedAppointmentsOrClients(log: List<String>) {
        val normalized = log.map(::normalizeSql)
        val unboundedAppointments = normalized.filter { sql ->
            sql.startsWith("SELECT") && sql.contains("FROM APPOINTMENTS") && !sql.contains("WHERE")
        }
        val unboundedClients = normalized.filter { sql ->
            sql.startsWith("SELECT") && sql.contains("FROM CLIENTS") && !sql.contains("WHERE")
        }
        assertTrue("não deve executar SELECT sem WHERE em appointments: $unboundedAppointments", unboundedAppointments.isEmpty())
        assertTrue("não deve executar SELECT sem WHERE em clients: $unboundedClients", unboundedClients.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `humanConversationsFlow filters only HUMAN orders by updatedAt DESC then conversationId ASC and uses index`() = runBlocking {
        val dao = db.dao()
        dao.saveConversations(
            listOf(
                session("s-start", "START", updatedAt = 500L),
                session("s-service", "SERVICE", updatedAt = 600L),
                session("s-complete", "COMPLETE", updatedAt = 700L),
                session("h-b", "HUMAN", updatedAt = 200L),
                session("h-a", "HUMAN", updatedAt = 200L),
                session("h-newest", "HUMAN", updatedAt = 900L),
            ),
        )

        assertEquals(
            listOf("h-newest", "h-a", "h-b"),
            dao.humanConversationsFlow().first().map { it.conversationId },
        )
        assertEquals(
            listOf("h-newest", "h-a", "h-b"),
            OperationalDataFlows.from(db).conversations().first().map { it.conversationId },
        )
        assertEquals(6, dao.conversations().first().size)

        val plan = queryPlanDetails(
            db.openHelper.readableDatabase,
            "SELECT * FROM conversation_sessions WHERE step = 'HUMAN' ORDER BY updatedAt DESC,conversationId",
        )
        assertTrue("plano deve usar index_conversation_sessions_step; veio: $plan", plan.contains("index_conversation_sessions_step"))
        assertFalse("plano não deve varrer tabela inteira; veio: $plan", plan.contains("SCAN"))
    }

    @Test(timeout = 30_000)
    fun `futureConfirmedAppointmentsStartingAfter filters boundary cancelled and orders using index`() = runBlocking {
        val dao = db.dao()
        val now = epochMs(baseDate, LocalTime.of(14, 0))
        dao.insertAppointments(
            listOf(
                AppointmentEntity("a-past", "c1", "p1", "s1", now - 60_000L, now + 60_000L, "CONFIRMED"),
                AppointmentEntity("a-exact-now", "c1", "p1", "s1", now, now + 1_800_000L, "CONFIRMED"),
                AppointmentEntity("a-cancelled", "c1", "p1", "s1", now + 60_000L, now + 1_860_000L, "CANCELLED"),
                AppointmentEntity("a-tie-b", "c1", "p1", "s1", now + 120_000L, now + 1_920_000L, "CONFIRMED"),
                AppointmentEntity("a-tie-a", "c1", "p1", "s1", now + 120_000L, now + 1_920_000L, "CONFIRMED"),
                AppointmentEntity("a-later", "c1", "p1", "s1", now + 240_000L, now + 2_040_000L, "CONFIRMED"),
            ),
        )

        assertEquals(
            listOf("a-tie-a", "a-tie-b", "a-later"),
            dao.futureConfirmedAppointmentsStartingAfter(now).map { it.id },
        )
        assertEquals(
            listOf("a-tie-a", "a-tie-b"),
            dao.futureConfirmedAppointmentsStartingAfter(now, limit = 2).map { it.id },
        )
        assertTrue(dao.futureConfirmedAppointmentsStartingAfter(now + 1_000_000L).isEmpty())

        val plan = queryPlanDetails(
            db.openHelper.readableDatabase,
            "SELECT * FROM appointments WHERE status='CONFIRMED' AND startsAtEpochMs > $now ORDER BY startsAtEpochMs,id LIMIT 101",
        )
        assertTrue(
            "plano deve usar index_appointments_status_startsAtEpochMs_endsAtEpochMs; veio: $plan",
            plan.contains("index_appointments_status_startsAtEpochMs_endsAtEpochMs"),
        )
        assertFalse("plano não deve varrer tabela inteira; veio: $plan", plan.contains("SCAN"))
    }

    @Test(timeout = 30_000)
    fun `appointmentsByIds and clientsByIds handle empty missing duplicates and over 500 chunked ids`() = runBlocking {
        val dao = db.dao()
        val now = epochMs(baseDate, LocalTime.of(14, 0))
        val clients = (1..550).map { idx -> ClientEntity("c-$idx", "Cliente $idx", "3499000$idx") }
        val appointments = (1..550).map { idx ->
            val start = now + idx * 60_000L
            AppointmentEntity("a-$idx", "c-$idx", "p1", "s1", start, start + 30_000L, "CONFIRMED")
        }
        dao.saveClients(clients)
        dao.insertAppointments(appointments)

        assertTrue(dao.appointmentsByIds(emptyList()).isEmpty())
        assertTrue(dao.clientsByIds(emptyList()).isEmpty())
        assertTrue(dao.appointmentsByIds(listOf("missing-a")).isEmpty())
        assertTrue(dao.clientsByIds(listOf("missing-c")).isEmpty())

        val allAppointmentIds = appointments.map { it.id }
        val allClientIds = clients.map { it.id }
        assertEquals(550, allAppointmentIds.chunked(500).flatMap { dao.appointmentsByIds(it) }.size)
        assertEquals(550, allClientIds.chunked(500).flatMap { dao.clientsByIds(it) }.size)

        executedSql.clear()
        val defaultFlows = HistoryDataFlows.from(db)
        val (defaultScopedAppointments, defaultScopedClients) =
            requireNotNull(defaultFlows.loadScoped)(emptyList(), emptyList(), now)
        assertEquals(101, defaultScopedAppointments.size)
        assertEquals(101, defaultScopedClients.size)
        assertNoUnboundedAppointmentsOrClients(executedSql)

        executedSql.clear()
        val flows = HistoryDataFlows.from(db, futureAppointmentsLimit = 600)
        val (scopedAppointments, scopedClients) = requireNotNull(flows.loadScoped)(emptyList(), emptyList(), now)
        assertEquals(550, scopedAppointments.size)
        assertEquals(550, scopedClients.size)
        assertNoUnboundedAppointmentsOrClients(executedSql)
        val clientInQueries = executedSql.map(::normalizeSql).count {
            it.startsWith("SELECT") && it.contains("FROM CLIENTS WHERE ID IN")
        }
        assertEquals("550 IDs devem ser buscados em 2 lotes de até 500", 2, clientInQueries)
    }

    @Test(timeout = 30_000)
    fun `collectHistoryReferenced helpers match edge cases for direct audit missing appointment and scoped reminder`() {
        val now = epochMs(baseDate, LocalTime.of(14, 0))
        val futureApt = AppointmentEntity("a-fut", "c-new", "p1", "s1", now + 3_600_000L, now + 5_400_000L, "CONFIRMED")
        val pastApt = AppointmentEntity("a-past", "c-past", "p1", "s1", now - 3_600_000L, now - 1_800_000L, "CONFIRMED")
        val scopedKey = scopedReminderRequestKey(reminderRequestKey("a-fut", now + 600_000L), "c-old", futureApt.startsAtEpochMs)
        val reminders = listOf(
            ReminderEntity("r-scoped", "a-fut", now + 600_000L, "DONE", scopedKey, futureApt.startsAtEpochMs),
            ReminderEntity("r-missing-apt", "a-missing", now + 600_000L, "CANCELLED", scopedReminderRequestKey("k", "c-ignored", now), now),
        )
        val events = listOf(
            AuditEventEntity("e-direct", "BOOKED", "a-ignored", now - 1_000L, clientId = "c-direct"),
            AuditEventEntity("e-legacy", "RESCHEDULED", "a-past", now - 2_000L, clientId = null),
            AuditEventEntity("e-none", "CANCELLED", null, now - 3_000L, clientId = null),
        )

        assertEquals(
            setOf("a-fut", "a-missing", "a-past"),
            collectHistoryReferencedAppointmentIds(reminders, events),
        )
        assertEquals(
            setOf("c-new", "c-old", "c-direct", "c-past"),
            collectHistoryReferencedClientIds(
                visibleReminders = reminders,
                visibleEvents = events,
                appointmentsById = mapOf("a-fut" to futureApt, "a-past" to pastApt),
                futureAppointments = listOf(futureApt),
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `loadScoped produces exact same HistoryScreenModel as full table load including over 100 cap`() = runBlocking {
        val dao = db.dao()
        val now = epochMs(baseDate, LocalTime.of(14, 0))
        val cNew = ClientEntity("c-new", "Alice Atual", "34991110001")
        val cOld = ClientEntity("c-old", "Bruno Anterior", "34991110002")
        val cPast = ClientEntity("c-past", "Clara Passado", "34991110003")
        val cDirect = ClientEntity("c-direct", "Diego Direto", "34991110004")
        val cUnused = ClientEntity("c-unused", "Elena Sem Uso", "34991110005")
        dao.saveClients(listOf(cNew, cOld, cPast, cDirect, cUnused))

        val aFuture = AppointmentEntity("a-fut", "c-new", "p1", "s1", now + 7_200_000L, now + 9_000_000L, "CONFIRMED")
        val aExact = AppointmentEntity("a-exact", "c-unused", "p1", "s1", now, now + 1_800_000L, "CONFIRMED")
        val aCancelled = AppointmentEntity("a-canc", "c-unused", "p1", "s1", now + 3_600_000L, now + 5_400_000L, "CANCELLED")
        val aPast = AppointmentEntity("a-past", "c-past", "p1", "s1", now - 7_200_000L, now - 5_400_000L, "CONFIRMED")
        val aMissingClient = AppointmentEntity("a-no-cli", "c-missing", "p1", "s1", now + 10_800_000L, now + 12_600_000L, "CONFIRMED")
        dao.insertAppointments(listOf(aFuture, aExact, aCancelled, aPast, aMissingClient))

        val due = now + 600_000L
        val scopedKey = scopedReminderRequestKey(reminderRequestKey("a-fut", due), "c-old", aFuture.startsAtEpochMs)
        val reminders = listOf(
            ReminderEntity("r-scoped", "a-fut", due, "DONE", scopedKey, aFuture.startsAtEpochMs),
            ReminderEntity("r-past", "a-past", now - 3_600_000L, "PENDING", reminderRequestKey("a-past", now - 3_600_000L)),
            ReminderEntity("r-missing-apt", "a-gone", due, "CANCELLED", "req-gone"),
        ) + (1..102).map { idx ->
            ReminderEntity("r-extra-$idx", "a-past", now + idx * 1_000L, "PENDING", "req-extra-$idx")
        }

        val audit = (1..102).map { idx ->
            AuditEventEntity("e-extra-$idx", "BOOKED", "a-past", now - (200 - idx) * 1_000L, clientId = null)
        } + listOf(
            AuditEventEntity("e-direct", "BOOKED", "a-exact", now + 2_000L, clientId = "c-direct"),
            AuditEventEntity("e-legacy", "CLIENT_CHANGED", "a-past", now + 1_000L, clientId = null),
            AuditEventEntity("e-no-apt", "CANCELLED", null, now + 500L, clientId = null),
        )

        val expected = buildHistoryScreenModel(
            appointments = dao.appointments().first(),
            reminders = reminders,
            audit = audit,
            clients = dao.clients().first(),
            nowEpochMs = now,
            zone = zone,
        )

        executedSql.clear()
        val (scopedAppointments, scopedClients) = requireNotNull(HistoryDataFlows.from(db).loadScoped)(reminders, audit, now)
        val actual = buildHistoryScreenModel(
            appointments = scopedAppointments,
            reminders = reminders,
            audit = audit,
            clients = scopedClients,
            nowEpochMs = now,
            zone = zone,
        )

        assertEquals(expected, actual)
        assertTrue(actual.hasMoreReminders)
        assertTrue(actual.hasMoreEvents)
        assertFalse("cliente não referenciado não deve ser carregado", scopedClients.any { it.id == "c-unused" })
        assertNoUnboundedAppointmentsOrClients(executedSql)
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel queries are scoped renders legacy and scoped relations and reacts to client rename`() {
        val now = System.currentTimeMillis()
        val futureStart = now + 3L * 86_400_000L
        val pastStart = now - 3L * 86_400_000L
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_000L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveClient(ClientEntity("c-new", "Alice Atual", "34991110001"))
            db.dao().saveClient(ClientEntity("c-old", "Bruno Antigo", "34991110002"))
            db.dao().saveClient(ClientEntity("c-past", "Clara Inicial", "34991110003"))
            db.dao().saveClient(ClientEntity("c-direct", "Diego Direto", "34991110004"))
            db.dao().saveClient(ClientEntity("c-unrelated", "Zoe Isolada", "34991110005"))
            db.dao().insertAppointments(
                listOf(
                    AppointmentEntity("a-fut", "c-new", "p1", "s1", futureStart, futureStart + 1_800_000L, "CONFIRMED"),
                    AppointmentEntity("a-past", "c-past", "p1", "s1", pastStart, pastStart + 1_800_000L, "CONFIRMED"),
                    AppointmentEntity("a-unrelated", "c-unrelated", "p1", "s1", pastStart - 3_600_000L, pastStart - 1_800_000L, "CONFIRMED"),
                ),
            )
            val scopedKey = scopedReminderRequestKey(reminderRequestKey("a-fut", futureStart - 1_800_000L), "c-old", futureStart)
            db.dao().insertReminder(ReminderEntity("r-scoped", "a-fut", futureStart - 1_800_000L, "DONE", scopedKey, futureStart))
            db.dao().insertReminder(ReminderEntity("r-past", "a-past", now + 600_000L, "PENDING", reminderRequestKey("a-past", now + 600_000L)))
            db.dao().insertAuditEvent(AuditEventEntity("e-legacy", "RESCHEDULED", "a-past", now - 60_000L, clientId = null))
            db.dao().insertAuditEvent(AuditEventEntity("e-direct", "BOOKED", "a-unrelated", now - 30_000L, clientId = "c-direct"))
        }

        executedSql.clear()
        val activity = launchContent { ScreenColumn { OperationsHistoryPanel(db = db) } }
        activity.shows("Lembretes e histórico", "Bruno Antigo", "Clara Inicial", "2 registros")
        activity.doesNotShow("Zoe Isolada")

        activity.click("Histórico")
        activity.shows("Diego Direto", "Clara Inicial", "Horário remarcado", "Horário marcado")
        activity.doesNotShow("Zoe Isolada")

        assertNoUnboundedAppointmentsOrClients(executedSql)
        val normalized = executedSql.map(::normalizeSql)
        assertTrue(
            "deve consultar futuros usando status='CONFIRMED' e startsAtEpochMs >: $normalized",
            normalized.any { it.contains("SELECT * FROM APPOINTMENTS WHERE STATUS='CONFIRMED' AND STARTSATEPOCHMS >") },
        )
        assertTrue(
            "deve consultar appointments/clients por WHERE id IN: $normalized",
            normalized.any { it.contains("WHERE ID IN") },
        )

        // Renomeação reativa na tabela clients deve atualizar o painel via invalidationTrackerFlow.
        runBlocking {
            db.dao().saveClient(ClientEntity("c-past", "Clara Renomeada", "34991110003"))
        }
        activity.shows("Clara Renomeada")
        activity.doesNotShow("Clara Inicial")
        assertNoUnboundedAppointmentsOrClients(executedSql)

        // Cancelar o único horário futuro atualiza o seletor reativamente via invalidationTrackerFlow("appointments").
        runBlocking {
            val current = requireNotNull(db.dao().appointment("a-fut"))
            db.dao().updateAppointment(current.copy(status = "CANCELLED"))
        }
        activity.shows("Marque um horário futuro para criar um lembrete.")
        assertNoUnboundedAppointmentsOrClients(executedSql)
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel scoped path shows HistoryErrorCard on SQLiteException and recovers on retry`() {
        val now = System.currentTimeMillis()
        runBlocking {
            db.dao().insertAuditEvent(AuditEventEntity("e1", "BOOKED", null, now - 10_000L))
        }
        val shouldFail = AtomicBoolean(true)
        val baseFlows = HistoryDataFlows.from(db)
        val flows = HistoryDataFlows(
            appointments = baseFlows.appointments,
            displayReminders = baseFlows.displayReminders,
            auditEvents = baseFlows.auditEvents,
            clients = baseFlows.clients,
            settings = baseFlows.settings,
            tableInvalidations = baseFlows.tableInvalidations,
            loadScoped = { reminders, audit, effectiveNow ->
                if (shouldFail.get()) throw SQLiteException("disk I/O error")
                requireNotNull(baseFlows.loadScoped)(reminders, audit, effectiveNow)
            },
        )

        val activity = launchContent { ScreenColumn { OperationsHistoryPanel(db = db, dataFlows = flows) } }
        activity.shows(
            "Lembretes e histórico",
            "Não deu para ler os lembretes agora. Nada foi alterado.",
            "Tentar de novo",
        )
        activity.doesNotShow("Lembretes de hoje e próximos", "Histórico")

        shouldFail.set(false)
        activity.click("Tentar de novo")
        activity.shows("Lembretes de hoje e próximos", "Histórico", "1 registro")
        activity.doesNotShow("Não deu para ler os lembretes agora. Nada foi alterado.")
    }

    @Test(timeout = 30_000)
    fun `OperationsHistoryPanel rethrows CancellationException in loadScoped without showing error card`() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val cancelledCaught = AtomicBoolean(false)
        val invalidations = MutableStateFlow(Unit)
        val flows = HistoryDataFlows(
            appointments = { flowOf(emptyList()) },
            displayReminders = { flowOf(emptyList()) },
            auditEvents = { flowOf(emptyList()) },
            clients = { flowOf(emptyList()) },
            settings = { flowOf(null) },
            tableInvalidations = { invalidations },
            loadScoped = { _, _, _ ->
                started.complete(Unit)
                try {
                    gate.await()
                    emptyList<AppointmentEntity>() to emptyList<ClientEntity>()
                } catch (cancelled: CancellationException) {
                    cancelledCaught.set(true)
                    throw cancelled
                }
            },
        )

        val activity = launchContent { ScreenColumn { OperationsHistoryPanel(db = db, dataFlows = flows) } }
        runBlocking { withTimeout(5_000L) { started.await() } }
        activity.doesNotShow("Não deu para ler os lembretes agora. Nada foi alterado.")
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        assertTrue("CancellationException precisa propagar no cancelamento do painel", cancelledCaught.get())
    }

    @Test(timeout = 30_000)
    fun `OperationalApp uses humanConversationsFlow and ignores non-HUMAN session changes`() {
        val now = System.currentTimeMillis()
        runBlocking {
            db.dao().saveClient(ClientEntity("c-human", "Mariana Espera", "34992220001"))
            db.dao().saveClient(ClientEntity("c-bot", "Pedro Robo", "34992220002"))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity("wa:h1", "Mariana", "c-human", paused = false, lastSeenAt = now),
            )
            db.dao().saveMessagingBinding(
                MessagingBindingEntity("wa:b1", "Pedro", "c-bot", paused = false, lastSeenAt = now),
            )
            db.dao().saveConversations(
                listOf(
                    session("wa:h1", "HUMAN", updatedAt = now - 1_000L, clientId = "c-human"),
                    session("wa:b1", "SERVICE", updatedAt = now, clientId = "c-bot"),
                ),
            )
        }

        executedSql.clear()
        val activity = launchContent {
            OperationalApp(
                db = db,
                initialState = AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)),
            )
        }
        activity.shows("Clientes", "Esperando atendimento (1)", "Mariana Espera")

        val normalized = executedSql.map(::normalizeSql)
        assertTrue(
            "OperationalApp deve ler somente sessões HUMAN: $normalized",
            normalized.any { it.contains("FROM CONVERSATION_SESSIONS WHERE STEP = 'HUMAN'") },
        )
        assertTrue(
            "OperationalApp não deve varrer conversation_sessions sem WHERE step = 'HUMAN': $normalized",
            normalized.none { it.startsWith("SELECT * FROM CONVERSATION_SESSIONS ORDER BY") },
        )

        runBlocking {
            db.dao().saveConversation(session("wa:b1", "REVIEW", updatedAt = now + 5_000L, clientId = "c-bot"))
        }
        settle()
        activity.shows("Esperando atendimento (1)", "Mariana Espera")
        activity.doesNotShow("Esperando atendimento (2)", "Pedro Robo pediu")
    }
}
