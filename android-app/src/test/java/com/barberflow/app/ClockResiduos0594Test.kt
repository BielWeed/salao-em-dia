package com.barberflow.app

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.AgendaTimelineRow
import com.barberflow.app.agenda.FreeSlotRange
import com.barberflow.app.agenda.buildDayTimeline
import com.barberflow.app.agenda.freeGaps
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.estadoDaConversa
import com.barberflow.app.clientesconversas.linhaDeVolta
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.quandoEscreveu
import com.barberflow.app.clientesconversas.voltaEmDaPausa
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.messaging.FUTURE_GENERATION_TOLERANCE_MS
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.SendResult
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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

/**
 * Guardas de overflow/underflow de relogio do lote 0.5.94-clock-residuos:
 * 1) BlindWindowNotice.isExpiredReference (via retryPending);
 * 2) ConversaEstado.saturatingResumeAt (voltaEmDaPausa e peloPedido);
 * 3) OutboxDispatcher.retryUnavailable (adicao saturada e base >= 0);
 * 4) ClientesModelo (atendendoAgora e quandoEscreveu);
 * 5) AgendaLogic (freeGapEpochRangesFromWindows via freeGaps e buildDayTimeline).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClockResiduos0594Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application get() = context as Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val prefs get() = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val baseDate: LocalDate = LocalDate.of(2026, 12, 20)
    private val baseClock: Long = epochMs(baseDate, LocalTime.of(9, 0))
    private val chatAna = "wa:" + "a".repeat(64)
    private val janelaAtendendoMs = 30 * 60_000L

    private val originalBlindBackground = BlindWindowNotice.background
    private lateinit var db: AppDatabase

    private val unavailableAdapter = object : MessagingAdapter {
        override suspend fun send(conversationId: String, body: String): SendResult =
            SendResult.Unavailable("Falha temporaria de rede")
    }

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = { it.run() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
    }

    @After
    fun tearDown() {
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindBackground
        manager.cancelAll()
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        db.close()
    }

    private fun epochMs(date: LocalDate, time: LocalTime): Long =
        LocalDateTime.of(date, time).atZone(zone).toInstant().toEpochMilli()

    private fun blindNotice(): Notification? =
        shadowOf(manager).getNotification(BlindWindowNotice.NOTIFICATION_ID)

    private fun flushNotice() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
    }

    private fun entriesJson(vararg pairs: Pair<String, String>): String {
        val array = JSONArray()
        for ((id, name) in pairs) {
            array.put(JSONObject().put("id", id).put("name", name))
        }
        return array.toString()
    }

    private fun binding(
        id: String = chatAna,
        clientId: String? = "c-ana",
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        blocked: Boolean = false,
        lastSeenAt: Long = baseClock,
    ) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = "Ana Silva",
        clientId = clientId,
        paused = paused,
        lastSeenAt = lastSeenAt,
        blocked = blocked,
        invalidStreak = invalidStreak,
        pausedAt = pausedAt,
    )

    private fun humanSession(
        conversationId: String = chatAna,
        clientId: String = "c-ana",
        updatedAt: Long = baseClock,
        paused: Boolean = false,
    ) = ConversationSessionEntity(
        conversationId = conversationId,
        clientId = clientId,
        step = "HUMAN",
        service = null,
        professional = null,
        date = null,
        time = null,
        paused = paused,
        updatedAt = updatedAt,
        bookingKey = "k",
    )

    // ---------- 1. BlindWindowNotice.isExpiredReference ----------

    @Test
    fun `blindWindowNotice purges pending entry when currentTime is zero or negative`() {
        for (badNow in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertTrue(
                prefs.edit()
                    .clear()
                    .putLong("window_from", baseClock)
                    .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseClock)
                    .putString("entries", entriesJson(chatAna to "Ana"))
                    .putBoolean("post_pending", true)
                    .commit(),
            )
            assertFalse("now=$badNow deve expirar pendencia", BlindWindowNotice(context, now = { badNow }).retryPending())
            assertTrue("now=$badNow deve limpar preferencias: ${prefs.all}", prefs.all.isEmpty())
            flushNotice()
            assertNull(blindNotice())
        }
    }

    @Test
    fun `blindWindowNotice purges delivered entry when currentTime is zero or negative`() {
        for (badNow in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertTrue(
                prefs.edit()
                    .clear()
                    .putLong("window_from", baseClock)
                    .putLong(BlindWindowNotice.KEY_POSTED_AT, baseClock)
                    .putString("entries", entriesJson(chatAna to "Ana"))
                    .putBoolean("post_pending", false)
                    .commit(),
            )
            assertFalse(BlindWindowNotice(context, now = { badNow }).retryPending())
            assertTrue("now=$badNow deve limpar entregue: ${prefs.all}", prefs.all.isEmpty())
        }
    }

    @Test
    fun `blindWindowNotice purges delivered entry when referenceAt is zero or negative`() {
        for (badRef in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertTrue(
                prefs.edit()
                    .clear()
                    .putLong("window_from", badRef)
                    .putString("entries", entriesJson(chatAna to "Ana"))
                    .putBoolean("post_pending", false)
                    .commit(),
            )
            assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
            assertTrue("referenceAt=$badRef deve limpar entregue: ${prefs.all}", prefs.all.isEmpty())
        }
    }

    @Test
    fun `blindWindowNotice handles extreme positive timestamps without overflow`() {
        // referenceAt = Long.MAX_VALUE, currentTime = 1L (pendente e entregue).
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, Long.MAX_VALUE)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { 1L }).retryPending())
        assertTrue(prefs.all.isEmpty())

        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_POSTED_AT, Long.MAX_VALUE)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", false)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { 1L }).retryPending())
        assertTrue(prefs.all.isEmpty())

        // currentTime = Long.MAX_VALUE, referenceAt = 1L.
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", 1L)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 1L)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { Long.MAX_VALUE }).retryPending())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `blindWindowNotice preserves exact positive age and future tolerance boundaries`() {
        // currentTime == referenceAt.
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseClock)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertTrue(BlindWindowNotice(context, now = { baseClock }).retryPending())
        flushNotice()
        assertNotNull(blindNotice())

        // Exatamente em PENDING_MAX_AGE_MS: preserva e entrega.
        manager.cancelAll()
        val atMaxAge = baseClock + BlindWindowNotice.PENDING_MAX_AGE_MS
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseClock)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertTrue(BlindWindowNotice(context, now = { atMaxAge }).retryPending())
        flushNotice()
        assertNotNull(blindNotice())

        // 1 ms acima de PENDING_MAX_AGE_MS: expurga.
        manager.cancelAll()
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseClock)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { atMaxAge + 1L }).retryPending())
        assertTrue(prefs.all.isEmpty())

        // Exatamente em FUTURE_GENERATION_TOLERANCE_MS: preserva e entrega.
        manager.cancelAll()
        val atFutureLimit = baseClock + FUTURE_GENERATION_TOLERANCE_MS
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, atFutureLimit)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertTrue(BlindWindowNotice(context, now = { baseClock }).retryPending())
        flushNotice()
        assertNotNull(blindNotice())

        // 1 ms acima de FUTURE_GENERATION_TOLERANCE_MS: expurga.
        manager.cancelAll()
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, atFutureLimit + 1L)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue(prefs.all.isEmpty())
    }

    // ---------- 2. ConversaEstado.saturatingResumeAt ----------

    @Test
    fun `voltaEmDaPausa saturates near Long MAX_VALUE and preserves exact boundary`() {
        val boundary = Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS
        assertEquals(Long.MAX_VALUE, voltaEmDaPausa(binding(paused = true, pausedAt = Long.MAX_VALUE), null))
        assertEquals(Long.MAX_VALUE, voltaEmDaPausa(binding(paused = true, pausedAt = boundary + 1L), null))
        assertEquals(Long.MAX_VALUE, voltaEmDaPausa(binding(paused = true, pausedAt = boundary), null))
        assertEquals(Long.MAX_VALUE - 1L, voltaEmDaPausa(binding(paused = true, pausedAt = boundary - 1L), null))
        assertEquals(baseClock + PAUSE_AUTO_RESUME_MS, voltaEmDaPausa(binding(paused = true, pausedAt = baseClock), null))
        assertNull(voltaEmDaPausa(binding(paused = true, pausedAt = 0L), null))

        // Loop breaker em HUMAN tambem satura; limite humano sem resposta continua nulo.
        val human = humanSession()
        assertEquals(
            Long.MAX_VALUE,
            voltaEmDaPausa(binding(paused = false, pausedAt = Long.MAX_VALUE, invalidStreak = 3), human),
        )
        assertNull(
            voltaEmDaPausa(binding(paused = true, pausedAt = Long.MAX_VALUE, invalidStreak = 3), human),
        )
    }

    @Test
    fun `estadoDaConversa saturates peloPedido when pedidoVoltaSozinho is enabled`() {
        val boundary = Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS
        val b = binding(paused = false, pausedAt = 0L, invalidStreak = 0)

        val maxed = estadoDaConversa(
            b, humanSession(updatedAt = Long.MAX_VALUE), emptySet(), baseClock,
            roboGeralLigado = true, pedidoVoltaSozinho = true,
        )
        assertEquals(ConversaEstado.PediuBarbeiro(Long.MAX_VALUE), maxed)
        assertNotNull(maxed.linhaDeVolta(zone))

        assertEquals(
            ConversaEstado.PediuBarbeiro(Long.MAX_VALUE),
            estadoDaConversa(b, humanSession(updatedAt = boundary + 1L), emptySet(), baseClock, true, pedidoVoltaSozinho = true),
        )
        assertEquals(
            ConversaEstado.PediuBarbeiro(Long.MAX_VALUE),
            estadoDaConversa(b, humanSession(updatedAt = boundary), emptySet(), baseClock, true, pedidoVoltaSozinho = true),
        )
        assertEquals(
            ConversaEstado.PediuBarbeiro(Long.MAX_VALUE - 1L),
            estadoDaConversa(b, humanSession(updatedAt = boundary - 1L), emptySet(), baseClock, true, pedidoVoltaSozinho = true),
        )
        assertEquals(
            ConversaEstado.PediuBarbeiro(baseClock + PAUSE_AUTO_RESUME_MS),
            estadoDaConversa(b, humanSession(updatedAt = baseClock), emptySet(), baseClock, true, pedidoVoltaSozinho = true),
        )
        assertEquals(
            ConversaEstado.PediuBarbeiro(null),
            estadoDaConversa(b, humanSession(updatedAt = 0L), emptySet(), baseClock, true, pedidoVoltaSozinho = true),
        )
        assertEquals(
            ConversaEstado.PediuBarbeiro(null),
            estadoDaConversa(b, humanSession(updatedAt = Long.MAX_VALUE), emptySet(), baseClock, true, pedidoVoltaSozinho = false),
        )
    }

    // ---------- 3. OutboxDispatcher.retryUnavailable ----------

    @Test
    fun `outboxDispatcher saturates retry nextAttemptAt for attempt 0 near Long MAX_VALUE`() = runBlocking {
        val cases = listOf(
            "ob-0-max" to (Long.MAX_VALUE to Long.MAX_VALUE),
            "ob-0-over" to ((Long.MAX_VALUE - 999L) to Long.MAX_VALUE),
            "ob-0-exact" to ((Long.MAX_VALUE - 1_000L) to Long.MAX_VALUE),
            "ob-0-before" to ((Long.MAX_VALUE - 1_001L) to (Long.MAX_VALUE - 1L)),
            "ob-0-normal" to (2_000L to 3_000L),
        )
        for ((id, clockAndExpected) in cases) {
            val (clockNow, expectedNext) = clockAndExpected
            db.dao().enqueue(OutboxEntity(id, chatAna, "Oi!", "reply:$id", state = "PENDING", attempts = 0))
            val dispatcher = OutboxDispatcher(db, unavailableAdapter, pauseGate = { false }, retryUnavailable = true, now = { clockNow })
            assertTrue(dispatcher.dispatch(id) is SendResult.Unavailable)
            val row = requireNotNull(db.dao().outboxMessage(id))
            assertEquals("id=$id", "PENDING", row.state)
            assertEquals("id=$id", 1, row.attempts)
            assertEquals("id=$id clock=$clockNow", expectedNext, row.nextAttemptAt)
        }
    }

    @Test
    fun `outboxDispatcher saturates retry nextAttemptAt for attempt 1 near Long MAX_VALUE`() = runBlocking {
        val cases = listOf(
            "ob-1-over" to ((Long.MAX_VALUE - 4_999L) to Long.MAX_VALUE),
            "ob-1-exact" to ((Long.MAX_VALUE - 5_000L) to Long.MAX_VALUE),
            "ob-1-before" to ((Long.MAX_VALUE - 5_001L) to (Long.MAX_VALUE - 1L)),
            "ob-1-normal" to (2_000L to 7_000L),
        )
        for ((id, clockAndExpected) in cases) {
            val (clockNow, expectedNext) = clockAndExpected
            db.dao().enqueue(OutboxEntity(id, chatAna, "Oi!", "reply:$id", state = "PENDING", attempts = 1))
            val dispatcher = OutboxDispatcher(db, unavailableAdapter, pauseGate = { false }, retryUnavailable = true, now = { clockNow })
            assertTrue(dispatcher.dispatch(id) is SendResult.Unavailable)
            val row = requireNotNull(db.dao().outboxMessage(id))
            assertEquals("id=$id", "PENDING", row.state)
            assertEquals("id=$id", 2, row.attempts)
            assertEquals("id=$id clock=$clockNow", expectedNext, row.nextAttemptAt)
        }
    }

    @Test
    fun `outboxDispatcher clamps negative clock to zero before adding retry delay`() = runBlocking {
        db.dao().enqueue(
            OutboxEntity("ob-neg-0", chatAna, "Oi!", "reply:neg-0", state = "PENDING", attempts = 0, nextAttemptAt = Long.MIN_VALUE),
        )
        val disp0 = OutboxDispatcher(db, unavailableAdapter, pauseGate = { false }, retryUnavailable = true, now = { Long.MIN_VALUE })
        assertTrue(disp0.dispatch("ob-neg-0") is SendResult.Unavailable)
        val row0 = requireNotNull(db.dao().outboxMessage("ob-neg-0"))
        assertEquals("PENDING", row0.state)
        assertEquals(1, row0.attempts)
        assertEquals(1_000L, row0.nextAttemptAt)

        db.dao().enqueue(
            OutboxEntity("ob-neg-1", chatAna, "Oi!", "reply:neg-1", state = "PENDING", attempts = 1, nextAttemptAt = -10_000L),
        )
        val disp1 = OutboxDispatcher(db, unavailableAdapter, pauseGate = { false }, retryUnavailable = true, now = { -5_000L })
        assertTrue(disp1.dispatch("ob-neg-1") is SendResult.Unavailable)
        val row1 = requireNotNull(db.dao().outboxMessage("ob-neg-1"))
        assertEquals("PENDING", row1.state)
        assertEquals(2, row1.attempts)
        assertEquals(5_000L, row1.nextAttemptAt)
    }

    @Test
    fun `outboxDispatcher saturates retry nextAttemptAt for combined notice and confirmation partner`() = runBlocking {
        db.dao().saveConversation(humanSession())
        val noticeBody = "Ja avisei a equipe."
        val confirmBody = "Horario confirmado!"
        db.dao().enqueue(
            OutboxEntity(
                id = "reply:ovf-notice",
                conversationId = chatAna,
                body = noticeBody,
                deduplicationKey = HumanWaiting.handoffKey(chatAna, baseClock, "ev-ovf"),
                state = "PENDING",
                attempts = 0,
            ),
        )
        db.dao().enqueue(
            OutboxEntity(
                id = "reply:ovf-confirm",
                conversationId = chatAna,
                body = confirmBody,
                deduplicationKey = "confirm:ovf-1",
                state = "PENDING",
                attempts = 0,
            ),
        )
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = unavailableAdapter,
            pauseGate = { false },
            retryUnavailable = true,
            now = { Long.MAX_VALUE },
        )
        assertTrue(dispatcher.dispatch("reply:ovf-notice", withConfirmations = listOf("reply:ovf-confirm")) is SendResult.Unavailable)
        val notice = requireNotNull(db.dao().outboxMessage("reply:ovf-notice"))
        val confirm = requireNotNull(db.dao().outboxMessage("reply:ovf-confirm"))
        assertEquals("PENDING", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals(noticeBody, notice.body)
        assertEquals(Long.MAX_VALUE, notice.nextAttemptAt)
        assertEquals("PENDING", confirm.state)
        assertEquals(1, confirm.attempts)
        assertEquals(Long.MAX_VALUE, confirm.nextAttemptAt)
    }

    // ---------- 4. ClientesModelo ----------

    @Test
    fun `atendendoAgora ignores future lastSeenAt and negative clock underflow`() {
        val clients = listOf(ClientEntity("c-ana", "Ana", ""))
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = baseClock + 1L)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = Long.MAX_VALUE)), emptyList(), emptyList(), -100L, zone).atendendoAgora,
        )
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = 0L)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = -1L)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = baseClock, blocked = true)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
    }

    @Test
    fun `atendendoAgora preserves exact inclusive 30 minute window for valid clock`() {
        val clients = listOf(ClientEntity("c-ana", "Ana", ""))
        assertEquals(
            1,
            montarClientes(clients, listOf(binding(lastSeenAt = baseClock)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
        assertEquals(
            1,
            montarClientes(clients, listOf(binding(lastSeenAt = baseClock - janelaAtendendoMs)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = baseClock - janelaAtendendoMs - 1L)), emptyList(), emptyList(), baseClock, zone).atendendoAgora,
        )
        assertEquals(
            0,
            montarClientes(clients, listOf(binding(lastSeenAt = 1L)), emptyList(), emptyList(), 0L, zone).atendendoAgora,
        )
    }

    @Test
    fun `quandoEscreveu returns agora without underflow when now is less than or equal to epochMs`() {
        assertEquals("antes", quandoEscreveu(0L, baseClock, zone))
        assertEquals("antes", quandoEscreveu(-1L, baseClock, zone))
        assertEquals("agora", quandoEscreveu(Long.MAX_VALUE, -100L, zone))
        assertEquals("agora", quandoEscreveu(1L, Long.MIN_VALUE, zone))
        assertEquals("agora", quandoEscreveu(baseClock, baseClock - 1L, zone))
        assertEquals("agora", quandoEscreveu(baseClock, baseClock, zone))
    }

    @Test
    fun `quandoEscreveu preserves exact boundaries for valid positive clock`() {
        assertEquals("agora", quandoEscreveu(baseClock, baseClock + 59_999L, zone))
        assertEquals("há 1 min", quandoEscreveu(baseClock, baseClock + 60_000L, zone))
        assertEquals("há 59 min", quandoEscreveu(baseClock, baseClock + 3_599_999L, zone))
        assertEquals("há 1 h", quandoEscreveu(baseClock, baseClock + 3_600_000L, zone))
        assertEquals("ontem", quandoEscreveu(baseClock, epochMs(baseDate.plusDays(1), LocalTime.of(9, 0)), zone))
    }

    // ---------- 5. AgendaLogic.freeGapEpochRangesFromWindows ----------

    @Test
    fun `freeGaps returns empty when nowEpochMs is at or beyond nextDayStart including Long MAX_VALUE`() {
        val wednesday = LocalDate.of(2026, 12, 16)
        val nextDayStart = wednesday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val morning = listOf(WorkingHoursEntity("wh-m", "pro-1", wednesday.dayOfWeek.value, 9 * 60, 12 * 60))

        for (lateNow in listOf(Long.MAX_VALUE, Long.MAX_VALUE - 10_000L, nextDayStart, nextDayStart - 1L)) {
            assertEquals(
                "now=$lateNow deve devolver lista vazia",
                emptyList<FreeSlotRange>(),
                freeGaps(wednesday, "pro-1", zone, lateNow, morning, emptyList(), emptyList(), 30 * 60_000L),
            )
        }
    }

    @Test
    fun `freeGaps handles exact midnight boundary and negative nowEpochMs without overflow`() {
        val wednesday = LocalDate.of(2026, 12, 16)
        val nextDayStart = wednesday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val fullDay = listOf(WorkingHoursEntity("wh-full", "pro-1", wednesday.dayOfWeek.value, 0, 1440))
        val morning = listOf(WorkingHoursEntity("wh-m", "pro-1", wednesday.dayOfWeek.value, 9 * 60, 12 * 60))

        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(23, 59), LocalTime.MIDNIGHT, endsAtNextDayMidnight = true)),
            freeGaps(wednesday, "pro-1", zone, nextDayStart - 60_001L, fullDay, emptyList(), emptyList(), 60_000L),
        )
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(12, 0), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, "pro-1", zone, -60_001L, morning, emptyList(), emptyList(), 30 * 60_000L),
        )
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(12, 0), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, "pro-1", zone, Long.MIN_VALUE, morning, emptyList(), emptyList(), 30 * 60_000L),
        )
        val tenAndHalf = epochMs(wednesday, LocalTime.of(10, 0)) + 30_000L
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(10, 1), LocalTime.of(12, 0), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, "pro-1", zone, tenAndHalf, morning, emptyList(), emptyList(), 30 * 60_000L),
        )
    }

    @Test
    fun `buildDayTimeline omits free slots when nowEpochMs is Long MAX_VALUE and keeps them for valid clock`() {
        val wednesday = LocalDate.of(2026, 12, 16)
        val morning = listOf(WorkingHoursEntity("wh-m", "pro-1", wednesday.dayOfWeek.value, 9 * 60, 12 * 60))

        val overflowRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = "pro-1",
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = Long.MAX_VALUE,
            zone = zone,
            workingHours = morning,
            blocks = emptyList(),
            allAppointments = emptyList(),
        )
        assertTrue(overflowRows.isEmpty())

        val normalRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = "pro-1",
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = epochMs(wednesday, LocalTime.of(10, 0)),
            zone = zone,
            workingHours = morning,
            blocks = emptyList(),
            allAppointments = emptyList(),
        )
        assertTrue(normalRows.any { it is AgendaTimelineRow.FreeSlot })
    }
}
