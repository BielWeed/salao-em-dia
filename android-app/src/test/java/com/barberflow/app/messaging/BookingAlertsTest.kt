package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.MainActivity
import com.barberflow.app.conversation.BookingChange
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.flow.first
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * O aviso no celular dos horários que o robô marca, cancela ou remarca (plano 18/12): só mudança real, depois da
 * gravação, um aviso por tipo de evento, sem nome na tela bloqueada.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookingAlertsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app: android.app.Application get() = context as android.app.Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val zone = ZoneId.of("America/Sao_Paulo")
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val chat = "wa:" + "a".repeat(64)
    // 16/09/2026 09:00 em Brasília (quarta-feira).
    private val start = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var t = start
    private val fake = FakeMessagingAdapter()
    private var delivered = 0

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "booking-alerts-test.db").build()
    private fun epoch(day: String, time: String): Long =
        LocalDateTime.parse("${day}T$time").atZone(zone).toInstant().toEpochMilli()

    private fun processor(
        snapshotCurrent: suspend () -> Boolean = { true },
        sink: suspend (OwnerNotice) -> Unit = { notice ->
            delivered++
            OwnerNoticeDelivery.deliver(context, db, notice)
        },
    ) = OperationalMessageProcessor(db, fake, { true }, now = { t }, snapshotCurrent = snapshotCurrent, onOwnerNotice = sink)

    /** Uma mensagem do cliente, um segundo depois da anterior. */
    private suspend fun say(body: String, key: String = "e-${t + 1000}", p: OperationalMessageProcessor = processor()) {
        t += 1000
        p.process(OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Contato", listOf(OperationalEvent(key, body, t, own = false))))
    }

    private suspend fun sayAll(vararg bodies: String) = bodies.forEach { say(it) }

    private fun notifications() = shadowOf(manager).allNotifications
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    private fun posted(tag: String): Notification? = shadowOf(manager).getNotification(tag, BookingAlerts.NOTIFICATION_ID)

    @Before fun setup() = runBlocking {
        context.deleteDatabase("booking-alerts-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = open()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Marcos"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Contato", start)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
    }

    @After fun teardown() {
        db.close()
        context.deleteDatabase("booking-alerts-test.db")
    }

    private suspend fun bookThroughTheRobot(): AppointmentEntity {
        sayAll("oi", "1", "1", "1", "1", "1")
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        say("1", key = "confirm-booking")
        return db.dao().appointments().first().single { it.status == "CONFIRMED" }
    }

    private suspend fun reserve(id: String, time: String): AppointmentEntity {
        val at = epoch("2026-09-16", time)
        val appointment = AppointmentEntity(id, "client", "barber", "cut", at, at + 30 * 60_000L, "CONFIRMED")
        assertTrue(BookingStore(db).reserve(appointment))
        return appointment
    }

    // ---------- os textos aprovados ----------

    @Test(timeout = 30_000)
    fun `approved texts, word for word`() {
        val at = epoch("2026-12-18", "15:30") // sexta-feira
        val booked = BookingNotice(BookingChangeKind.BOOKED, "a1", "Maria Souza", at, null, "Corte", "Marcos", zone)
        assertEquals("Novo horário: Maria Souza", BookingAlerts.title(BookingChangeKind.BOOKED, "Maria Souza"))
        assertEquals("Sexta-feira 18/12 às 15:30 · Corte com Marcos", BookingAlerts.text(booked))
        val cancelled = booked.copy(kind = BookingChangeKind.CANCELLED, previousStartsAtEpochMs = at)
        assertEquals("Horário cancelado: Maria Souza", BookingAlerts.title(BookingChangeKind.CANCELLED, "Maria Souza"))
        assertEquals("18/12 às 15:30 ficou livre", BookingAlerts.text(cancelled))
        val rescheduled = booked.copy(
            kind = BookingChangeKind.RESCHEDULED, previousStartsAtEpochMs = epoch("2026-12-17", "10:00"), startsAtEpochMs = at,
        )
        assertEquals("Horário remarcado: Maria Souza", BookingAlerts.title(BookingChangeKind.RESCHEDULED, "Maria Souza"))
        assertEquals("17/12 às 10:00 → 18/12 às 15:30", BookingAlerts.text(rescheduled))
        assertEquals("Novo horário marcado pelo robô", BookingAlerts.publicTitle(BookingChangeKind.BOOKED))
    }

    @Test(timeout = 30_000)
    fun `tags are separate per kind of event, the rescheduled one carries the new start`() {
        val at = epoch("2026-12-18", "15:30")
        val base = BookingNotice(BookingChangeKind.BOOKED, "a1", "Maria", at, null, "Corte", "Marcos", zone)
        assertEquals("novo:a1", BookingAlerts.tagFor(base))
        assertEquals("cancelado:a1", BookingAlerts.tagFor(base.copy(kind = BookingChangeKind.CANCELLED)))
        assertEquals("remarcado:a1:$at", BookingAlerts.tagFor(base.copy(kind = BookingChangeKind.RESCHEDULED)))
    }

    // ---------- marcar ----------

    @Test(timeout = 30_000)
    fun `a booking made by the robot posts one notice with the channel, the texts and Hoje as the target`() = runBlocking {
        val appointment = bookThroughTheRobot()
        assertEquals(1, delivered)
        val notification = requireNotNull(posted("novo:${appointment.id}"))
        assertEquals("Novo horário: João Silva", notification.title())
        val at = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone)
        val hhmm = "%02d:%02d".format(at.hour, at.minute)
        assertEquals("Quarta-feira 16/09 às $hhmm · Corte com Marcos", notification.bigText())
        assertEquals("agenda_robo", notification.channelId)
        val channel = requireNotNull(manager.getNotificationChannel("agenda_robo"))
        assertEquals("Horários marcados pelo robô", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertTrue("agenda_robo deve vibrar", channel.shouldVibrate())
        val open = shadowOf(requireNotNull(notification.contentIntent))
        assertTrue(open.isActivityIntent)
        assertEquals(MainActivity::class.java.name, open.savedIntent.component!!.className)
        assertEquals("HOJE", open.savedIntent.getStringExtra(MainActivity.EXTRA_OPEN_TAB))
        assertTrue(open.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertNotNull("intenção única por aviso", open.savedIntent.data)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("Novo horário marcado pelo robô", notification.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertFalse(notification.setOnlyAlertOnceFlag())
    }

    private fun Notification.setOnlyAlertOnceFlag(): Boolean = (flags and Notification.FLAG_ONLY_ALERT_ONCE) == 0

    @Test(timeout = 30_000)
    fun `a replayed event posts nothing more and thanks after the booking is not a booking`() = runBlocking {
        val appointment = bookThroughTheRobot()
        assertEquals(1, delivered)
        // O mesmo evento de confirmação chegando de novo (reconexão): já gravado, nada a avisar.
        say("1", key = "confirm-booking")
        assertEquals(1, delivered)
        // "obrigado" depois de marcado mantém a sessão em COMPLETE com a reserva anterior: não é um horário novo.
        say("obrigado")
        say("valeu")
        assertEquals(1, delivered)
        assertEquals(1, notifications().size)
        assertNotNull(posted("novo:${appointment.id}"))
    }

    @Test(timeout = 30_000)
    fun `a booking that fails because the slot got taken posts nothing`() = runBlocking {
        sayAll("oi", "1", "1", "1", "1", "1")
        val chosen = requireNotNull(db.dao().conversation(chat))
        // Outra pessoa ocupa o horário escolhido antes do "1" de confirmar.
        val taken = epoch(requireNotNull(chosen.date), requireNotNull(chosen.time))
        db.dao().insertAppointment(AppointmentEntity("rival", "client", "barber", "cut", taken, taken + 30 * 60_000L, "CONFIRMED"))
        say("1", key = "confirm-booking")
        assertEquals(0, delivered)
        assertTrue(notifications().isEmpty())
    }

    @Test(timeout = 30_000)
    fun `a batch that rolls back after the booking never notifies`() = runBlocking {
        sayAll("oi", "1", "1", "1", "1", "1")
        say("1", key = "confirm-rollback", p = processor(snapshotCurrent = { db.appointmentsCount() == 0 }))
        assertEquals("o agendamento foi desfeito junto com o lote", 0, db.appointmentsCount())
        assertEquals(0, delivered)
        assertTrue(notifications().isEmpty())
    }

    private suspend fun AppDatabase.appointmentsCount(): Int = dao().appointments().first().count { it.status == "CONFIRMED" }

    @Test(timeout = 30_000)
    fun `the simulator coordinator never reports a booking change`() = runBlocking {
        val simulator = PersistentConversationCoordinator(db, operational = false, pauseGate = { false })
        var last: com.barberflow.app.conversation.ProcessResult? = null
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1", "1").withIndex()) {
            last = simulator.process("sim-$i", "sim-chat", "client", body, start + i * 1000L)
        }
        assertEquals("COMPLETE", requireNotNull(last).session.step.name)
        assertNull(last.bookingChange)
        assertTrue(db.dao().appointments().first().any { it.status == "CONFIRMED" })
    }

    // ---------- cancelar ----------

    @Test(timeout = 30_000)
    fun `a cancellation by the robot posts its own notice and does not replace the booking notice`() = runBlocking {
        val appointment = bookThroughTheRobot()
        // Uma conversa COMPLETE só recomeça quando a sessão expira; aqui a sessão velha some, como no uso real depois de um tempo.
        db.dao().deleteConversation(chat)
        sayAll("oi", "2", "1", "2")
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        say("1", key = "confirm-cancel")
        assertEquals("CANCELLED", db.dao().appointment(appointment.id)?.status)
        assertEquals(2, delivered)
        val cancelled = requireNotNull(posted("cancelado:${appointment.id}"))
        assertEquals("Horário cancelado: João Silva", cancelled.title())
        val at = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone)
        assertEquals("16/09 às %02d:%02d ficou livre".format(at.hour, at.minute), cancelled.bigText())
        assertNotNull("o aviso de marcado continua separado", posted("novo:${appointment.id}"))
        assertEquals(2, notifications().size)
    }

    @Test(timeout = 30_000)
    fun `confirming a cancel that someone already did, in the app, is not a new event`() = runBlocking {
        val appointment = reserve("bk-cancel", "16:00")
        sayAll("oi", "2", "1", "2")
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        // O dono cancela pelo app enquanto o cliente ainda decide.
        assertTrue(BookingStore(db).cancel(appointment.id))
        say("1", key = "confirm-cancel")
        assertEquals(0, delivered)
        assertTrue(notifications().isEmpty())
    }

    // ---------- remarcar ----------

    @Test(timeout = 30_000)
    fun `a reschedule by the robot shows the old and the new time under its own tag`() = runBlocking {
        val appointment = reserve("bk-move", "16:00")
        sayAll("oi", "2", "1", "1", "1", "1")
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        say("1", key = "confirm-move")
        val moved = requireNotNull(db.dao().appointment(appointment.id))
        assertTrue(moved.startsAtEpochMs != appointment.startsAtEpochMs)
        assertEquals(1, delivered)
        val notification = requireNotNull(posted("remarcado:${appointment.id}:${moved.startsAtEpochMs}"))
        assertEquals("Horário remarcado: João Silva", notification.title())
        fun fmt(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).let { "%02d/%02d às %02d:%02d".format(it.dayOfMonth, it.monthValue, it.hour, it.minute) }
        assertEquals("${fmt(appointment.startsAtEpochMs)} → ${fmt(moved.startsAtEpochMs)}", notification.bigText())
    }

    // ---------- várias mudanças do mesmo horário no mesmo lote ----------

    /** Várias mensagens do cliente numa rajada só: o robô processa tudo numa transação e avisa depois. */
    private suspend fun sayInOneBatch(vararg bodies: String) {
        val events = bodies.mapIndexed { i, body -> OperationalEvent("burst-${t + i}", body, t + 1000L * (i + 1), own = false) }
        t += 1000L * bodies.size
        processor().process(OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Contato", events))
    }

    @Test(timeout = 30_000)
    fun `a client who books and sends a reschedule burst in the same batch stops at review until the summary is sent`() = runBlocking {
        sayAll("oi", "1", "1", "1", "1", "1")
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        // Confirma o horário (resumo já saiu) e, na mesma rajada, tenta remarcar antes de ver o novo resumo.
        sayInOneBatch("1", "agendamentos", "1", "reagendar", "1", "2", "1")
        val appointment = db.dao().appointments().first().single { it.status == "CONFIRMED" }
        assertEquals("a remarcação não pode gravar antes de o resumo sair", "REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("só a marcação inicial foi gravada no lote", 1, db.dao().auditEvents().first().count { it.appointmentId == appointment.id })
        assertEquals(1, delivered)
        assertEquals(1, notifications().size)
        val notice = requireNotNull(posted("novo:${appointment.id}"))
        val originalAt = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone)
        assertEquals("Quarta-feira 16/09 às %02d:%02d · Corte com Marcos".format(originalAt.hour, originalAt.minute), notice.bigText())
        assertNull(notifications().firstOrNull { it.title().startsWith("Horário remarcado") })

        // Depois que o resumo da remarcação saiu, confirmar "1" remarca de verdade e avisa o dono.
        say("1", key = "confirm-reschedule-after-review")
        val moved = requireNotNull(db.dao().appointment(appointment.id))
        assertTrue(moved.startsAtEpochMs != appointment.startsAtEpochMs)
        assertEquals(2, db.dao().auditEvents().first().count { it.appointmentId == appointment.id })
        assertEquals(2, delivered)
        assertNotNull(posted("remarcado:${appointment.id}:${moved.startsAtEpochMs}"))
    }

    private fun change(kind: BookingChangeKind, id: String, previous: Long? = null) =
        OwnerNotice.BookingChanged(BookingChange(kind, id, previous))

    @Test(timeout = 30_000)
    fun `a burst is consolidated into what the owner needs to know, one notice per appointment`() {
        val a = epoch("2026-09-16", "10:00")
        val b = epoch("2026-09-16", "11:00")
        // marcado + remarcado = um marcado só (o horário final vem do banco)
        assertEquals(
            listOf(change(BookingChangeKind.BOOKED, "a1")),
            consolidateOwnerNotices(listOf(change(BookingChangeKind.BOOKED, "a1"), change(BookingChangeKind.RESCHEDULED, "a1", a))),
        )
        // remarcado A->B + B->C = remarcado A->C
        assertEquals(
            listOf(change(BookingChangeKind.RESCHEDULED, "a1", a)),
            consolidateOwnerNotices(listOf(change(BookingChangeKind.RESCHEDULED, "a1", a), change(BookingChangeKind.RESCHEDULED, "a1", b))),
        )
        // marcado + cancelado = nada
        assertEquals(
            emptyList<OwnerNotice>(),
            consolidateOwnerNotices(listOf(change(BookingChangeKind.BOOKED, "a1"), change(BookingChangeKind.CANCELLED, "a1", a))),
        )
        // remarcado + cancelado = cancelado, liberando o horário que o dono conhecia
        assertEquals(
            listOf(change(BookingChangeKind.CANCELLED, "a1", a)),
            consolidateOwnerNotices(listOf(change(BookingChangeKind.RESCHEDULED, "a1", a), change(BookingChangeKind.CANCELLED, "a1", b))),
        )
        // horários diferentes não se misturam, e o que não é de horário passa na mesma ordem
        val request = OwnerNotice.BarberRequested("wa:x", 5L)
        assertEquals(
            listOf(change(BookingChangeKind.BOOKED, "a1"), request, change(BookingChangeKind.CANCELLED, "a2", b)),
            consolidateOwnerNotices(
                listOf(change(BookingChangeKind.BOOKED, "a1"), request, change(BookingChangeKind.CANCELLED, "a2", b), change(BookingChangeKind.RESCHEDULED, "a1", a)),
            ),
        )
        assertEquals(emptyList<OwnerNotice>(), consolidateOwnerNotices(emptyList()))
    }

    @Test(timeout = 30_000)
    fun `a reschedule that ended back at the original time posts nothing`() = runBlocking {
        val appointment = reserve("bk-back", "16:00")
        // A->B e B->A no mesmo lote: o consolidado é "remarcado, partindo do A", e o horário final no banco é o próprio A.
        val consolidated = consolidateOwnerNotices(
            listOf(
                change(BookingChangeKind.RESCHEDULED, appointment.id, appointment.startsAtEpochMs),
                change(BookingChangeKind.RESCHEDULED, appointment.id, epoch("2026-09-16", "17:00")),
            ),
        )
        assertEquals(1, consolidated.size)
        OwnerNoticeDelivery.deliver(context, db, consolidated.single())
        assertTrue(notifications().isEmpty())
        // E um remarcado de verdade, com o horário final diferente, continua avisando.
        OwnerNoticeDelivery.deliver(context, db, change(BookingChangeKind.RESCHEDULED, appointment.id, epoch("2026-09-16", "17:00")))
        assertEquals(1, notifications().size)
    }

    // ---------- nunca derruba o robô ----------

    @Test(timeout = 30_000)
    fun `without permission or with a system error nothing is posted and nothing is thrown`() {
        val at = epoch("2026-12-18", "15:30")
        val notice = BookingNotice(BookingChangeKind.BOOKED, "a1", "Maria", at, null, "Corte", "Marcos", zone)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(BookingAlerts(context).raise(notice))
        assertTrue(notifications().isEmpty())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(BookingAlerts(context) { _, _, _ -> throw SecurityException("negado") }.raise(notice))
        assertTrue(BookingAlerts(context).raise(notice))
        assertEquals(1, notifications().size)
    }

    @Test(timeout = 30_000)
    fun `a failing sink never breaks the booking itself`() = runBlocking {
        sayAll("oi", "1", "1", "1", "1", "1")
        say("1", key = "confirm-booking", p = processor(sink = { throw IllegalStateException("sistema falhou") }))
        assertEquals(1, db.appointmentsCount())
    }

    @Test(timeout = 30_000)
    fun `texts include the year only on dates outside the notice year evaluating each reschedule date independently`() {
        val now2026 = epoch("2026-12-28", "09:00")
        val dec29 = epoch("2026-12-29", "10:00")
        val dec30 = epoch("2026-12-30", "14:00")
        val jan2 = epoch("2027-01-02", "15:30") // sábado
        val jan5 = epoch("2027-01-05", "11:00")

        val bookedNextYear = BookingNotice(BookingChangeKind.BOOKED, "a-ano", "Carla Lima", jan2, null, "Corte", "Marcos", zone, now2026)
        assertEquals("Sábado 02/01/2027 às 15:30 · Corte com Marcos", BookingAlerts.text(bookedNextYear))

        val cancelledNextYear = bookedNextYear.copy(kind = BookingChangeKind.CANCELLED, previousStartsAtEpochMs = jan2)
        assertEquals("02/01/2027 às 15:30 ficou livre", BookingAlerts.text(cancelledNextYear))

        val movedToNextYear = bookedNextYear.copy(kind = BookingChangeKind.RESCHEDULED, previousStartsAtEpochMs = dec29, startsAtEpochMs = jan2)
        assertEquals("29/12 às 10:00 → 02/01/2027 às 15:30", BookingAlerts.text(movedToNextYear))

        val movedBackToCurrentYear = bookedNextYear.copy(kind = BookingChangeKind.RESCHEDULED, previousStartsAtEpochMs = jan2, startsAtEpochMs = dec30)
        assertEquals("02/01/2027 às 15:30 → 30/12 às 14:00", BookingAlerts.text(movedBackToCurrentYear))

        val movedWithinNextYear = bookedNextYear.copy(kind = BookingChangeKind.RESCHEDULED, previousStartsAtEpochMs = jan2, startsAtEpochMs = jan5)
        assertEquals("02/01/2027 às 15:30 → 05/01/2027 às 11:00", BookingAlerts.text(movedWithinNextYear))

        val movedWithoutOld = bookedNextYear.copy(kind = BookingChangeKind.RESCHEDULED, previousStartsAtEpochMs = null, startsAtEpochMs = jan2)
        assertEquals("Agora 02/01/2027 às 15:30", BookingAlerts.text(movedWithoutOld))

        // Virada de ano no fuso da barbearia: 01:30 UTC de 01/01/2027 ainda é 2026 em São Paulo.
        val edge = Instant.parse("2027-01-01T01:30:00Z").toEpochMilli()
        val jan2Utc = LocalDateTime.of(2027, 1, 2, 15, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals(
            "02/01/2027 às 12:00 ficou livre",
            BookingAlerts.text(BookingNotice(BookingChangeKind.CANCELLED, "a-tz", "Carla Lima", jan2Utc, jan2Utc, "Corte", "Marcos", zone, edge)),
        )
        assertEquals(
            "02/01 às 15:00 ficou livre",
            BookingAlerts.text(BookingNotice(BookingChangeKind.CANCELLED, "a-tz", "Carla Lima", jan2Utc, jan2Utc, "Corte", "Marcos", ZoneId.of("UTC"), edge)),
        )
    }

    @Test(timeout = 30_000)
    fun `booking delivered across year boundary carries the batch clock into the notification text`() = runBlocking {
        // 1) Fluxo completo pelo OperationalMessageProcessor: em 31/12/2026 o primeiro dia livre é sábado 02/01/2027.
        db.dao().saveWorkingHours(WorkingHoursEntity("sat", "barber", 6, 9 * 60, 18 * 60))
        t = epoch("2026-12-31", "09:00")
        val booked = bookThroughTheRobot()
        val bookedAt = Instant.ofEpochMilli(booked.startsAtEpochMs).atZone(zone)
        val hhmm = "%02d:%02d".format(bookedAt.hour, bookedAt.minute)
        val bookedNotice = requireNotNull(posted("novo:${booked.id}"))
        assertEquals("Sábado 02/01/2027 às $hhmm · Corte com Marcos", bookedNotice.bigText())

        // 2) Consolidação + entrega preservam o relógio do lote ao remarcar de 31/12/2026 para 02/01/2027.
        val batchAt = epoch("2026-12-30", "11:00")
        val old2026 = epoch("2026-12-31", "10:00")
        val consolidated = consolidateOwnerNotices(
            listOf(
                OwnerNotice.BookingChanged(BookingChange(BookingChangeKind.RESCHEDULED, booked.id, old2026), batchAt),
                OwnerNotice.BookingChanged(BookingChange(BookingChangeKind.RESCHEDULED, booked.id, epoch("2027-01-02", "11:00")), batchAt + 5_000L),
            ),
        )
        OwnerNoticeDelivery.deliver(context, db, consolidated.single())
        val movedNotice = requireNotNull(posted("remarcado:${booked.id}:${booked.startsAtEpochMs}"))
        assertEquals("31/12 às 10:00 → 02/01/2027 às $hhmm", movedNotice.bigText())
    }

    @Test(timeout = 30_000)
    fun `cancelAll in the middle of deliverBooking prevents the booking notification from being posted`() = runBlocking {
        val dbName = "booking-alerts-race-test.db"
        context.deleteDatabase(dbName)
        val executor = Executors.newSingleThreadExecutor()
        val fireCancelAll = AtomicBoolean(false)
        val dbRace = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .setQueryExecutor { task ->
                executor.execute {
                    if (fireCancelAll.compareAndSet(true, false)) {
                        OwnerNoticeDelivery.cancelAll(context)
                    }
                    task.run()
                }
            }
            .build()
        try {
            dbRace.dao().saveSettings(BotSettingsEntity(paused = true))
            dbRace.dao().saveClient(ClientEntity("client", "João Silva", ""))
            dbRace.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dbRace.dao().saveProfessional(ProfessionalEntity("barber", "Marcos"))
            dbRace.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            dbRace.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dbRace.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            dbRace.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            val at = epoch("2026-09-16", "14:00")
            val appointment = AppointmentEntity("bk-race", "client", "barber", "cut", at, at + 30 * 60_000L, "CONFIRMED")
            assertTrue(BookingStore(dbRace).reserve(appointment))
            val notice = OwnerNotice.BookingChanged(BookingChange(BookingChangeKind.BOOKED, appointment.id), t)

            // Dispara cancelAll() depois que deliverBooking capturou a geração e antes de postar a notificação.
            fireCancelAll.set(true)
            OwnerNoticeDelivery.deliver(context, dbRace, notice)

            assertFalse("cancelAll deveria ter sido disparado durante a entrega", fireCancelAll.get())
            assertTrue("notificação de horário não pode aparecer após cancelAll()", notifications().isEmpty())

            // Controle positivo: sem cancelAll() concorrente, a entrega posta normalmente.
            OwnerNoticeDelivery.deliver(context, dbRace, notice)
            assertNotNull(posted("novo:${appointment.id}"))
        } finally {
            dbRace.close()
            executor.shutdown()
            context.deleteDatabase(dbName)
        }
    }

    @Test(timeout = 30_000)
    fun `deliverBooking and BookingAlerts raise abort while DataMaintenanceLock maintenance is active`() = runBlocking {
        val appointment = reserve("bk-maint", "14:00")
        val notice = BookingNotice(
            BookingChangeKind.BOOKED,
            appointment.id,
            "João Silva",
            appointment.startsAtEpochMs,
            null,
            "Corte",
            "Marcos",
            zone,
            t,
        )

        DataMaintenanceLock.withMaintenance {
            assertTrue(DataMaintenanceLock.isMaintenanceActive)
            assertFalse(BookingAlerts(context).raise(notice))
            OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BookingChanged(BookingChange(BookingChangeKind.BOOKED, appointment.id), t))
            assertTrue(notifications().isEmpty())
        }

        // Controle positivo após sair da manutenção.
        assertTrue(BookingAlerts(context).raise(notice))
        assertEquals(1, notifications().size)
    }

    @Test(timeout = 30_000)
    fun `BookingAlerts raise drops delivery when invalidateAll bumped the generation token`() {
        val at = epoch("2026-12-18", "15:30")
        val notice = BookingNotice(BookingChangeKind.BOOKED, "a-gen", "Maria", at, null, "Corte", "Marcos", zone)
        val generation = BookingAlerts.currentGeneration()
        BookingAlerts.invalidateAll()
        assertTrue(BookingAlerts.currentGeneration() > generation)

        var notified = false
        val posted = BookingAlerts(context) { _, _, _ -> notified = true }.raise(
            notice,
            stillValid = { BookingAlerts.currentGeneration() == generation },
        )

        assertFalse(posted)
        assertFalse(notified)
        assertTrue(notifications().isEmpty())
    }
}
