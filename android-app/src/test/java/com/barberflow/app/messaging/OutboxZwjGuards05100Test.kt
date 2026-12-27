package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.room.Room
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OutboxZwjGuards05100Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val self get() = person("Loja", "self")
    private val peer get() = person("Cliente", "peer")
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun message(body: String, at: Long, sender: Person? = peer): Notification.MessagingStyle.Message =
        Notification.MessagingStyle.Message(body, at, sender)

    private fun notification(
        messages: List<Notification.MessagingStyle.Message>,
        shortcut: String? = "chat",
        user: Person = self,
    ): Notification {
        val style = Notification.MessagingStyle(user).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    private suspend fun seedHumanGroup(
        chatId: String,
        noticeId: String = "reply:n",
        partnerId: String = "reply:c",
        noticeBody: String = "Já avisei a equipe.",
        partnerBody: String = "Horário confirmado!",
        noticeAttempts: Int = 0,
        partnerAttempts: Int = 0,
    ) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity("c-05100", "Ana", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Ana",
                clientId = "c-05100",
                paused = false,
                lastSeenAt = 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatId,
                clientId = "c-05100",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1_000L,
                bookingKey = "bk-05100",
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = noticeId,
                conversationId = chatId,
                body = noticeBody,
                deduplicationKey = HumanWaiting.handoffKey(chatId, 1_000L, "ev-n"),
                state = "PENDING",
                attempts = noticeAttempts,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = partnerId,
                conversationId = chatId,
                body = partnerBody,
                deduplicationKey = "confirm:zwj-1",
                state = "PENDING",
                attempts = partnerAttempts,
            ),
        )
    }

    private fun recordingAdapter(
        onSend: (String, String) -> SendResult = { _, _ -> SendResult.Sent },
    ): Pair<MessagingAdapter, MutableList<Pair<String, String>>> {
        val calls = mutableListOf<Pair<String, String>>()
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                calls += conversationId to body
                return onSend(conversationId, body)
            }
        }
        return adapter to calls
    }

    @Test(timeout = 30_000)
    fun `pre-adapter pauseGate error unclaims group to PENDING and rethrows`() = runBlocking {
        seedHumanGroup("chat-pg")
        val primary = IllegalStateException("pauseGate boom")
        var pauseCalls = 0
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = {
                if (++pauseCalls == 2) throw primary
                false
            },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        assertSame(primary, caught)
        assertTrue(caught!!.suppressed.isEmpty())
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("PENDING", notice.state)
        assertEquals(0, notice.attempts)
        assertEquals("PENDING", partner.state)
        assertEquals(0, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `pre-adapter deferGate error unclaims group and restores attempts`() = runBlocking {
        seedHumanGroup("chat-dg", noticeAttempts = 1, partnerAttempts = 0)
        val primary = IllegalStateException("deferGate boom")
        var deferCalls = 0
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = {
                if (++deferCalls == 2) throw primary
                false
            },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        assertSame(primary, caught)
        assertTrue(caught!!.suppressed.isEmpty())
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("PENDING", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("PENDING", partner.state)
        assertEquals(0, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `pre-adapter setClaimedOutboxBody error unclaims group and keeps body`() = runBlocking {
        val originalBody = "Já avisei a equipe."
        seedHumanGroup("chat-body", noticeBody = originalBody)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_body_update BEFORE UPDATE OF body ON outbox " +
                "WHEN NEW.body != OLD.body " +
                "BEGIN SELECT RAISE(ABORT, 'body update boom'); END",
        )
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        assertTrue(caught is SQLiteConstraintException)
        assertTrue(caught!!.message?.contains("body update boom") == true)
        assertTrue(caught.suppressed.isEmpty())
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("PENDING", notice.state)
        assertEquals(0, notice.attempts)
        assertEquals(originalBody, notice.body)
        assertEquals("PENDING", partner.state)
        assertEquals(0, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `pre-adapter outboxMessage error is primary when cleanup also fails`() = runBlocking {
        seedHumanGroup("chat-om")
        var deferCalls = 0
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = {
                if (++deferCalls == 2) {
                    db.openHelper.writableDatabase.execSQL("DROP TABLE outbox")
                }
                false
            },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        assertTrue(caught is SQLiteException)
        assertTrue(caught!!.message?.contains("outbox") == true)
        assertEquals(1, caught.suppressed.size)
        assertTrue(caught.suppressed[0] is SQLiteException)
        assertTrue(caught.suppressed[0].message?.contains("outbox") == true)
        assertTrue(calls.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `finishOutbox cancel error does not unclaim row back to PENDING`() = runBlocking {
        seedHumanGroup("chat-cancel")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_cancel BEFORE UPDATE OF state ON outbox " +
                "WHEN OLD.state = 'UNCERTAIN' AND NEW.state = 'CANCELLED' " +
                "BEGIN SELECT RAISE(ABORT, 'cancel boom'); END",
        )
        var pauseCalls = 0
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { ++pauseCalls == 2 },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        assertTrue(caught is SQLiteConstraintException)
        assertTrue(caught!!.message?.contains("cancel boom") == true)
        assertTrue(caught.suppressed.isEmpty())
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `unclaimGroup error does not mask primary pre-adapter exception`() = runBlocking {
        seedHumanGroup("chat-cleanup-fail")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_unclaim BEFORE UPDATE OF state ON outbox " +
                "WHEN OLD.state = 'UNCERTAIN' AND NEW.state = 'PENDING' " +
                "BEGIN SELECT RAISE(ABORT, 'unclaim boom'); END",
        )
        val primary = IllegalStateException("pauseGate boom")
        var pauseCalls = 0
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = {
                if (++pauseCalls == 2) throw primary
                false
            },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        assertSame(primary, caught)
        assertEquals(1, caught!!.suppressed.size)
        assertTrue(caught.suppressed[0] is SQLiteConstraintException)
        assertTrue(caught.suppressed[0].message?.contains("unclaim boom") == true)
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `adapter error after enteredAdapter returns uncertain Failed no unclaim`() = runBlocking {
        val originalBody = "Já avisei a equipe."
        val partnerBody = "Horário confirmado!"
        seedHumanGroup("chat-after", noticeBody = originalBody, partnerBody = partnerBody)
        val (adapter, calls) = recordingAdapter { _, _ ->
            throw IllegalStateException("adapter boom")
        }
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            now = { 2_000L },
        )

        val result = dispatcher.dispatch("reply:n", listOf("reply:c"))
        assertEquals(
            SendResult.Failed("Resultado incerto; verifique a conversa antes de qualquer novo envio."),
            result,
        )
        assertEquals(1, calls.size)

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("$partnerBody\n\n$originalBody", notice.body)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `parser ignores lone ZWJ and mixed invisible bodies in batches`() {
        val zwjOnlyBodies = listOf(
            "\u200D",
            " \u200D\u200B ",
            "\u200D\u200D\uFE0F\u00A0\u2060",
        )
        zwjOnlyBodies.forEachIndexed { idx, body ->
            val notif = notification(listOf(message(body, 1_000L + idx)))
            assertNull("corpo '$body' deve ser ignorado", OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notif))
            assertEquals(
                OperationalParseOutcome.Rejected(unsafeIndividualStyle = true),
                OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, notif),
            )
        }

        val mixed = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            notification(
                listOf(
                    message("oi", 2_000L),
                    message("\u200D", 2_001L),
                    message(" \u200D\u200B ", 2_002L),
                    message("1", 2_003L),
                ),
            ),
        )
        assertNotNull(mixed)
        assertEquals(listOf("oi", "1"), mixed!!.events.map { it.body })
        assertEquals(listOf(false, false), mixed.events.map { it.own })

        assertNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification(listOf(message("\u200D", 3_000L, self)))))
        assertNull(
            OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                notification(listOf(message("\u200D", 3_001L, self), message("oi", 3_002L, peer))),
            ),
        )

        val mediaWithZwjCaption = Notification.MessagingStyle.Message("\u200D", 3_100L, peer)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/zwj"))
        val mediaBatch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, notification(listOf(mediaWithZwjCaption)))
        assertNotNull(mediaBatch)
        assertEquals("image/jpeg", mediaBatch!!.events.single().body)
        assertTrue(mediaBatch.events.single().media)
        assertFalse(mediaBatch.events.single().mediaFromBodyOnly)

        val zwjLabelPeer = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            notification(listOf(message("oi", 3_200L, person("\u200D", "peer")))),
        )
        assertNotNull(zwjLabelPeer)
        assertEquals("Conversa", zwjLabelPeer!!.displayLabel)
        assertNull(
            OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                notification(listOf(message("oi", 3_201L, person("\u200D"))), user = person("Loja")),
            ),
        )
        assertNull(
            OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                notification(listOf(message("oi", 3_202L, person("Cliente"))), user = person("\u200D")),
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `parser keeps real ZWJ emoji and text containing ZWJ intact`() {
        val familyEmoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val validBodies = listOf(
            familyEmoji,
            "oi\u200D",
            "\u200Doi",
            "\u200B\uD83D\uDC69\u200D\uD83D\uDCBB\u200F",
        )
        validBodies.forEachIndexed { idx, body ->
            val batch = OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                notification(listOf(message(body, 4_000L + idx))),
            )
            assertNotNull("corpo válido '$body' deve ser aceito", batch)
            val event = batch!!.events.single()
            assertEquals(body, event.body)
            assertFalse(event.media)
            assertFalse(event.mediaFromBodyOnly)
        }
    }
}
