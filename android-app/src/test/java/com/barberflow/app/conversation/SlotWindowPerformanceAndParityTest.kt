package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SlotWindowPerformanceAndParityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 9, 16) // quarta-feira (ISO dayOfWeek = 3)
    private val now = LocalDateTime.of(today, LocalTime.of(9, 0)).atZone(saoPaulo).toInstant().toEpochMilli()
    private val thirtyMin = 30 * 60_000L
    private var seq = 0

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

    private fun epochMs(date: LocalDate, time: LocalTime, zone: ZoneId = saoPaulo): Long =
        LocalDateTime.of(date, time).atZone(zone).toInstant().toEpochMilli()

    private suspend fun send(
        db: AppDatabase,
        text: String,
        chat: String,
        at: Long = now,
    ): ProcessResult = PersistentConversationCoordinator(db).process("sw-${seq++}", chat, "client", text, at)

    private fun insertOldHistory(
        db: AppDatabase,
        professionalIds: List<String>,
        appointmentCount: Int = 15_000,
        blockCount: Int = 500,
    ) {
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.beginTransaction()
        try {
            val baseStart = epochMs(today.minusDays(730), LocalTime.of(8, 0))
            val latestAllowedEnd = epochMs(today.minusDays(2), LocalTime.of(0, 0))
            val spanMs = latestAllowedEnd - baseStart - thirtyMin
            val apptStep = (spanMs / appointmentCount.coerceAtLeast(1)).coerceAtLeast(1L)
            sqlDb.compileStatement(
                "INSERT INTO appointments (id, clientId, professionalId, serviceId, startsAtEpochMs, endsAtEpochMs, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
            ).use { stmt ->
                for (i in 0 until appointmentCount) {
                    val start = baseStart + i * apptStep
                    stmt.clearBindings()
                    stmt.bindString(1, "old-appt-$i")
                    stmt.bindString(2, "other")
                    stmt.bindString(3, professionalIds[i % professionalIds.size])
                    stmt.bindString(4, "cut")
                    stmt.bindLong(5, start)
                    stmt.bindLong(6, start + thirtyMin)
                    stmt.bindString(7, if (i % 15 == 0) "CANCELLED" else "CONFIRMED")
                    stmt.executeInsert()
                }
            }
            val blockStep = (spanMs / blockCount.coerceAtLeast(1)).coerceAtLeast(1L)
            sqlDb.compileStatement(
                "INSERT INTO time_blocks (id, professionalId, startsAtEpochMs, endsAtEpochMs, reason) VALUES (?, ?, ?, ?, ?)",
            ).use { stmt ->
                for (i in 0 until blockCount) {
                    val start = baseStart + i * blockStep
                    stmt.clearBindings()
                    stmt.bindString(1, "old-blk-$i")
                    stmt.bindString(2, professionalIds[i % professionalIds.size])
                    stmt.bindLong(3, start)
                    stmt.bindLong(4, start + thirtyMin)
                    stmt.bindString(5, "Folga antiga")
                    stmt.executeInsert()
                }
            }
            sqlDb.setTransactionSuccessful()
        } finally {
            sqlDb.endTransaction()
        }
    }

    private suspend fun seedSixProfessionalsScenario(db: AppDatabase): List<String> {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveClient(ClientEntity("other", "Carlos", ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 3500))

        val names = listOf("André", "Bruno", "Carlos", "Diego", "Eduardo", "Fábio")
        val ids = names.indices.map { "pro-${it + 1}" }
        ids.zip(names).forEach { (id, name) ->
            dao.saveProfessional(ProfessionalEntity(id, name, active = true))
            dao.saveProfessionalService(ProfessionalServiceEntity(id, "cut"))
        }

        // Quarta (3, Hoje 16/09): 09:00..18:00 para todos os 6 (17 candidatos -> testa paginação).
        // Quinta (4, 17/09): 09:00..12:00 para todos os 6, mas bloqueio de dia inteiro em todos.
        // Sexta (5, 18/09): 09:00..10:00 para todos os 6, mas lotada com CONFIRMED em todos.
        for (pid in ids) {
            dao.saveWorkingHours(WorkingHoursEntity("wed-$pid", pid, 3, 9 * 60, 18 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("thu-$pid", pid, 4, 9 * 60, 12 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("fri-$pid", pid, 5, 9 * 60, 10 * 60))
        }
        // Sábado (6, 19/09): janelas contíguas para pro-1 e tarde para pro-2.
        dao.saveWorkingHours(WorkingHoursEntity("sat-am-1", "pro-1", 6, 9 * 60, 12 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("sat-pm-1", "pro-1", 6, 12 * 60, 16 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("sat-2", "pro-2", 6, 10 * 60, 14 * 60))
        // Domingo (7, 20/09): sem expediente.
        // Segunda (1, 21/09) e Terça (2, 22/09): expedientes futuros.
        dao.saveWorkingHours(WorkingHoursEntity("mon-3", "pro-3", 1, 9 * 60, 17 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("mon-4", "pro-4", 1, 9 * 60, 17 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("tue-5", "pro-5", 2, 14 * 60, 18 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("tue-6", "pro-6", 2, 14 * 60, 18 * 60))

        // Quarta 16/09: 09:30 CANCELLED para pro-1 e CONFIRMED nos outros 5 (09:30 continua livre).
        dao.insertAppointment(
            AppointmentEntity("wed-0930-cancel", "other", "pro-1", "cut", epochMs(today, LocalTime.of(9, 30)), epochMs(today, LocalTime.of(10, 0)), "CANCELLED"),
        )
        for (pid in ids.drop(1)) {
            dao.insertAppointment(
                AppointmentEntity("wed-0930-$pid", "other", pid, "cut", epochMs(today, LocalTime.of(9, 30)), epochMs(today, LocalTime.of(10, 0)), "CONFIRMED"),
            )
        }
        // Quarta 16/09: 10:00 CONFIRMED em TODOS os 6 (10:00 some do menu).
        for (pid in ids) {
            dao.insertAppointment(
                AppointmentEntity("wed-1000-$pid", "other", pid, "cut", epochMs(today, LocalTime.of(10, 0)), epochMs(today, LocalTime.of(10, 30)), "CONFIRMED"),
            )
        }
        // Quarta 16/09: 10:30 CONFIRMED só em pro-1..pro-5 (pro-6 mantém 10:30 livre).
        for (pid in ids.take(5)) {
            dao.insertAppointment(
                AppointmentEntity("wed-1030-$pid", "other", pid, "cut", epochMs(today, LocalTime.of(10, 30)), epochMs(today, LocalTime.of(11, 0)), "CONFIRMED"),
            )
        }

        // Quinta 17/09: bloqueio de dia inteiro para todos os 6.
        val thursday = today.plusDays(1)
        val thuStart = thursday.atStartOfDay(saoPaulo).toInstant().toEpochMilli()
        val thuEnd = thursday.plusDays(1).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
        for (pid in ids) {
            dao.saveTimeBlock(TimeBlockEntity("thu-off-$pid", pid, thuStart, thuEnd, "Folga geral"))
        }

        // Sexta 18/09: toda a janela 09:00..10:00 ocupada em todos os 6.
        val friday = today.plusDays(2)
        for (pid in ids) {
            dao.insertAppointment(
                AppointmentEntity("fri-full-$pid", "other", pid, "cut", epochMs(friday, LocalTime.of(9, 0)), epochMs(friday, LocalTime.of(10, 0)), "CONFIRMED"),
            )
        }

        // Sábado 19/09: 09:30 ocupado em pro-1, 10:00 cancelado em pro-1, bloqueio parcial 11:00..12:00 em pro-1 e pro-2.
        val saturday = today.plusDays(3)
        dao.insertAppointment(
            AppointmentEntity("sat-0930-1", "other", "pro-1", "cut", epochMs(saturday, LocalTime.of(9, 30)), epochMs(saturday, LocalTime.of(10, 0)), "CONFIRMED"),
        )
        dao.insertAppointment(
            AppointmentEntity("sat-1000-cancel", "other", "pro-1", "cut", epochMs(saturday, LocalTime.of(10, 0)), epochMs(saturday, LocalTime.of(10, 30)), "CANCELLED"),
        )
        dao.saveTimeBlock(TimeBlockEntity("sat-blk-1", "pro-1", epochMs(saturday, LocalTime.of(11, 0)), epochMs(saturday, LocalTime.of(12, 0)), "Pausa"))
        dao.saveTimeBlock(TimeBlockEntity("sat-blk-2", "pro-2", epochMs(saturday, LocalTime.of(11, 0)), epochMs(saturday, LocalTime.of(12, 0)), "Pausa"))

        // Segunda 21/09 e Terça 22/09: alguns futuros ocupados.
        val monday = today.plusDays(5)
        for (pid in listOf("pro-3", "pro-4")) {
            dao.insertAppointment(
                AppointmentEntity("mon-0900-$pid", "other", pid, "cut", epochMs(monday, LocalTime.of(9, 0)), epochMs(monday, LocalTime.of(9, 30)), "CONFIRMED"),
            )
        }
        val tuesday = today.plusDays(6)
        for (pid in listOf("pro-5", "pro-6")) {
            dao.insertAppointment(
                AppointmentEntity("tue-1400-$pid", "other", pid, "cut", epochMs(tuesday, LocalTime.of(14, 0)), epochMs(tuesday, LocalTime.of(14, 30)), "CONFIRMED"),
            )
        }
        return ids
    }

    @Test
    fun `menu with 15000 old appointments and future ones matches menu with only future ones for any professional`() = runBlocking {
        val dbHistory = newDb()
        val dbFutureOnly = newDb()
        try {
            val ids = seedSixProfessionalsScenario(dbHistory)
            seedSixProfessionalsScenario(dbFutureOnly)
            insertOldHistory(dbHistory, ids, appointmentCount = 15_000, blockCount = 500)

            // Confirma que a nova query por janela não lê os 15 mil antigos nem os cancelados.
            val windowStart = today.minusDays(1).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
            val windowEnd = today.plusDays(8).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
            val queriedHistory = dbHistory.dao().confirmedAppointmentsOverlapping(windowStart, windowEnd)
            val queriedFutureOnly = dbFutureOnly.dao().confirmedAppointmentsOverlapping(windowStart, windowEnd)
            assertEquals(queriedFutureOnly, queriedHistory)
            assertTrue("Query por janela não deve trazer os 15 mil antigos", queriedHistory.size < 50)
            assertTrue("Query só deve retornar status CONFIRMED", queriedHistory.all { it.status == "CONFIRMED" })
            assertEquals(
                dbFutureOnly.dao().timeBlocksOverlapping(windowStart, windowEnd),
                dbHistory.dao().timeBlocksOverlapping(windowStart, windowEnd),
            )

            // Abre menu de dias escolhendo "Qualquer disponível" (opção 7 depois dos 6 profissionais).
            suspend fun reachAnyDateMenu(db: AppDatabase, chat: String): ProcessResult {
                send(db, "oi", chat)
                send(db, "1", chat)
                send(db, "1", chat)
                return send(db, "7", chat)
            }

            val dateFuture = reachAnyDateMenu(dbFutureOnly, "any-main")
            val dateHistory = reachAnyDateMenu(dbHistory, "any-main")
            assertEquals(Step.DATE, dateFuture.session.step)
            assertEquals(Step.DATE, dateHistory.session.step)
            assertEquals(dateFuture.reply, dateHistory.reply)
            // Cada menu guarda o id da própria mensagem: só ele difere entre os dois bancos.
            assertEquals(
                MenuSnapshot.read(dbFutureOnly.menus().get("any-main"))?.copy(outboxId = null),
                MenuSnapshot.read(dbHistory.menus().get("any-main"))?.copy(outboxId = null),
            )

            val dateReply = requireNotNull(dateHistory.reply)
            assertTrue(dateReply.contains("1️⃣ Hoje 16/09"))
            assertFalse("Quinta com folga de dia inteiro não pode aparecer:\n$dateReply", dateReply.contains("17/09"))
            assertFalse("Sexta lotada não pode aparecer:\n$dateReply", dateReply.contains("18/09"))
            assertTrue(dateReply.contains("19/09"))
            assertFalse("Domingo sem expediente não pode aparecer:\n$dateReply", dateReply.contains("20/09"))
            assertTrue(dateReply.contains("21/09"))
            assertTrue(dateReply.contains("22/09"))

            // Dia 1 (Hoje 16/09): página 1, página 2 ("Ver mais horários") e volta ("Horários anteriores") idênticas.
            val p1Future = send(dbFutureOnly, "1", "any-main")
            val p1History = send(dbHistory, "1", "any-main")
            assertEquals(Step.TIME, p1History.session.step)
            assertEquals(p1Future.reply, p1History.reply)
            assertTrue("09:30 livre (cancelado de pro-1 não ocupa):\n${p1History.reply}", p1History.reply!!.contains("1️⃣ 09:30"))
            assertFalse("10:00 ocupado nos 6 não pode aparecer:\n${p1History.reply}", p1History.reply!!.contains("10:00"))
            assertTrue("10:30 livre em pro-6 deve aparecer:\n${p1History.reply}", p1History.reply!!.contains("2️⃣ 10:30"))
            assertTrue(p1History.reply!!.contains("9️⃣ Ver mais horários"))

            val p2Future = send(dbFutureOnly, "9", "any-main")
            val p2History = send(dbHistory, "9", "any-main")
            assertEquals(p2Future.reply, p2History.reply)
            assertTrue(p2History.reply!!.contains("1️⃣ 14:00"))
            assertTrue(p2History.reply!!.contains("9️⃣ Horários anteriores"))

            val backFuture = send(dbFutureOnly, "9", "any-main")
            val backHistory = send(dbHistory, "9", "any-main")
            assertEquals(backFuture.reply, backHistory.reply)
            assertEquals(p1History.reply, backHistory.reply)

            // Compara o menu de horários de TODOS os demais dias oferecidos (2=Sáb 19/09, 3=Seg 21/09, 4=Ter 22/09).
            for (dayOption in listOf("2", "3", "4")) {
                val chat = "any-day-$dayOption"
                reachAnyDateMenu(dbFutureOnly, chat)
                reachAnyDateMenu(dbHistory, chat)
                val slotsFuture = send(dbFutureOnly, dayOption, chat)
                val slotsHistory = send(dbHistory, dayOption, chat)
                assertEquals("Dia $dayOption deve gerar o mesmo menu", slotsFuture.reply, slotsHistory.reply)
                assertEquals(
                    MenuSnapshot.read(dbFutureOnly.menus().get(chat))?.copy(outboxId = null),
                    MenuSnapshot.read(dbHistory.menus().get(chat))?.copy(outboxId = null),
                )
            }
        } finally {
            dbHistory.close()
            dbFutureOnly.close()
        }
    }

    @Test
    fun `appointment and time block starting before window start and ending inside still block slots`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            dao.saveClient(ClientEntity("client", "Maria", ""))
            dao.saveClient(ClientEntity("other", "Carlos", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 3500))
            dao.saveProfessional(ProfessionalEntity("pro-1", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-1", "cut"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            dao.saveWorkingHours(WorkingHoursEntity("wed", "pro-1", 3, 9 * 60, 12 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("thu", "pro-1", 4, 9 * 60, 12 * 60))

            // Começa 3 dias antes de today (estritamente antes até da folga de -1 dia da janela) e termina às 10:15 de today.
            val crossStart = AppointmentEntity(
                id = "cross-window",
                clientId = "other",
                professionalId = "pro-1",
                serviceId = "cut",
                startsAtEpochMs = epochMs(today.minusDays(3), LocalTime.of(18, 0)),
                endsAtEpochMs = epochMs(today, LocalTime.of(10, 15)),
                status = "CONFIRMED",
            )
            dao.insertAppointment(crossStart)

            send(db, "oi", "cross-partial")
            send(db, "1", "cross-partial")
            send(db, "1", "cross-partial")
            val datesPartial = send(db, "1", "cross-partial")
            assertEquals(Step.DATE, datesPartial.session.step)
            assertTrue(datesPartial.reply!!.contains("1️⃣ Hoje 16/09"))
            assertTrue(datesPartial.reply!!.contains("2️⃣ Amanhã 17/09"))

            val timesPartial = send(db, "1", "cross-partial")
            assertEquals(Step.TIME, timesPartial.session.step)
            val replyPartial = requireNotNull(timesPartial.reply)
            assertFalse("09:30 deve ficar bloqueado pelo agendamento que atravessa o início da janela:\n$replyPartial", replyPartial.contains("09:30"))
            assertFalse("10:00 deve ficar bloqueado pelo agendamento que atravessa o início da janela:\n$replyPartial", replyPartial.contains("10:00"))
            assertTrue("10:15, o fim do agendamento, deve ser o primeiro horário livre:\n$replyPartial", replyPartial.contains("1️⃣ 10:15"))

            // Quando esse mesmo agendamento cobre o expediente inteiro de hoje (até 12:00), Hoje some do dateMenu.
            dao.updateAppointment(crossStart.copy(endsAtEpochMs = epochMs(today, LocalTime.of(12, 0))))
            send(db, "oi", "cross-full")
            send(db, "1", "cross-full")
            send(db, "1", "cross-full")
            val datesFull = send(db, "1", "cross-full")
            assertEquals(Step.DATE, datesFull.session.step)
            assertFalse("Hoje totalmente coberto não pode aparecer:\n${datesFull.reply}", datesFull.reply!!.contains("Hoje"))
            assertTrue(datesFull.reply!!.contains("1️⃣ Amanhã 17/09"))

            // Mesmo cenário com TimeBlockEntity começando 5 dias antes da janela e terminando às 11:15 de today.
            assertTrue(BookingStore(db).cancel("cross-window"))
            dao.saveTimeBlock(
                TimeBlockEntity(
                    id = "long-block",
                    professionalId = "pro-1",
                    startsAtEpochMs = epochMs(today.minusDays(5), LocalTime.of(0, 0)),
                    endsAtEpochMs = epochMs(today, LocalTime.of(11, 15)),
                    reason = "Viagem",
                ),
            )
            send(db, "oi", "cross-block")
            send(db, "1", "cross-block")
            send(db, "1", "cross-block")
            send(db, "1", "cross-block")
            val timesBlock = send(db, "1", "cross-block")
            assertEquals(Step.TIME, timesBlock.session.step)
            val replyBlock = requireNotNull(timesBlock.reply)
            assertFalse(replyBlock.contains("09:30"))
            assertFalse(replyBlock.contains("10:00"))
            assertFalse(replyBlock.contains("10:30"))
            assertFalse(replyBlock.contains("11:00"))
            assertTrue("O primeiro horário livre após o bloqueio deve ser 11:15:\n$replyBlock", replyBlock.contains("1️⃣ 11:15"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `timezone change preserves exact blocking across UTC midnight boundary`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.dao()
            dao.saveClient(ClientEntity("client", "Maria", ""))
            dao.saveClient(ClientEntity("other", "Carlos", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 3500))
            dao.saveProfessional(ProfessionalEntity("pro-1", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-1", "cut"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (dow in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("am-$dow", "pro-1", dow, 8 * 60, 10 * 60))
                dao.saveWorkingHours(WorkingHoursEntity("pm-$dow", "pro-1", dow, 20 * 60, 22 * 60))
            }
            // Instante 2026-09-16T23:00:00Z = 20:00 em São Paulo (16/09) e 08:00 em Tóquio (17/09).
            val at = Instant.parse("2026-09-16T23:00:00Z").toEpochMilli()
            // Agendamento em [2026-09-17T00:00:00Z, 00:30:00Z) = 21:00 SP (16/09) / 09:00 Tóquio (17/09).
            dao.insertAppointment(
                AppointmentEntity(
                    id = "tz-appt",
                    clientId = "other",
                    professionalId = "pro-1",
                    serviceId = "cut",
                    startsAtEpochMs = Instant.parse("2026-09-17T00:00:00Z").toEpochMilli(),
                    endsAtEpochMs = Instant.parse("2026-09-17T00:30:00Z").toEpochMilli(),
                    status = "CONFIRMED",
                ),
            )

            // Em America/Sao_Paulo: Hoje é 16/09, 21:00 está ocupado, 20:30 e 21:30 livres.
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            listOf("oi", "1", "1", "1").forEach { send(db, it, "tz-sp", at) }
            val timesSp = send(db, "1", "tz-sp", at)
            assertEquals(Step.TIME, timesSp.session.step)
            assertTrue(timesSp.reply!!.contains("1️⃣ 20:30"))
            assertFalse("21:00 SP deve estar bloqueado:\n${timesSp.reply}", timesSp.reply!!.contains("21:00"))
            assertTrue(timesSp.reply!!.contains("2️⃣ 21:30"))

            // Troca o fuso para Asia/Tokyo: Hoje já é 17/09, 09:00 está ocupado, 08:30 e 09:30 livres.
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = "Asia/Tokyo"))
            listOf("oi", "1", "1").forEach { send(db, it, "tz-jp", at) }
            val datesJp = send(db, "1", "tz-jp", at)
            assertTrue(datesJp.reply!!.contains("1️⃣ Hoje 17/09"))
            val timesJp = send(db, "1", "tz-jp", at)
            assertEquals(Step.TIME, timesJp.session.step)
            assertTrue(timesJp.reply!!.contains("1️⃣ 08:30"))
            assertFalse("09:00 Tóquio deve estar bloqueado pelo mesmo agendamento:\n${timesJp.reply}", timesJp.reply!!.contains("09:00"))
            assertTrue(timesJp.reply!!.contains("2️⃣ 09:30"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `reschedule with 15000 old appointments hides day when only original slot exists and handles target outside 7-day window`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            dao.saveClient(ClientEntity("client", "Maria", ""))
            dao.saveClient(ClientEntity("other", "Carlos", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 3500))
            dao.saveProfessional(ProfessionalEntity("pro-1", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-1", "cut"))
            dao.saveWorkingHours(WorkingHoursEntity("wed-one", "pro-1", 3, 10 * 60, 10 * 60 + 30))
            dao.saveWorkingHours(WorkingHoursEntity("thu-two", "pro-1", 4, 9 * 60, 10 * 60))
            insertOldHistory(db, listOf("pro-1"), appointmentCount = 15_000, blockCount = 100)

            // Caso A: único horário de hoje (10:00) é o próprio agendamento sendo remarcado -> Hoje não pode aparecer.
            dao.insertAppointment(
                AppointmentEntity("orig-today", "client", "pro-1", "cut", epochMs(today, LocalTime.of(10, 0)), epochMs(today, LocalTime.of(10, 30)), "CONFIRMED"),
            )
            send(db, "agendamentos", "resched-today")
            send(db, "1", "resched-today")
            val datesToday = send(db, "1", "resched-today")
            assertEquals(Step.DATE, datesToday.session.step)
            assertFalse("Hoje só tem o horário original excluído e não pode aparecer:\n${datesToday.reply}", datesToday.reply!!.contains("Hoje"))
            assertTrue(datesToday.reply!!.contains("1️⃣ Amanhã 17/09"))

            // Caso B: alvo da remarcação está fora da janela de 7 dias (+20 dias) -> ainda remarca para Hoje 10:00.
            assertTrue(BookingStore(db).cancel("orig-today"))
            val farDate = today.plusDays(20)
            dao.insertAppointment(
                AppointmentEntity("orig-far", "client", "pro-1", "cut", epochMs(farDate, LocalTime.of(10, 0)), epochMs(farDate, LocalTime.of(10, 30)), "CONFIRMED"),
            )
            send(db, "agendamentos", "resched-far")
            send(db, "1", "resched-far")
            val datesFar = send(db, "1", "resched-far")
            assertEquals(Step.DATE, datesFar.session.step)
            assertTrue(datesFar.reply!!.contains("1️⃣ Hoje 16/09"))
            val timesFar = send(db, "1", "resched-far")
            assertEquals(Step.TIME, timesFar.session.step)
            assertTrue(timesFar.reply!!.contains("1️⃣ 10:00"))
            assertEquals(Step.REVIEW, send(db, "1", "resched-far").session.step)
            assertEquals(Step.COMPLETE, send(db, "1", "resched-far").session.step)
            assertEquals(epochMs(today, LocalTime.of(10, 0)), dao.appointment("orig-far")!!.startsAtEpochMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `overnight shift completes dateMenu to timeMenu to confirm without no_slots_warning loop`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            dao.saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
            dao.saveService(ServiceEntity("night", "Corte Noturno", 60, 5000))
            dao.saveProfessional(ProfessionalEntity("pro-1", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-1", "night"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "night"))
            dao.saveWorkingHours(WorkingHoursEntity("wed-late", "pro-1", today.dayOfWeek.value, 23 * 60 + 30, 24 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("thu-early", "pro-1", today.plusDays(1).dayOfWeek.value, 0, 30))

            val evening = epochMs(today, LocalTime.of(20, 0))
            send(db, "oi", "ov-flow", evening)
            send(db, "1", "ov-flow", evening) // Agendar
            send(db, "1", "ov-flow", evening) // Corte Noturno (60 min)
            val dates = send(db, "1", "ov-flow", evening) // João
            assertEquals(Step.DATE, dates.session.step)
            assertTrue("Hoje deve aparecer:\n${dates.reply}", dates.reply!!.contains("1️⃣ Hoje 16/09"))
            assertFalse("Amanhã só tem 30 min e não pode aparecer:\n${dates.reply}", dates.reply!!.contains("17/09"))

            val times = send(db, "1", "ov-flow", evening)
            assertEquals(Step.TIME, times.session.step)
            assertFalse("Não deve cair no loop no_slots_warning:\n${times.reply}", times.reply!!.contains("Sem horários livres nesse dia"))
            assertTrue("23:30 deve aparecer como opção 1:\n${times.reply}", times.reply!!.contains("1️⃣ 23:30"))

            val review = send(db, "1", "ov-flow", evening)
            assertEquals(Step.REVIEW, review.session.step)
            assertFalse("Não deve voltar com aviso de sem horários:\n${review.reply}", review.reply!!.contains("Sem horários livres nesse dia"))
            assertTrue(review.reply!!.contains("*Hora:* 23:30"))

            val confirmed = send(db, "1", "ov-flow", evening)
            assertEquals(Step.COMPLETE, confirmed.session.step)
            val booking = requireNotNull(dao.appointment(requireNotNull(confirmed.bookingId)))
            assertEquals("pro-1", booking.professionalId)
            assertEquals(epochMs(today, LocalTime.of(23, 30)), booking.startsAtEpochMs)
            assertEquals(epochMs(today.plusDays(1), LocalTime.of(0, 30)), booking.endsAtEpochMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `any professional picks barber whose shift crosses midnight when other barber stops at 24_00`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            dao.saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
            dao.saveService(ServiceEntity("night", "Corte Noturno", 60, 5000))
            dao.saveProfessional(ProfessionalEntity("pro-a", "André"))
            dao.saveProfessional(ProfessionalEntity("pro-b", "Bruno"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-a", "night"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-b", "night"))
            // André para às 24:00 (oferece 23:00, não 23:30); Bruno cruza a meia-noite (oferece 23:30).
            dao.saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", today.dayOfWeek.value, 23 * 60, 24 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", today.dayOfWeek.value, 23 * 60 + 30, 24 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("thu-b", "pro-b", today.plusDays(1).dayOfWeek.value, 0, 30))

            val evening = epochMs(today, LocalTime.of(20, 0))
            send(db, "oi", "ov-any", evening)
            send(db, "1", "ov-any", evening) // Agendar
            send(db, "1", "ov-any", evening) // Corte Noturno (60 min)
            val dates = send(db, "3", "ov-any", evening) // 1=André, 2=Bruno, 3=Qualquer disponível
            assertEquals(Step.DATE, dates.session.step)
            assertTrue(dates.reply!!.contains("1️⃣ Hoje 16/09"))

            val times = send(db, "1", "ov-any", evening)
            assertEquals(Step.TIME, times.session.step)
            assertTrue("23:00 de André deve aparecer:\n${times.reply}", times.reply!!.contains("1️⃣ 23:00"))
            assertTrue("23:30 de Bruno deve aparecer:\n${times.reply}", times.reply!!.contains("2️⃣ 23:30"))

            val review = send(db, "2", "ov-any", evening)
            assertEquals(Step.REVIEW, review.session.step)
            assertTrue(review.reply!!.contains("*Hora:* 23:30"))

            val confirmed = send(db, "1", "ov-any", evening)
            assertEquals(Step.COMPLETE, confirmed.session.step)
            assertEquals("pro-b", confirmed.session.professional)
            assertTrue(confirmed.reply!!.contains("Bruno"))
            val booking = requireNotNull(dao.appointment(requireNotNull(confirmed.bookingId)))
            assertEquals("pro-b", booking.professionalId)
            assertEquals(epochMs(today, LocalTime.of(23, 30)), booking.startsAtEpochMs)
            assertEquals(epochMs(today.plusDays(1), LocalTime.of(0, 30)), booking.endsAtEpochMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `concurrent overnight booking race at confirm and time selection returns occupied warning instead of unavailable`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            dao.saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
            dao.saveClient(ClientEntity("other", "Carlos", "", source = null, nameConfirmed = true))
            dao.saveService(ServiceEntity("night", "Corte Noturno", 60, 5000))
            dao.saveProfessional(ProfessionalEntity("pro-1", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("pro-1", "night"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "night"))
            dao.saveWorkingHours(WorkingHoursEntity("wed-late", "pro-1", today.dayOfWeek.value, 22 * 60 + 30, 24 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("thu-early", "pro-1", today.plusDays(1).dayOfWeek.value, 0, 30))

            val evening = epochMs(today, LocalTime.of(20, 0))
            // chat-confirm chega ao REVIEW em 23:30; chat-time fica no menu TIME vendo 1=22:30 e 2=23:30.
            send(db, "oi", "ov-confirm", evening)
            send(db, "1", "ov-confirm", evening)
            send(db, "1", "ov-confirm", evening)
            send(db, "1", "ov-confirm", evening)
            val times1 = send(db, "1", "ov-confirm", evening)
            assertEquals(Step.TIME, times1.session.step)
            assertTrue(times1.reply!!.contains("1️⃣ 22:30"))
            assertTrue(times1.reply!!.contains("2️⃣ 23:30"))
            val review = send(db, "2", "ov-confirm", evening)
            assertEquals(Step.REVIEW, review.session.step)
            assertTrue(review.reply!!.contains("*Hora:* 23:30"))

            send(db, "oi", "ov-time", evening)
            send(db, "1", "ov-time", evening)
            send(db, "1", "ov-time", evening)
            send(db, "1", "ov-time", evening)
            val times2 = send(db, "1", "ov-time", evening)
            assertEquals(Step.TIME, times2.session.step)
            assertTrue(times2.reply!!.contains("2️⃣ 23:30"))

            // Corrida: outro cliente reserva 23:30-00:30 antes da confirmação e antes da seleção em ov-time.
            assertTrue(
                BookingStore(db).reserve(
                    AppointmentEntity(
                        id = "race-win",
                        clientId = "other",
                        professionalId = "pro-1",
                        serviceId = "night",
                        startsAtEpochMs = epochMs(today, LocalTime.of(23, 30)),
                        endsAtEpochMs = epochMs(today.plusDays(1), LocalTime.of(0, 30)),
                        status = "CONFIRMED",
                    ),
                ),
            )

            val confirmRace = send(db, "1", "ov-confirm", evening)
            assertEquals(Step.TIME, confirmRace.session.step)
            assertTrue("Deve reportar ocupado no confirm:\n${confirmRace.reply}", confirmRace.reply!!.contains("Esse horário acabou de ser ocupado."))
            assertFalse("Não pode reportar indisponível:\n${confirmRace.reply}", confirmRace.reply!!.contains("Esse horário não está mais disponível."))
            assertTrue("22:30 deve continuar livre:\n${confirmRace.reply}", confirmRace.reply!!.contains("1️⃣ 22:30"))
            assertFalse(confirmRace.reply!!.contains("23:30"))

            val timeRace = send(db, "2", "ov-time", evening)
            assertEquals(Step.TIME, timeRace.session.step)
            assertTrue("Deve reportar ocupado na seleção:\n${timeRace.reply}", timeRace.reply!!.contains("Esse horário acabou de ser ocupado. Escolha outro:"))
            assertFalse("Não pode reportar indisponível:\n${timeRace.reply}", timeRace.reply!!.contains("Esse horário não está mais disponível."))
            assertTrue(timeRace.reply!!.contains("1️⃣ 22:30"))
        } finally {
            db.close()
        }
    }
}
