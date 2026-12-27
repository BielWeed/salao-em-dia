package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.conversas.safeClientName
import com.barberflow.app.conversas.safeContactName
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationBindings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PolimentoB0592Test {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val id = "wa:" + "a".repeat(64)
    private val other = "wa:" + "b".repeat(64)

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        bindings = ConversationBindings(db)
    }

    @After
    fun close() = db.close()

    @Test
    fun `phoneMatchesDigitQuery supports 00-55 while preserving 0055 without area code rejection`() {
        assertTrue(phoneMatchesDigitQuery("(34) 99123-4567", "00-55 34 991"))
        assertTrue(phoneMatchesDigitQuery("+55 34 99123-4567", "00-55 34 99123-4567"))
        assertTrue(phoneMatchesDigitQuery("00-55 34 99123-4567", "+55 34 991"))
        assertTrue(phoneMatchesDigitQuery("00-55 34 99123-4567", "0055"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "00-55 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "0055 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(55) 99123-4567", "0055 99123-4567"))
    }

    @Test
    fun `conversas presentation strips u2063 invisible separator from labels and client names`() {
        val binding = MessagingBindingEntity("wa:1", "\u2063Ana\u2063 Silva\u2063", "c1", paused = false, lastSeenAt = 100L)
        val confirmed = ClientEntity("c1", "\u2063Bruno\u2063", "", nameConfirmed = true)
        assertEquals("Bruno", safeConversationName(binding, confirmed))
        assertEquals("Ana Silva", safeContactName(binding, confirmed))
        assertEquals("Bruno", safeClientName(confirmed))

        val onlyU2063Binding = MessagingBindingEntity("wa:2", "\u2063\u200B", "c2", paused = false, lastSeenAt = 100L)
        val onlyU2063Client = ClientEntity("c2", "\u2063", "", nameConfirmed = true)
        val maskedWa = MessagingBindingEntity("wa:3", "\u2063wa:999", null, paused = false, lastSeenAt = 100L)
        assertEquals("Contato", safeConversationName(onlyU2063Binding, onlyU2063Client))
        assertEquals("Contato", safeContactName(onlyU2063Binding, onlyU2063Client))
        assertEquals("atual", safeClientName(onlyU2063Client))
        assertEquals("Contato", safeConversationName(maskedWa, null))
    }

    @Test
    fun `clientes modelo strips ISO control characters before contactDisplayName in search and display`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val client = ClientEntity("c1", "Carlos", "(34) 99100-0001")
        val clientChat = MessagingBindingEntity("wa:" + "1".repeat(64), "Car\u0007los Zap", "c1", paused = false, lastSeenAt = 1_000L)
        val unknownClean = MessagingBindingEntity("wa:" + "2".repeat(64), "Bru\u0007no", null, paused = false, lastSeenAt = 2_000L)
        val unknownEmpty = MessagingBindingEntity("wa:" + "3".repeat(64), "\u0007\u200B\u2063", null, paused = false, lastSeenAt = 3_000L)

        val base = montarClientes(
            clients = listOf(client),
            bindings = listOf(clientChat, unknownClean, unknownEmpty),
            sessions = emptyList(),
            appointments = emptyList(),
            now = 5_000L,
            zone = zone,
            busca = "Carlos Zap",
        )
        assertEquals(listOf("Carlos"), base.linhas.map { it.nome })

        val semBusca = montarClientes(
            clients = listOf(client),
            bindings = listOf(clientChat, unknownClean, unknownEmpty),
            sessions = emptyList(),
            appointments = emptyList(),
            now = 5_000L,
            zone = zone,
        )
        assertEquals(listOf("Contato", "Bruno"), semBusca.queEscreveram.map { it.nome })
    }

    @Test
    fun `observe treats invisible and control-only labels as empty and keeps empty label contract`() = runBlocking {
        val clock = 1_000L
        bindings.observe(id, "\u200B", clock)
        assertEquals("", requireNotNull(bindings.get(id)).displayLabel)

        bindings.observe(other, "", clock)
        assertEquals("", requireNotNull(bindings.get(other)).displayLabel)

        bindings.observe(id, "João Zap", clock + 10L)
        assertEquals("João Zap", requireNotNull(bindings.get(id)).displayLabel)

        for ((idx, hidden) in listOf("\u200B", "\u2063", "\u0007", "\u202E \u202C", "\u200D").withIndex()) {
            val ts = clock + 20L + idx
            bindings.observe(id, hidden, ts)
            val saved = requireNotNull(bindings.get(id))
            assertEquals("João Zap", saved.displayLabel)
            assertEquals(ts, saved.lastSeenAt)
        }
    }
}
