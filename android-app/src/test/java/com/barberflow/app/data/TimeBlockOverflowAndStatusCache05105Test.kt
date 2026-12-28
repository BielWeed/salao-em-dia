package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.FormattedTimeBlock
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.formatTimeBlockForPanel
import com.barberflow.app.instalacao.TimezoneChangeImpact
import com.barberflow.app.instalacao.evaluateTimezoneChangeImpact
import com.barberflow.app.isAllDayBlock
import com.barberflow.app.isSingleDayAllDayBlock
import com.barberflow.app.messaging.ConversationStatusCounts
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.STATUS_COUNTS_CACHE_MAX_TTL_MS
import com.barberflow.app.messaging.readConversationStatusCounts
import com.barberflow.app.reanchorAllDayTimeBlock
import com.barberflow.app.saveBusinessTimezone
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.annotation.Config

/**
 * Regressoes do lote 05105:
 * 1) Evita ArithmeticException por overflow de Long em time_blocks extremos (isAllDayBlock,
 *    isSingleDayAllDayBlock, formatTimeBlockForPanel, reanchorAllDayTimeBlock,
 *    saveBusinessTimezone e evaluateTimezoneChangeImpact).
 * 2) Invalida statusCountsCaches em DataMaintenanceLock.notifyMaintenanceReset() (incluindo
 *    erase, restoreJson, leituras concorrentes em voo e preservacao com markDatabaseUntouched).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimeBlockOverflowAndStatusCache05105Test {
    private val baseNow = 1_750_000_000_000L
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun waConversationId(hexChar: Char): String = "wa:" + hexChar.toString().repeat(64)

    private fun binding(
        conversationId: String,
        clientId: String? = null,
        paused: Boolean = false,
        blocked: Boolean = false,
        pausedAt: Long = 0L,
    ) = MessagingBindingEntity(
        conversationId = conversationId,
        displayLabel = "Contato $conversationId",
        clientId = clientId,
        paused = paused,
        lastSeenAt = baseNow,
        blocked = blocked,
        pausedAt = pausedAt,
    )

    @Test(timeout = 30_000)
    fun `isAllDayBlock and isSingleDayAllDayBlock handle extreme Long timestamps and DST transitions without overflow`() {
        val utc = ZoneId.of("UTC")
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val newYork = ZoneId.of("America/New_York")

        val minInstant = Instant.ofEpochMilli(Long.MIN_VALUE)
        val minPlusOne = Instant.ofEpochMilli(Long.MIN_VALUE + 1L)
        val maxMinusOne = Instant.ofEpochMilli(Long.MAX_VALUE - 1L)
        val maxInstant = Instant.ofEpochMilli(Long.MAX_VALUE)

        // Timestamps extremos nunca podem lancar ArithmeticException.
        for (zone in listOf(utc, saoPaulo, ZoneId.of("UTC+9"), ZoneId.of("Pacific/Honolulu"))) {
            assertFalse(isAllDayBlock(minInstant, maxInstant, zone))
            assertFalse(isAllDayBlock(minInstant, minPlusOne, zone))
            assertFalse(isAllDayBlock(maxMinusOne, maxInstant, zone))
            assertFalse(isSingleDayAllDayBlock(minInstant, maxInstant, zone))
            assertFalse(isSingleDayAllDayBlock(minInstant, minPlusOne, zone))
            assertFalse(isSingleDayAllDayBlock(maxMinusOne, maxInstant, zone))
        }

        // Dia inteiro unico vs multi-dia vs parcial vs invertido/vazio.
        val christmas = LocalDate.of(2026, 12, 25)
        val dayStart = christmas.atStartOfDay(saoPaulo).toInstant()
        val nextDayStart = christmas.plusDays(1).atStartOfDay(saoPaulo).toInstant()
        val twoDaysEnd = christmas.plusDays(2).atStartOfDay(saoPaulo).toInstant()
        val midday = christmas.atTime(12, 0).atZone(saoPaulo).toInstant()

        assertTrue(isAllDayBlock(dayStart, nextDayStart, saoPaulo))
        assertTrue(isSingleDayAllDayBlock(dayStart, nextDayStart, saoPaulo))

        assertTrue(isAllDayBlock(dayStart, twoDaysEnd, saoPaulo))
        assertFalse(isSingleDayAllDayBlock(dayStart, twoDaysEnd, saoPaulo))

        assertFalse(isAllDayBlock(dayStart, midday, saoPaulo))
        assertFalse(isSingleDayAllDayBlock(dayStart, midday, saoPaulo))
        assertFalse(isAllDayBlock(dayStart, dayStart, saoPaulo))
        assertFalse(isSingleDayAllDayBlock(dayStart, dayStart, saoPaulo))
        assertFalse(isAllDayBlock(nextDayStart, dayStart, saoPaulo))
        assertFalse(isSingleDayAllDayBlock(nextDayStart, dayStart, saoPaulo))

        // DST: dia curto (23h) e dia longo (25h) em New York, alem de meia-noite pulada em Sao Paulo.
        val nySpring = LocalDate.of(2026, 3, 8)
        assertTrue(isAllDayBlock(nySpring.atStartOfDay(newYork).toInstant(), nySpring.plusDays(1).atStartOfDay(newYork).toInstant(), newYork))
        assertTrue(isSingleDayAllDayBlock(nySpring.atStartOfDay(newYork).toInstant(), nySpring.plusDays(1).atStartOfDay(newYork).toInstant(), newYork))

        val nyFall = LocalDate.of(2026, 11, 1)
        assertTrue(isAllDayBlock(nyFall.atStartOfDay(newYork).toInstant(), nyFall.plusDays(1).atStartOfDay(newYork).toInstant(), newYork))
        assertTrue(isSingleDayAllDayBlock(nyFall.atStartOfDay(newYork).toInstant(), nyFall.plusDays(1).atStartOfDay(newYork).toInstant(), newYork))

        val spSkippedMidnight = LocalDate.of(2018, 11, 4)
        assertTrue(
            isAllDayBlock(
                spSkippedMidnight.atStartOfDay(saoPaulo).toInstant(),
                spSkippedMidnight.plusDays(1).atStartOfDay(saoPaulo).toInstant(),
                saoPaulo,
            ),
        )
        assertTrue(
            isSingleDayAllDayBlock(
                spSkippedMidnight.atStartOfDay(saoPaulo).toInstant(),
                spSkippedMidnight.plusDays(1).atStartOfDay(saoPaulo).toInstant(),
                saoPaulo,
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `formatTimeBlockForPanel formats single day multi day partial and extreme blocks safely`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val utc = ZoneId.of("UTC")
        val date = LocalDate.of(2026, 12, 25)

        val singleDay = TimeBlockEntity(
            id = "b-single",
            professionalId = "p1",
            startsAtEpochMs = date.atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = date.plusDays(1).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            reason = "Folga",
        )
        assertEquals(
            FormattedTimeBlock(
                id = "b-single",
                blockDate = "25/12/2026",
                blockRange = "Dia inteiro",
                removeContentDescription = "Remover bloqueio de 25/12/2026, Dia inteiro",
            ),
            formatTimeBlockForPanel(singleDay, saoPaulo),
        )

        val multiDay = TimeBlockEntity(
            id = "b-multi",
            professionalId = "p1",
            startsAtEpochMs = date.atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = date.plusDays(2).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            reason = "Recesso",
        )
        assertEquals(
            FormattedTimeBlock(
                id = "b-multi",
                blockDate = "25/12/2026",
                blockRange = "00:00 até 27/12/2026 00:00",
                removeContentDescription = "Remover bloqueio de 25/12/2026, 00:00 até 27/12/2026 00:00",
            ),
            formatTimeBlockForPanel(multiDay, saoPaulo),
        )

        val partial = TimeBlockEntity(
            id = "b-partial",
            professionalId = "p1",
            startsAtEpochMs = date.atTime(9, 0).atZone(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = date.atTime(12, 30).atZone(saoPaulo).toInstant().toEpochMilli(),
            reason = "Consulta",
        )
        assertEquals(
            FormattedTimeBlock(
                id = "b-partial",
                blockDate = "25/12/2026",
                blockRange = "09:00 até 25/12/2026 12:30",
                removeContentDescription = "Remover bloqueio de 25/12/2026, 09:00 até 25/12/2026 12:30",
            ),
            formatTimeBlockForPanel(partial, saoPaulo),
        )

        val extremeSpan = TimeBlockEntity("b-ext", "p1", Long.MIN_VALUE, Long.MAX_VALUE, "Extremo")
        for (zone in listOf(utc, saoPaulo)) {
            val formatted = formatTimeBlockForPanel(extremeSpan, zone)
            assertEquals("b-ext", formatted.id)
            assertTrue(formatted.blockRange != "Dia inteiro")
            assertTrue(formatted.blockRange.contains(" até "))
            assertEquals(
                "Remover bloqueio de ${formatted.blockDate}, ${formatted.blockRange}",
                formatted.removeContentDescription,
            )
        }

        val maxTail = TimeBlockEntity("b-max-tail", "p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE, "Borda")
        val formattedMaxTail = formatTimeBlockForPanel(maxTail, utc)
        assertEquals("b-max-tail", formattedMaxTail.id)
        assertTrue(formattedMaxTail.blockRange.contains(" até "))
    }

    @Test(timeout = 30_000)
    fun `reanchorAllDayTimeBlock handles extreme Long bounds and year 292278994 UTC plus 9 to Honolulu overflow safely`() {
        val utcPlus9 = ZoneId.of("UTC+9")
        val honolulu = ZoneId.of("Pacific/Honolulu")
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")

        val extreme = TimeBlockEntity("b-ext", "p1", Long.MIN_VALUE, Long.MAX_VALUE, "Extremo")
        assertNull(reanchorAllDayTimeBlock(extreme, saoPaulo, rioBranco))
        assertNull(reanchorAllDayTimeBlock(extreme, ZoneId.of("UTC"), saoPaulo))

        // Borda positiva: dia inteiro valido em UTC+9 no ano 292278994 cuja meia-noite final
        // estoura Long.MAX_VALUE ao reancorar para Pacific/Honolulu (UTC-10).
        val upperStartDate = LocalDate.of(292_278_994, 8, 16)
        val upperEndDate = LocalDate.of(292_278_994, 8, 17)
        val upperStartMs = upperStartDate.atStartOfDay(utcPlus9).toInstant().toEpochMilli()
        val upperEndMs = upperEndDate.atStartOfDay(utcPlus9).toInstant().toEpochMilli()
        assertTrue(
            isAllDayBlock(
                Instant.ofEpochMilli(upperStartMs),
                Instant.ofEpochMilli(upperEndMs),
                utcPlus9,
            ),
        )
        val upperEdgeBlock = TimeBlockEntity("edge-292278994", "p1", upperStartMs, upperEndMs, "Borda superior")
        assertNull(reanchorAllDayTimeBlock(upperEdgeBlock, oldZone = utcPlus9, newZone = honolulu))

        // Borda negativa: dia inteiro valido em Pacific/Honolulu cuja meia-noite inicial
        // estoura Long.MIN_VALUE ao reancorar para UTC+9.
        val lowerStartDate = LocalDate.of(-292_275_055, 5, 17)
        val lowerEndDate = LocalDate.of(-292_275_055, 5, 18)
        val lowerStartMs = lowerStartDate.atStartOfDay(honolulu).toInstant().toEpochMilli()
        val lowerEndMs = lowerEndDate.atStartOfDay(honolulu).toInstant().toEpochMilli()
        assertTrue(
            isAllDayBlock(
                Instant.ofEpochMilli(lowerStartMs),
                Instant.ofEpochMilli(lowerEndMs),
                honolulu,
            ),
        )
        val lowerEdgeBlock = TimeBlockEntity("edge-min", "p1", lowerStartMs, lowerEndMs, "Borda inferior")
        assertNull(reanchorAllDayTimeBlock(lowerEdgeBlock, oldZone = honolulu, newZone = utcPlus9))

        // Bloco normal continua sendo reancorado corretamente.
        val normalDate = LocalDate.of(2026, 12, 25)
        val normalBlock = TimeBlockEntity(
            id = "b-normal",
            professionalId = "p1",
            startsAtEpochMs = normalDate.atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = normalDate.plusDays(1).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            reason = "Natal",
        )
        val reanchored = reanchorAllDayTimeBlock(normalBlock, saoPaulo, rioBranco)
        assertNotNull(reanchored)
        assertEquals(normalDate.atStartOfDay(rioBranco).toInstant().toEpochMilli(), reanchored!!.startsAtEpochMs)
        assertEquals(normalDate.plusDays(1).atStartOfDay(rioBranco).toInstant().toEpochMilli(), reanchored.endsAtEpochMs)
    }

    @Test(timeout = 30_000)
    fun `saveBusinessTimezone preserves extreme time blocks and reanchors normal all day blocks in same transaction`() = runBlocking {
        val dao = db.dao()
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")
        val normalDate = LocalDate.of(2026, 12, 25)

        dao.saveProfessional(ProfessionalEntity("p1", "Carlos"))
        dao.saveSettings(BotSettingsEntity(paused = true, timezone = saoPaulo.id))
        val extremeBlock = TimeBlockEntity("b-ext", "p1", Long.MIN_VALUE, Long.MAX_VALUE, "Extremo")
        val normalBlock = TimeBlockEntity(
            id = "b-normal",
            professionalId = "p1",
            startsAtEpochMs = normalDate.atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = normalDate.plusDays(1).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            reason = "Folga",
        )
        dao.saveTimeBlocks(listOf(extremeBlock, normalBlock))

        val adjusted = saveBusinessTimezone(db, rioBranco)
        assertEquals(1, adjusted)
        assertEquals(rioBranco.id, dao.settingsValue()?.timezone)

        val stored = dao.allTimeBlocks().associateBy { it.id }
        assertEquals(extremeBlock, stored["b-ext"])
        assertEquals(normalDate.atStartOfDay(rioBranco).toInstant().toEpochMilli(), stored["b-normal"]?.startsAtEpochMs)
        assertEquals(normalDate.plusDays(1).atStartOfDay(rioBranco).toInstant().toEpochMilli(), stored["b-normal"]?.endsAtEpochMs)

        // Tambem valida troca UTC+9 -> Pacific/Honolulu com bloco na borda 292278994 + bloco normal.
        val utcPlus9 = ZoneId.of("UTC+9")
        val honolulu = ZoneId.of("Pacific/Honolulu")
        dao.saveSettings(BotSettingsEntity(paused = true, timezone = utcPlus9.id))
        val edgeStartDate = LocalDate.of(292_278_994, 8, 16)
        val edgeEndDate = LocalDate.of(292_278_994, 8, 17)
        val edgeBlock = TimeBlockEntity(
            id = "b-edge",
            professionalId = "p1",
            startsAtEpochMs = edgeStartDate.atStartOfDay(utcPlus9).toInstant().toEpochMilli(),
            endsAtEpochMs = edgeEndDate.atStartOfDay(utcPlus9).toInstant().toEpochMilli(),
            reason = "Borda",
        )
        val normalInUtc9 = TimeBlockEntity(
            id = "b-normal-9",
            professionalId = "p1",
            startsAtEpochMs = normalDate.atStartOfDay(utcPlus9).toInstant().toEpochMilli(),
            endsAtEpochMs = normalDate.plusDays(1).atStartOfDay(utcPlus9).toInstant().toEpochMilli(),
            reason = "Folga UTC9",
        )
        dao.deleteTimeBlock("b-ext")
        dao.deleteTimeBlock("b-normal")
        dao.saveTimeBlocks(listOf(edgeBlock, normalInUtc9))

        val adjustedEdgeRun = saveBusinessTimezone(db, honolulu)
        assertEquals(1, adjustedEdgeRun)
        assertEquals(honolulu.id, dao.settingsValue()?.timezone)

        val storedAfterEdge = dao.allTimeBlocks().associateBy { it.id }
        assertEquals(edgeBlock, storedAfterEdge["b-edge"])
        assertEquals(normalDate.atStartOfDay(honolulu).toInstant().toEpochMilli(), storedAfterEdge["b-normal-9"]?.startsAtEpochMs)
        assertEquals(normalDate.plusDays(1).atStartOfDay(honolulu).toInstant().toEpochMilli(), storedAfterEdge["b-normal-9"]?.endsAtEpochMs)
    }

    @Test(timeout = 30_000)
    fun `evaluateTimezoneChangeImpact handles extreme MIN to MAX time block without overflow`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")
        val futureDate = LocalDate.of(2026, 12, 25)

        val extremeBlock = TimeBlockEntity("b-ext", "p1", Long.MIN_VALUE, Long.MAX_VALUE, "Extremo")
        val allDayBlock = TimeBlockEntity(
            id = "b-allday",
            professionalId = "p1",
            startsAtEpochMs = futureDate.atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = futureDate.plusDays(1).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            reason = "Dia inteiro",
        )

        val impact = evaluateTimezoneChangeImpact(
            oldZone = saoPaulo,
            newZone = rioBranco,
            appointments = emptyList(),
            timeBlocks = listOf(extremeBlock, allDayBlock),
            nowEpochMs = baseNow,
        )
        assertEquals(TimezoneChangeImpact(affectedAppointments = 0, affectedPartialBlocks = 1), impact)
        assertTrue(impact.requiresConfirmation)
    }

    @Test(timeout = 30_000)
    fun `notifyMaintenanceReset invalidates readConversationStatusCounts cache immediately inside 5s TTL`() = runBlocking {
        val mono = 10_000L
        db.dao().saveMessagingBinding(binding(waConversationId('1'), paused = true, pausedAt = 0L))

        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }

        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono, fetcher),
        )
        assertEquals(1, fetchCount.get())

        // Escrita crua fora de Room DAO nao aciona InvalidationTracker: dentro do TTL de 5s, cache segue servido.
        db.openHelper.writableDatabase.execSQL("DELETE FROM messaging_bindings")
        val withinTtl = mono + 500L
        assertTrue(withinTtl - mono < STATUS_COUNTS_CACHE_MAX_TTL_MS)
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, withinTtl, fetcher),
        )
        assertEquals(1, fetchCount.get())

        // notifyMaintenanceReset invalida imediatamente mesmo dentro do TTL de 5s.
        DataMaintenanceLock.notifyMaintenanceReset()
        assertEquals(
            ConversationStatusCounts(needsYou = 0, blocked = 0),
            readConversationStatusCounts(db, baseNow, withinTtl, fetcher),
        )
        assertEquals(2, fetchCount.get())
    }

    @Test(timeout = 30_000)
    fun `LocalDataTransfer erase invalidates readConversationStatusCounts cache immediately inside 5s TTL`() = runBlocking {
        val mono = 20_000L
        db.dao().saveClient(ClientEntity("c1", "Maria", ""))
        db.dao().saveMessagingBinding(binding(waConversationId('2'), clientId = "c1", paused = true, pausedAt = 0L))

        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }

        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono, fetcher),
        )
        assertEquals(1, fetchCount.get())
        // Confirma cache quente antes do erase.
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono + 500L, fetcher),
        )
        assertEquals(1, fetchCount.get())

        LocalDataTransfer(db, now = { baseNow }).erase()

        val afterEraseMono = mono + 1_000L
        assertTrue(afterEraseMono - mono < STATUS_COUNTS_CACHE_MAX_TTL_MS)
        assertEquals(
            ConversationStatusCounts(needsYou = 0, blocked = 0),
            readConversationStatusCounts(db, baseNow, afterEraseMono, fetcher),
        )
        assertEquals(2, fetchCount.get())
    }

    @Test(timeout = 30_000)
    fun `LocalDataTransfer restoreJson invalidates readConversationStatusCounts cache immediately inside 5s TTL`() = runBlocking {
        val mono = 30_000L
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
        dao.saveClient(ClientEntity("c-blk", "Cliente Bloqueado", ""))
        dao.saveMessagingBinding(
            binding(
                conversationId = waConversationId('a'),
                clientId = "c-blk",
                paused = true,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        val backupJson = LocalDataTransfer(db, now = { baseNow }).exportJson()

        // Troca o estado local para 2 conversas pausadas e aquece o cache.
        db.openHelper.writableDatabase.execSQL("DELETE FROM messaging_bindings")
        dao.saveClient(ClientEntity("c-p1", "Cliente Um", ""))
        dao.saveClient(ClientEntity("c-p2", "Cliente Dois", ""))
        dao.saveMessagingBinding(binding(waConversationId('b'), clientId = "c-p1", paused = true, pausedAt = 0L))
        dao.saveMessagingBinding(binding(waConversationId('c'), clientId = "c-p2", paused = true, pausedAt = 0L))

        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }

        assertEquals(
            ConversationStatusCounts(needsYou = 2, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono, fetcher),
        )
        assertEquals(1, fetchCount.get())
        assertEquals(
            ConversationStatusCounts(needsYou = 2, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono + 500L, fetcher),
        )
        assertEquals(1, fetchCount.get())

        LocalDataTransfer(db, now = { baseNow }).restoreJson(backupJson)

        val afterRestoreMono = mono + 1_000L
        assertTrue(afterRestoreMono - mono < STATUS_COUNTS_CACHE_MAX_TTL_MS)
        assertEquals(
            ConversationStatusCounts(needsYou = 0, blocked = 1),
            readConversationStatusCounts(db, baseNow, afterRestoreMono, fetcher),
        )
        assertEquals(2, fetchCount.get())
    }

    @Test(timeout = 30_000)
    fun `in flight readConversationStatusCounts does not resurrect stale cache entry after notifyMaintenanceReset`() = runBlocking {
        withTimeout(10_000) {
            val mono = 40_000L
            db.dao().saveMessagingBinding(binding(waConversationId('d'), paused = true, pausedAt = 0L))

            val fetchEntered = CompletableDeferred<Unit>()
            val allowFetchReturn = CompletableDeferred<Unit>()

            val inFlight = async(Dispatchers.IO) {
                readConversationStatusCounts(db, baseNow, mono) {
                    val staleRows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
                    fetchEntered.complete(Unit)
                    allowFetchReturn.await()
                    staleRows
                }
            }

            fetchEntered.await()
            // Remove via SQL cru (sem InvalidationTracker) e dispara o reset de manutencao enquanto a leitura esta em voo.
            db.openHelper.writableDatabase.execSQL("DELETE FROM messaging_bindings")
            DataMaintenanceLock.notifyMaintenanceReset()
            allowFetchReturn.complete(Unit)

            // A leitura que ja estava em voo devolve o snapshot que leu, mas nao pode gravar entrada obsoleta no cache.
            assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), inFlight.await())

            val followUpFetches = AtomicInteger(0)
            val followUp = readConversationStatusCounts(db, baseNow, mono + 500L) {
                followUpFetches.incrementAndGet()
                db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
            }
            assertEquals(ConversationStatusCounts(needsYou = 0, blocked = 0), followUp)
            assertEquals(1, followUpFetches.get())
        }
    }

    @Test(timeout = 30_000)
    fun `markDatabaseUntouched inside withMaintenance preserves status counts cache without spurious reset`() = runBlocking {
        val mono = 50_000L
        db.dao().saveMessagingBinding(binding(waConversationId('e'), paused = true, pausedAt = 0L))

        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }

        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono, fetcher),
        )
        assertEquals(1, fetchCount.get())

        DataMaintenanceLock.withMaintenance {
            DataMaintenanceLock.markDatabaseUntouched()
        }
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono + 500L, fetcher),
        )
        assertEquals(1, fetchCount.get())

        val failedBeforeWrite = runCatching {
            DataMaintenanceLock.withMaintenance {
                DataMaintenanceLock.markDatabaseUntouched()
                throw IllegalStateException("falha antes de tocar no banco")
            }
        }
        assertTrue(failedBeforeWrite.exceptionOrNull() is IllegalStateException)
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono + 1_000L, fetcher),
        )
        assertEquals(1, fetchCount.get())

        // Sem markDatabaseUntouched, o reset ocorre normalmente e forca nova leitura.
        DataMaintenanceLock.withMaintenance {}
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, baseNow, mono + 1_500L, fetcher),
        )
        assertEquals(2, fetchCount.get())
    }
}
