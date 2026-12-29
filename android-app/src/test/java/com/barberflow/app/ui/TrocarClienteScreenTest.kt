package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ReminderStore
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.history.reminderRequestKey
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class TrocarClienteScreenTest : ShellHarness() {
    override val semAnimacao = true

    private val zone = ZoneId.of("America/Sao_Paulo")
    private val dayMonthFormatter = DateTimeFormatter.ofPattern("dd/MM", Locale.forLanguageTag("pt-BR"))

    private class QueryGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class GatedApptDb(context: Context) {
        private val activeGate = AtomicReference<QueryGate?>()
        private val allReleases = ConcurrentLinkedQueue<CountDownLatch>()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() == Looper.getMainLooper()) return@QueryCallback
                    val normalized = sql.trimStart()
                    val isApptSelect = normalized.startsWith("SELECT", ignoreCase = true) &&
                        normalized.contains("FROM appointments WHERE id", ignoreCase = true)
                    if (!isApptSelect) return@QueryCallback
                    val gate = activeGate.get() ?: return@QueryCallback
                    if (activeGate.compareAndSet(gate, null)) {
                        gate.entered.countDown()
                        gate.release.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
            .also { it.openHelper.writableDatabase }

        fun armApptSelect(): QueryGate = QueryGate().also {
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

    private fun closeLocalDb(session: GatedApptDb) {
        session.releaseAll()
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ShellTestActivity.database = db
        session.db.close()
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

    private fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    private fun ShellTestActivity.assertLiveRegion(expectedSubstring: String, expectedMode: LiveRegionMode) {
        shows(expectedSubstring)
        val matching = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == expectedMode &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(expectedSubstring) }
                }
        }
        assertNotNull("esperava '$expectedSubstring' com liveRegion=$expectedMode", matching)
    }

    private fun ShellTestActivity.setSearchQuery(value: String) {
        val field = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; tem: ${texts(this)}")
        val ok = field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo de busca recusou '$value'" }
        settle()
    }

    private fun ShellTestActivity.scrollHorizontallyUntilShown(label: String) {
        var tries = 0
        while (texts(this).none { it == label } && tries++ < 20) {
            val row = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: break
            row.config[SemanticsActions.ScrollBy].action!!.invoke(600f, 0f)
            settle()
        }
    }

    private fun ShellTestActivity.topWindowTexts(): List<String> =
        roots(this).last().walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        return condition()
    }

    @Test(timeout = 30_000)
    fun `tapping Trocar cliente, picking another client and confirming moves the appointment in the database`() {
        assumeNotNearMidnight(zone)
        val today = LocalDate.now(zone)
        val start = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val end = start + 1_800_000L
        val expectedDayMonth = today.format(dayMonthFormatter)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, end, "CONFIRMED"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.showsInDescription("Maria")
        activity.clickByDescriptionContaining("Maria")
        activity.shows("Confirmado", "Remarcar horário", "Trocar cliente", "Cancelar agendamento")

        activity.click("Trocar cliente")
        activity.shows("ESCOLHA O CLIENTE", "Maria", "(11) 90000-0001", "atual", "João", "(11) 90000-0002")
        activity.doesNotShow("Buscar por nome")
        assertFalse("dica de busca não deve aparecer com <= 8 clientes", "Buscar por nome" in unmergedTexts(activity))
        assertTrue("o cliente atual precisa aparecer desabilitado", activity.isDisabled("atual"))
        assertTrue("a linha de Maria (atual) precisa estar desabilitada", activity.isDisabled("Maria"))
        assertFalse("outro cliente precisa estar habilitado", activity.isDisabled("João"))

        activity.click("João")
        activity.shows(
            "Passar o horário de $expectedDayMonth às 12:00 de Maria para João?",
            "Cancelar",
            "Passar horário",
        )

        activity.click("Passar horário")
        activity.shows("Horário passado para João.", "João")
        val updated = awaitDb({ db.dao().appointment("a1") }, { it?.clientId == "c2" })
        assertEquals("c2", updated?.clientId)
        assertEquals(start, updated?.startsAtEpochMs)
        assertEquals(end, updated?.endsAtEpochMs)
        assertEquals("p1", updated?.professionalId)
        assertEquals("s1", updated?.serviceId)
        assertEquals("CONFIRMED", updated?.status)
        settle()
        activity.doesNotShow("Passar horário", "Cancelar agendamento")
    }

    @Test(timeout = 30_000)
    fun `tapping Cancelar in the confirmation dialog keeps the original client unchanged`() {
        assumeNotNearMidnight(zone)
        val today = LocalDate.now(zone)
        val start = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val end = start + 1_800_000L
        val expectedDayMonth = today.format(dayMonthFormatter)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, end, "CONFIRMED"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.showsInDescription("Maria")
        activity.clickByDescriptionContaining("Maria")
        activity.click("Trocar cliente")
        activity.click("João")
        activity.shows(
            "Passar o horário de $expectedDayMonth às 12:00 de Maria para João?",
            "Cancelar",
            "Passar horário",
        )

        activity.click("Cancelar")
        settle()
        activity.doesNotShow("Passar horário")
        activity.shows("Trocar cliente", "atual")
        repeat(4) { settle() }
        val persisted = runBlocking { db.dao().appointment("a1") }
        assertEquals("c1", persisted?.clientId)
    }

    @Test(timeout = 30_000)
    fun `search box appears when there are more than 8 registered clients`() {
        assumeNotNearMidnight(zone)
        val today = LocalDate.now(zone)
        val start = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            for (index in 2..9) {
                db.dao().saveClient(ClientEntity("c$index", "Cliente $index", ""))
            }
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.showsInDescription("Maria")
        activity.clickByDescriptionContaining("Maria")
        activity.click("Trocar cliente")
        activity.shows("Maria", "atual")
        assertTrue("dica 'Buscar por nome' precisa aparecer na árvore sem mesclar", "Buscar por nome" in unmergedTexts(activity))
    }

    @Test(timeout = 30_000)
    fun `Remarcar rejects confirming a slot that became past and preserves original appointment`() {
        assumeNotNearMidnight(zone)
        val today = LocalDate.now(zone)
        val originalStart = today.atTime(17, 0).atZone(zone).toInstant().toEpochMilli()
        val originalEnd = originalStart + 1_800_000L
        var fakeNow = today.atTime(13, 59, 20).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", today.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", originalStart, originalEnd, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria")
            activity.clickByDescriptionContaining("Maria")
            activity.shows("Remarcar horário")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "14:00")
            activity.click("14:00")

            fakeNow = today.atTime(14, 0, 15).atZone(zone).toInstant().toEpochMilli()
            activity.click("Confirmar novo horário")
            activity.shows("Esse horário já passou. Escolha outro.")
            repeat(4) { settle() }

            val persisted = runBlocking { db.dao().appointment("a1") }
            assertEquals(originalStart, persisted?.startsAtEpochMs)
            assertEquals(originalEnd, persisted?.endsAtEpochMs)
            activity.doesNotShow("14:00", "Agendamento atualizado.")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `Remarcar refreshes clock on resume and removes elapsed slots`() {
        assumeNotNearMidnight(zone)
        val today = LocalDate.now(zone)
        val originalStart = today.atTime(17, 0).atZone(zone).toInstant().toEpochMilli()
        var fakeNow = today.atTime(9, 0, 0).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", today.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", originalStart, originalStart + 1_800_000L, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria")
            activity.clickByDescriptionContaining("Maria")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "09:30", "11:30")

            controller!!.pause(); settle()
            fakeNow = today.atTime(11, 0, 0).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("11:30")
            activity.doesNotShow("09:30", "10:00", "10:30", "11:00")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `changing client cancels pending reminder and announces old client name while leaving done reminder silent`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val due12 = start12 - 1_800_000L
        val due14 = start14 - 1_800_000L
        agendaNowEpochMs = { fakeNow }
        try {
            val reminders = ReminderStore(db)
            val (pendingId, doneId) = runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
                db.dao().saveClient(ClientEntity("c3", "Ana", "11900000003"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c3", "p1", "s1", start14, start14 + 1_800_000L, "CONFIRMED"))
                val pending = reminders.create("a1", due12, reminderRequestKey("a1", due12), fakeNow)!!
                val done = reminders.create("a2", due14, reminderRequestKey("a2", due14), fakeNow)!!
                assertTrue(reminders.markDone(done.id))
                pending.id to done.id
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria", "Ana")

            // 1) Com lembrete PENDING: cancela o lembrete e avisa com o nome do cliente antigo.
            val expectedWithReminder = "Horário passado para João. O lembrete marcado para Maria foi cancelado."
            activity.clickByDescriptionContaining("Maria")
            activity.click("Trocar cliente")
            activity.click("João")
            activity.click("Passar horário")
            activity.shows(expectedWithReminder)
            val cancelled = awaitDb({ db.dao().reminder(pendingId) }, { it?.status == "CANCELLED" })
            assertEquals("CANCELLED", cancelled?.status)
            assertEquals("c2", runBlocking { db.dao().appointment("a1")?.clientId })
            // Novo cliente consegue criar o mesmo lembrete no mesmo horário.
            val createdForJoao = runBlocking {
                reminders.create("a1", due12, reminderRequestKey("a1", due12), fakeNow)
            }
            assertEquals("PENDING", createdForJoao?.status)
            activity.click(expectedWithReminder)
            activity.doesNotShow(expectedWithReminder)

            // 2) Apenas com lembrete DONE: mantém a mensagem padrão e não altera o lembrete feito.
            activity.clickByDescriptionContaining("Ana")
            activity.click("Trocar cliente")
            activity.click("João")
            activity.click("Passar horário")
            activity.shows("Horário passado para João.")
            assertTrue(
                "esperava exatamente 'Horário passado para João.' sem aviso de lembrete; textos: ${texts(activity)}",
                texts(activity).any { it == "Horário passado para João." },
            )
            assertTrue(
                "não deveria avisar cancelamento de lembrete quando só havia lembrete DONE; textos: ${texts(activity)}",
                texts(activity).none { it.contains("lembrete marcado") },
            )
            awaitDb({ db.dao().appointment("a2") }, { it?.clientId == "c2" })
            assertEquals("DONE", runBlocking { db.dao().reminder(doneId)?.status })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet refuses reschedule, cancel, and changeClient with assertive error when robot moved the slot`() {
        val day = LocalDate.of(2031, 2, 12) // quarta-feira
        val tomorrow = day.plusDays(1) // quinta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow10 = LocalDateTime.of(tomorrow, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        val movedMessage = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "João", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "Pedro", "11900000002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-thu", "p1", tomorrow.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveMessagingBinding(MessagingBindingEntity("wa:joao", "João", "c1", paused = false, lastSeenAt = fakeNow))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }

            // 1) Remarcar: robô move para amanhã 10:00 enquanto a folha está aberta em Remarcar.
            val rescheduleActivity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            rescheduleActivity.showsInDescription("João")
            rescheduleActivity.clickByDescriptionContaining("João")
            rescheduleActivity.shows("Confirmado", "Remarcar horário")
            rescheduleActivity.click("Remarcar horário")
            rescheduleActivity.shows("Confirmar novo horário", "11:00")
            rescheduleActivity.click("11:00")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-move-1"))
                db.dao().enqueue(OutboxEntity("reply:move-1", "wa:joao", "✅ Horário confirmado", "confirm:move-1|a:a1"))
                db.dao().insertReminder(ReminderEntity("rem-move-1", "a1", tomorrow10 - duration, "PENDING", "req-move-1", tomorrow10))
            }
            settle()

            rescheduleActivity.click("Confirmar novo horário")
            rescheduleActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            rescheduleActivity.doesNotShow("Horário indisponível; agendamento original preservado.", "Agendamento atualizado.")
            runBlocking {
                val appt = db.dao().appointment("a1")
                assertEquals("CONFIRMED", appt?.status)
                assertEquals(tomorrow10, appt?.startsAtEpochMs)
                assertEquals("PENDING", db.dao().outboxMessage("reply:move-1")?.state)
                assertEquals("PENDING", db.dao().reminder("rem-move-1")?.status)
            }
            // Depois do aviso o barbeiro já vê o horário novo: tocar de novo remarca de verdade (sem laço de recusa).
            rescheduleActivity.click("Confirmar novo horário")
            rescheduleActivity.doesNotShow(movedMessage)
            runBlocking {
                val start11 = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
                assertEquals(start11, db.dao().appointment("a1")?.startsAtEpochMs)
            }

            // 2) Cancelar: robô move para amanhã 10:00 enquanto o diálogo de cancelamento está aberto.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val cancelActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            cancelActivity.showsInDescription("João")
            cancelActivity.clickByDescriptionContaining("João")
            cancelActivity.shows("Confirmado", "Cancelar agendamento")
            cancelActivity.click("Cancelar agendamento")
            cancelActivity.shows("Cancelar este agendamento?", "Confirmar cancelamento")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-move-2"))
                db.dao().enqueue(OutboxEntity("reply:move-2", "wa:joao", "✅ Horário confirmado", "confirm:move-2|a:a1"))
                db.dao().insertReminder(ReminderEntity("rem-move-2", "a1", tomorrow10 - duration, "PENDING", "req-move-2", tomorrow10))
            }
            settle()

            cancelActivity.click("Confirmar cancelamento")
            cancelActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            cancelActivity.shows("Cancelar agendamento")
            cancelActivity.doesNotShow("Agendamento cancelado.", "Agendamento não encontrado. Confira a agenda.")
            runBlocking {
                val appt = db.dao().appointment("a1")
                assertEquals("CONFIRMED", appt?.status)
                assertEquals(tomorrow10, appt?.startsAtEpochMs)
                assertEquals("PENDING", db.dao().outboxMessage("reply:move-2")?.state)
                assertEquals("PENDING", db.dao().reminder("rem-move-2")?.status)
            }

            // 3) Trocar cliente: robô move para amanhã 10:00 enquanto o diálogo de troca está aberto.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val changeActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            changeActivity.showsInDescription("João")
            changeActivity.clickByDescriptionContaining("João")
            changeActivity.click("Trocar cliente")
            changeActivity.shows("ESCOLHA O CLIENTE", "Pedro")
            changeActivity.click("Pedro")
            changeActivity.shows("Passar o horário de 12/02 às 14:00 de João para Pedro?", "Passar horário")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-move-3"))
                db.dao().enqueue(OutboxEntity("reply:move-3", "wa:joao", "✅ Horário confirmado", "confirm:move-3|a:a1"))
                db.dao().insertReminder(ReminderEntity("rem-move-3", "a1", tomorrow10 - duration, "PENDING", "req-move-3", tomorrow10))
            }
            settle()

            changeActivity.click("Passar horário")
            changeActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            changeActivity.doesNotShow(
                "Horário passado para Pedro.",
                "Não foi possível trocar o cliente. O horário continua com João.",
            )
            runBlocking {
                val appt = db.dao().appointment("a1")
                assertEquals("CONFIRMED", appt?.status)
                assertEquals("c1", appt?.clientId)
                assertEquals(tomorrow10, appt?.startsAtEpochMs)
                assertEquals("PENDING", db.dao().outboxMessage("reply:move-3")?.state)
                assertEquals("PENDING", db.dao().reminder("rem-move-3")?.status)
            }
            // Escolher o cliente de novo depois do aviso: a confirmação mostra o horário atual e a troca acontece.
            changeActivity.click("Pedro")
            changeActivity.shows("Passar o horário de 13/02 às 10:00 de João para Pedro?", "Passar horário")
            changeActivity.click("Passar horário")
            changeActivity.shows("Horário passado para Pedro.")
            assertEquals("c2", runBlocking { db.dao().appointment("a1")?.clientId })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `Remarcar step shows current appointment time and updates it live when robot moves the slot`() {
        val day = LocalDate.of(2031, 2, 12) // quarta-feira
        val tomorrow = day.plusDays(1) // quinta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val start11 = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow10 = LocalDateTime.of(tomorrow, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        val movedMessage = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "João", "11900000001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-thu", "p1", tomorrow.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("João")
            activity.clickByDescriptionContaining("João")
            activity.click("Remarcar horário")
            activity.shows("João · Corte · Rafael", "Marcado para Hoje, 12 de fev às 14:00", "11:00")
            activity.click("11:00")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-live-line"))
            }
            settle()

            activity.shows("Marcado para Amanhã, 13 de fev às 10:00")
            activity.doesNotShow("Marcado para Hoje, 12 de fev às 14:00")

            activity.click("Confirmar novo horário")
            activity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            activity.shows("Marcado para Amanhã, 13 de fev às 10:00")
            assertEquals(tomorrow10, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })

            activity.click("Confirmar novo horário")
            activity.shows("Agendamento atualizado.")
            val updated = awaitDb({ db.dao().appointment("a1") }, { it?.startsAtEpochMs == start11 })
            assertEquals(start11, updated?.startsAtEpochMs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `SUMMARY Remarcar and Trocar cliente sync seenStartsAtEpochMs without cancelError while still catching later moves`() {
        val day = LocalDate.of(2031, 2, 12) // quarta-feira
        val tomorrow = day.plusDays(1) // quinta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow10 = LocalDateTime.of(tomorrow, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow11 = LocalDateTime.of(tomorrow, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow15 = LocalDateTime.of(tomorrow, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        val movedMessage = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "João", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "Pedro", "11900000002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-thu", "p1", tomorrow.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }

            // 1) Robô remarca enquanto o dono está em SUMMARY (sem cancelError): tocar em "Remarcar horário" sincroniza o visto.
            val rescheduleActivity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            rescheduleActivity.showsInDescription("João")
            rescheduleActivity.clickByDescriptionContaining("João")
            rescheduleActivity.shows("Hoje, 12 de fev · 14:00 às 14:30", "Remarcar horário")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-summary-1"))
            }
            settle()
            rescheduleActivity.shows("Amanhã, 13 de fev · 10:00 às 10:30")

            rescheduleActivity.click("Remarcar horário")
            rescheduleActivity.shows("Marcado para Amanhã, 13 de fev às 10:00", "11:00")
            rescheduleActivity.click("11:00")
            rescheduleActivity.click("Confirmar novo horário")
            rescheduleActivity.shows("Agendamento atualizado.")
            rescheduleActivity.doesNotShow(movedMessage)
            val movedTo11 = awaitDb({ db.dao().appointment("a1") }, { it?.startsAtEpochMs == tomorrow11 })
            assertEquals(tomorrow11, movedTo11?.startsAtEpochMs)

            // 2) Robô remarca enquanto o dono está em SUMMARY: tocar em "Trocar cliente" sincroniza o visto e mostra o horário atual,
            // mas um NOVO movimento depois de entrar em Trocar cliente continua sendo barrado.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val changeActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            changeActivity.showsInDescription("João")
            changeActivity.clickByDescriptionContaining("João")
            changeActivity.shows("Hoje, 12 de fev · 14:00 às 14:30", "Trocar cliente")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-summary-2"))
            }
            settle()
            changeActivity.shows("Amanhã, 13 de fev · 10:00 às 10:30")

            changeActivity.click("Trocar cliente")
            changeActivity.click("Pedro")
            changeActivity.shows("Passar o horário de 13/02 às 10:00 de João para Pedro?", "Passar horário")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow15, tomorrow15 + duration, "robot-after-sync"))
            }
            settle()

            changeActivity.click("Passar horário")
            changeActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            assertEquals("c1", runBlocking { db.dao().appointment("a1")?.clientId })
            assertEquals(tomorrow15, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })

            // 3) Sem novo movimento depois de entrar em Trocar cliente a partir de SUMMARY, o primeiro toque passa o horário direto.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val directChangeActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            directChangeActivity.showsInDescription("João")
            directChangeActivity.clickByDescriptionContaining("João")
            directChangeActivity.shows("Hoje, 12 de fev · 14:00 às 14:30", "Trocar cliente")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-summary-3"))
            }
            settle()
            directChangeActivity.shows("Amanhã, 13 de fev · 10:00 às 10:30")

            directChangeActivity.click("Trocar cliente")
            directChangeActivity.click("Pedro")
            directChangeActivity.shows("Passar o horário de 13/02 às 10:00 de João para Pedro?", "Passar horário")
            directChangeActivity.click("Passar horário")
            directChangeActivity.shows("Horário passado para Pedro.")
            directChangeActivity.doesNotShow(movedMessage)
            val swapped = awaitDb({ db.dao().appointment("a1") }, { it?.clientId == "c2" })
            assertEquals("c2", swapped?.clientId)
            assertEquals(tomorrow10, swapped?.startsAtEpochMs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `Remarcar after time-changed notice succeeds after picking another slot, day or encaixe and warns again if robot moves twice`() {
        val day = LocalDate.of(2031, 2, 19) // quarta-feira
        val tomorrow = day.plusDays(1) // quinta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start11 = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        val start1130 = LocalDateTime.of(day, LocalTime.of(11, 30)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow10 = LocalDateTime.of(tomorrow, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow1130 = LocalDateTime.of(tomorrow, LocalTime.of(11, 30)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow15 = LocalDateTime.of(tomorrow, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        val movedMessage = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Felipe", "11900000001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-thu", "p1", tomorrow.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }

            // 1) Depois do aviso, escolher OUTRO horário na grade apaga o erro mas mantém ciência do horário atual.
            val pickSlotActivity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            pickSlotActivity.showsInDescription("Felipe")
            pickSlotActivity.clickByDescriptionContaining("Felipe")
            pickSlotActivity.click("Remarcar horário")
            pickSlotActivity.shows("Confirmar novo horário", "11:00", "11:30")
            pickSlotActivity.click("11:00")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-r1"))
            }
            settle()
            pickSlotActivity.shows("Marcado para Amanhã, 20 de fev às 10:00")

            pickSlotActivity.click("Confirmar novo horário")
            pickSlotActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)

            pickSlotActivity.click("11:30")
            pickSlotActivity.doesNotShow(movedMessage)
            pickSlotActivity.click("Confirmar novo horário")
            pickSlotActivity.shows("Agendamento atualizado.")
            pickSlotActivity.doesNotShow(movedMessage)
            val movedTo1130 = awaitDb({ db.dao().appointment("a1") }, { it?.startsAtEpochMs == start1130 })
            assertEquals(start1130, movedTo1130?.startsAtEpochMs)

            // 2) Depois do aviso, escolher OUTRO dia + robô mudar OUTRA VEZ: tem de avisar de novo, e depois permitir.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val pickDayActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            pickDayActivity.showsInDescription("Felipe")
            pickDayActivity.clickByDescriptionContaining("Felipe")
            pickDayActivity.click("Remarcar horário")
            pickDayActivity.shows("Confirmar novo horário", "11:00")
            pickDayActivity.click("11:00")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-r2a"))
            }
            settle()
            pickDayActivity.shows("Marcado para Amanhã, 20 de fev às 10:00")

            pickDayActivity.click("Confirmar novo horário")
            pickDayActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)

            pickDayActivity.click("Amanhã")
            pickDayActivity.doesNotShow(movedMessage)
            pickDayActivity.shows("11:00", "11:30")
            pickDayActivity.click("11:00")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow15, tomorrow15 + duration, "robot-r2b"))
            }
            settle()
            pickDayActivity.shows("Marcado para Amanhã, 20 de fev às 15:00")

            pickDayActivity.click("Confirmar novo horário")
            pickDayActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            pickDayActivity.doesNotShow("Agendamento atualizado.")
            assertEquals(tomorrow15, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })

            pickDayActivity.click("11:30")
            pickDayActivity.doesNotShow(movedMessage)
            pickDayActivity.click("Confirmar novo horário")
            pickDayActivity.shows("Agendamento atualizado.")
            val movedTomorrow = awaitDb({ db.dao().appointment("a1") }, { it?.startsAtEpochMs == tomorrow1130 })
            assertEquals(tomorrow1130, movedTomorrow?.startsAtEpochMs)

            // 3) Depois do aviso, confirmar horário pelo encaixe ("Outro horário") apaga o erro e remarca sem recusa falsa.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val encaixeActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            encaixeActivity.showsInDescription("Felipe")
            encaixeActivity.clickByDescriptionContaining("Felipe")
            encaixeActivity.click("Remarcar horário")
            encaixeActivity.shows("Confirmar novo horário", "11:00", "Outro horário")
            encaixeActivity.click("11:00")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-r3"))
            }
            settle()
            encaixeActivity.shows("Marcado para Amanhã, 20 de fev às 10:00")

            encaixeActivity.click("Confirmar novo horário")
            encaixeActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)

            encaixeActivity.click("Outro horário")
            encaixeActivity.shows("Selecionar", "Cancelar")
            encaixeActivity.click("Selecionar")
            encaixeActivity.doesNotShow("Selecionar", movedMessage)

            encaixeActivity.click("Confirmar novo horário")
            encaixeActivity.shows("Agendamento atualizado.")
            encaixeActivity.doesNotShow(movedMessage)
            val movedEncaixe = awaitDb({ db.dao().appointment("a1") }, { it?.startsAtEpochMs == start11 })
            assertEquals(start11, movedEncaixe?.startsAtEpochMs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `Trocar cliente after time-changed notice updates dialog date after search and warns again if robot moves twice`() {
        val day = LocalDate.of(2031, 2, 19) // quarta-feira
        val tomorrow = day.plusDays(1) // quinta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow10 = LocalDateTime.of(tomorrow, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val tomorrow15 = LocalDateTime.of(tomorrow, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        val movedMessage = "O cliente mudou este horário agora há pouco. Confira antes de alterar."
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Alberto", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "Bruno", "11900000002"))
                for (index in 3..9) {
                    db.dao().saveClient(ClientEntity("c$index", "Vitor $index", ""))
                }
                db.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-thu", "p1", tomorrow.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }

            // 1) Depois do aviso, digitar na busca apaga o erro, mas o diálogo já mostra a nova data e a troca conclui.
            val searchActivity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            searchActivity.showsInDescription("Alberto")
            searchActivity.clickByDescriptionContaining("Alberto")
            searchActivity.click("Trocar cliente")
            searchActivity.shows("Bruno")
            assertTrue("dica 'Buscar por nome' precisa aparecer na árvore sem mesclar", "Buscar por nome" in unmergedTexts(searchActivity))
            searchActivity.click("Bruno")
            searchActivity.shows("Passar o horário de 19/02 às 14:00 de Alberto para Bruno?", "Passar horário")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-tc-1"))
            }
            settle()

            searchActivity.click("Passar horário")
            searchActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)

            searchActivity.setSearchQuery("Bru")
            searchActivity.doesNotShow(movedMessage)
            searchActivity.click("Bruno")
            searchActivity.shows("Passar o horário de 20/02 às 10:00 de Alberto para Bruno?", "Passar horário")
            searchActivity.doesNotShow("Passar o horário de 19/02 às 14:00 de Alberto para Bruno?")

            searchActivity.click("Passar horário")
            searchActivity.shows("Horário passado para Bruno.")
            searchActivity.doesNotShow(movedMessage)
            val swapped1 = awaitDb({ db.dao().appointment("a1") }, { it?.clientId == "c2" })
            assertEquals("c2", swapped1?.clientId)
            assertEquals(tomorrow10, swapped1?.startsAtEpochMs)

            // 2) Se o cliente mudar OUTRA VEZ após o aviso (mesmo com o aviso ainda na tela), tem de avisar de novo.
            runBlocking {
                db.dao().updateAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }
            val doubleMoveActivity = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            doubleMoveActivity.showsInDescription("Alberto")
            doubleMoveActivity.clickByDescriptionContaining("Alberto")
            doubleMoveActivity.click("Trocar cliente")
            doubleMoveActivity.shows("Bruno")
            assertTrue("dica 'Buscar por nome' precisa aparecer na árvore sem mesclar", "Buscar por nome" in unmergedTexts(doubleMoveActivity))
            doubleMoveActivity.click("Bruno")
            doubleMoveActivity.shows("Passar o horário de 19/02 às 14:00 de Alberto para Bruno?", "Passar horário")

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow10, tomorrow10 + duration, "robot-tc-2a"))
            }
            settle()

            doubleMoveActivity.click("Passar horário")
            doubleMoveActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)

            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", tomorrow15, tomorrow15 + duration, "robot-tc-2b"))
            }
            settle()

            doubleMoveActivity.click("Bruno")
            doubleMoveActivity.shows("Passar o horário de 20/02 às 10:00 de Alberto para Bruno?", "Passar horário")
            doubleMoveActivity.click("Passar horário")
            doubleMoveActivity.assertLiveRegion(movedMessage, LiveRegionMode.Assertive)
            doubleMoveActivity.doesNotShow("Horário passado para Bruno.")
            assertEquals("c1", runBlocking { db.dao().appointment("a1")?.clientId })
            assertEquals(tomorrow15, runBlocking { db.dao().appointment("a1")?.startsAtEpochMs })

            doubleMoveActivity.setSearchQuery("Bru")
            doubleMoveActivity.doesNotShow(movedMessage)
            doubleMoveActivity.click("Bruno")
            doubleMoveActivity.shows("Passar o horário de 20/02 às 15:00 de Alberto para Bruno?", "Passar horário")
            doubleMoveActivity.click("Passar horário")
            doubleMoveActivity.shows("Horário passado para Bruno.")
            val swapped2 = awaitDb({ db.dao().appointment("a1") }, { it?.clientId == "c2" })
            assertEquals("c2", swapped2?.clientId)
            assertEquals(tomorrow15, swapped2?.startsAtEpochMs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet closes cancel dialog and date picker when robot cancels appointment while owner cancel still shows success`() {
        val day = LocalDate.of(2031, 2, 19) // quarta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val start1430 = LocalDateTime.of(day, LocalTime.of(14, 30)).atZone(zone).toInstant().toEpochMilli()
        val start15 = LocalDateTime.of(day, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Felipe", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "Gustavo", "11900000002"))
                db.dao().saveClient(ClientEntity("c3", "Henrique", "11900000003"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o serviço vinculado
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c2", "p1", "s1", start1430, start1430 + duration, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a3", "c3", "p1", "s1", start15, start15 + duration, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Felipe", "Gustavo", "Henrique")

            // 1) Cliente cancela pelo WhatsApp enquanto o diálogo de cancelar está aberto: o diálogo fecha sem fingir sucesso.
            activity.clickByDescriptionContaining("Felipe")
            activity.shows("Confirmado", "Cancelar agendamento")
            activity.click("Cancelar agendamento")
            activity.shows("Cancelar este agendamento?", "Confirmar cancelamento")

            runBlocking { assertTrue(BookingStore(db).cancel("a1")) }
            settle()

            activity.shows("Cancelado", "Fechar")
            activity.doesNotShow("Cancelar este agendamento?", "Confirmar cancelamento", "Agendamento cancelado.")
            assertTrue("a folha no topo precisa mostrar Cancelado", "Cancelado" in activity.topWindowTexts())
            assertTrue("a folha no topo precisa mostrar Fechar", "Fechar" in activity.topWindowTexts())
            activity.click("Fechar")
            activity.doesNotShow("Fechar", "Agendamento cancelado.")

            // 2) Cliente cancela pelo WhatsApp enquanto o calendário de Remarcar está aberto: o calendário fecha.
            activity.clickByDescriptionContaining("Gustavo")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário")
            activity.scrollHorizontallyUntilShown("Outra data")
            activity.click("Outra data")
            activity.shows("Selecione a data", "Selecionar")

            runBlocking { assertTrue(BookingStore(db).cancel("a2")) }
            settle()

            activity.shows("Cancelado", "Fechar")
            activity.doesNotShow("Selecione a data", "Selecionar", "Confirmar novo horário", "Agendamento cancelado.")
            assertTrue("a folha no topo precisa mostrar Cancelado após fechar o calendário", "Cancelado" in activity.topWindowTexts())
            activity.click("Fechar")
            activity.doesNotShow("Fechar", "Agendamento cancelado.")

            // 3) Controle positivo: quando é o próprio dono que cancela pelo diálogo, a mensagem de sucesso continua aparecendo.
            activity.clickByDescriptionContaining("Henrique")
            activity.click("Cancelar agendamento")
            activity.shows("Cancelar este agendamento?", "Confirmar cancelamento")
            activity.click("Confirmar cancelamento")
            activity.shows("Agendamento cancelado.")
            activity.doesNotShow("Cancelar este agendamento?", "Confirmar cancelamento", "Fechar")
            val ownerCancelled = awaitDb({ db.dao().appointment("a3") }, { it?.status == "CANCELLED" })
            assertEquals("CANCELLED", ownerCancelled?.status)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `TrocarCliente confirmation shows year when appointment is in another year relative to schedule clock`() {
        val dec31 = LocalDate.of(2026, 12, 31)
        val jan2Next = LocalDate.of(2027, 1, 2)
        val fakeNow = LocalDateTime.of(dec31, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start2026 = LocalDateTime.of(dec31, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val start2027 = LocalDateTime.of(jan2Next, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "João", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "Pedro", "11900000002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-thu", "p1", dec31.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-sat", "p1", jan2Next.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start2026, start2026 + duration, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("João")
            activity.clickByDescriptionContaining("João")
            activity.click("Trocar cliente")
            activity.shows("ESCOLHA O CLIENTE", "Pedro")
            activity.click("Pedro")
            activity.shows("Passar o horário de 31/12 às 14:00 de João para Pedro?", "Passar horário")

            // Horário passa para 2027 enquanto o diálogo está aberto: na nova confirmação aparece o ano 2027.
            runBlocking {
                assertTrue(BookingStore(db).reschedule("a1", start2027, start2027 + duration, "robot-year"))
            }
            settle()
            activity.click("Passar horário")
            activity.click("Pedro")
            activity.shows("Passar o horário de 02/01/2027 às 10:00 de João para Pedro?", "Passar horário")
            activity.click("Passar horário")
            activity.shows("Horário passado para Pedro.")
            assertEquals("c2", runBlocking { db.dao().appointment("a1")?.clientId })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `Trocar cliente hides provisional robot client with conversation while keeping current appointment client name visible`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveClient(ClientEntity("c2", "João", "11900000002"))
                db.dao().saveClient(
                    ClientEntity(
                        id = "c-prov",
                        name = "Desconhecido Zap",
                        phone = "",
                        source = "whatsapp",
                        nameConfirmed = false,
                    ),
                )
                db.dao().saveMessagingBinding(
                    MessagingBindingEntity("wa:prov", "Desconhecido Zap", "c-prov", paused = false, lastSeenAt = fakeNow),
                )
                db.dao().saveClient(
                    ClientEntity(
                        id = "c-prov-sem-conv",
                        name = "Lucas Sem Zap",
                        phone = "",
                        source = "whatsapp",
                        nameConfirmed = false,
                    ),
                )
                db.dao().saveClient(
                    ClientEntity(
                        id = "c-prov-atual",
                        name = "Contato Novo",
                        phone = "",
                        source = "whatsapp",
                        nameConfirmed = false,
                    ),
                )
                db.dao().saveMessagingBinding(
                    MessagingBindingEntity("wa:prov-atual", "Contato Novo", "c-prov-atual", paused = false, lastSeenAt = fakeNow),
                )
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + duration, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c-prov-atual", "p1", "s1", start14, start14 + duration, "CONFIRMED"))
            }

            // 1) Lista de escolha em Trocar cliente esconde provisórios com conversa, mas mantém quem não tem conversa.
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria", "Contato Novo")
            activity.clickByDescriptionContaining("Maria")
            activity.click("Trocar cliente")
            activity.shows("ESCOLHA O CLIENTE", "Maria", "atual", "João", "Lucas Sem Zap")
            val pickerTexts = activity.topWindowTexts()
            assertFalse("provisório com conversa não pode aparecer para escolha; tem: $pickerTexts", "Desconhecido Zap" in pickerTexts)
            assertFalse("outro provisório com conversa não pode aparecer para escolha; tem: $pickerTexts", "Contato Novo" in pickerTexts)

            // 2) Se o agendamento aberto já estiver ligado a um provisório com conversa, o nome dele segue visível no resumo e na confirmação.
            val second = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            second.showsInDescription("Contato Novo")
            second.clickByDescriptionContaining("Contato Novo")
            second.shows("Confirmado", "Contato Novo", "Remarcar horário", "Trocar cliente")
            assertFalse("Remarcar horário continua habilitado", second.isDisabled("Remarcar horário"))

            second.click("Trocar cliente")
            second.shows("Contato Novo · Corte · Rafael", "ESCOLHA O CLIENTE", "João", "Maria")
            val secondPickerTexts = second.topWindowTexts()
            assertFalse("provisório com conversa não pode ser escolhido", "Desconhecido Zap" in secondPickerTexts)
            assertFalse("provisório atual não entra como linha selecionável da lista", "Contato Novo" in secondPickerTexts)

            second.click("João")
            second.shows("Passar o horário de 12/02 às 14:00 de Contato Novo para João?", "Passar horário")
            second.click("Passar horário")
            second.shows("Horário passado para João.")
            assertEquals("c2", awaitDb({ db.dao().appointment("a2")?.clientId }, { it == "c2" }))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while rescheduling, changing client or cancelling in RemarcarSheet finishes saving and closes the sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedApptDb(context)
        val dbLocal = session.db
        val day = LocalDate.of(2031, 2, 12) // quarta-feira
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0))
            .atZone(zone).toInstant().toEpochMilli()
        val start11 = LocalDateTime.of(day, LocalTime.of(11, 0))
            .atZone(zone).toInstant().toEpochMilli()
        val start14 = LocalDateTime.of(day, LocalTime.of(14, 0))
            .atZone(zone).toInstant().toEpochMilli()
        val start15 = LocalDateTime.of(day, LocalTime.of(15, 0))
            .atZone(zone).toInstant().toEpochMilli()
        val start16 = LocalDateTime.of(day, LocalTime.of(16, 0))
            .atZone(zone).toInstant().toEpochMilli()
        val duration = 1_800_000L
        ShellTestActivity.database = dbLocal
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                dbLocal.dao().saveClient(ClientEntity("c1", "Felipe", "11900000001"))
                dbLocal.dao().saveClient(ClientEntity("c2", "Gustavo", "11900000002"))
                dbLocal.dao().saveClient(ClientEntity("c3", "Henrique", "11900000003"))
                dbLocal.dao().saveClient(ClientEntity("c4", "Bruno", "11900000004"))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p2", "Lucas"))
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                // Salão: profissional só atende o que está marcado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s1"))
                dbLocal.dao().saveWorkingHours(
                    WorkingHoursEntity("w-wed", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60),
                )
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a1", "c1", "p1", "s1", start14, start14 + duration, "CONFIRMED",
                    ),
                )
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a2", "c2", "p1", "s1", start15, start15 + duration, "CONFIRMED",
                    ),
                )
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a3", "c3", "p1", "s1", start16, start16 + duration, "CONFIRMED",
                    ),
                )
            }

            // 1) Remarcar durante giro: conclui o novo horário no banco e fecha a folha na tela recriada.
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Felipe", "Gustavo", "Henrique")
            activity.clickByDescriptionContaining("Felipe")
            activity.click("Remarcar horário")
            activity.shows("Confirmar novo horário", "11:00")
            activity.click("11:00")

            val afterReschedule: ShellTestActivity
            val rescheduleGate = session.armApptSelect()
            try {
                activity.click("Confirmar novo horário")
                assertTrue(
                    "esperava a remarcação consultar o agendamento",
                    rescheduleGate.entered.await(10, TimeUnit.SECONDS),
                )
                afterReschedule = recreateActivity()
            } finally {
                session.release(rescheduleGate)
            }
            assertEquals(
                "a remarcação tem de sobreviver ao giro",
                start11,
                awaitDb({ dbLocal.dao().appointment("a1")?.startsAtEpochMs }, { it == start11 }),
            )
            assertTrue(
                "folha de remarcar deve fechar após o novo horário chegar",
                awaitCondition {
                    texts(afterReschedule).none {
                        it == "Confirmar novo horário" || it == "Remarcar horário"
                    }
                },
            )
            afterReschedule.shows("11:00")
            afterReschedule.showsInDescription("Felipe")

            // 2) Trocar cliente durante giro: conclui a troca no banco e fecha a folha na tela recriada.
            afterReschedule.clickByDescriptionContaining("Gustavo")
            afterReschedule.click("Trocar cliente")
            afterReschedule.shows("ESCOLHA O CLIENTE", "Bruno")
            afterReschedule.click("Bruno")
            afterReschedule.shows("Passar horário")

            val afterChangeClient: ShellTestActivity
            val changeGate = session.armApptSelect()
            try {
                afterReschedule.click("Passar horário")
                assertTrue(
                    "esperava a troca de cliente consultar o agendamento",
                    changeGate.entered.await(10, TimeUnit.SECONDS),
                )
                afterChangeClient = recreateActivity()
            } finally {
                session.release(changeGate)
            }
            assertEquals(
                "a troca de cliente tem de sobreviver ao giro",
                "c4",
                awaitDb({ dbLocal.dao().appointment("a2")?.clientId }, { it == "c4" }),
            )
            assertTrue(
                "folha de trocar cliente deve fechar após a troca chegar",
                awaitCondition {
                    texts(afterChangeClient).none {
                        it == "ESCOLHA O CLIENTE" || it == "Trocar cliente"
                    }
                },
            )
            afterChangeClient.showsInDescription("Bruno")

            // 3) Cancelar durante giro: conclui o cancelamento no banco e fecha a folha na tela recriada.
            afterChangeClient.clickByDescriptionContaining("Henrique")
            afterChangeClient.click("Cancelar agendamento")
            afterChangeClient.shows("Confirmar cancelamento")

            val afterCancel: ShellTestActivity
            val cancelGate = session.armApptSelect()
            try {
                afterChangeClient.click("Confirmar cancelamento")
                assertTrue(
                    "esperava o cancelamento consultar o agendamento",
                    cancelGate.entered.await(10, TimeUnit.SECONDS),
                )
                afterCancel = recreateActivity()
            } finally {
                session.release(cancelGate)
            }
            assertEquals(
                "o cancelamento tem de sobreviver ao giro",
                "CANCELLED",
                awaitDb({ dbLocal.dao().appointment("a3")?.status }, { it == "CANCELLED" }),
            )
            assertTrue(
                "folha de cancelar deve fechar após o cancelamento chegar",
                awaitCondition {
                    texts(afterCancel).none { it == "Cancelar agendamento" || it == "Fechar" }
                },
            )
        } finally {
            closeLocalDb(session)
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
