package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import java.io.File

/**
 * A tela Clientes com conversas NÃO muda o banco: o DAO novo só lê e escreve nas tabelas que já existem.
 * Atualizado para versão 19 após `MIGRATION_18_19` (6 índices aditivos de desempenho).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ClientesSemMigracaoTest {
    private lateinit var db: AppDatabase
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
    }

    @After fun tearDown() = db.close()

    private fun schemaDir(): File {
        val path = "schemas/com.barberflow.app.data.AppDatabase"
        return listOf(File(path), File("android-app/$path")).first { it.isDirectory }
    }

    @Test fun `database is at version 19 and fresh schema hash matches 19 json`() {
        assertEquals(19, db.openHelper.writableDatabase.version)
        val dir = schemaDir()
        assertTrue(File(dir, "15.json").isFile)
        assertTrue(File(dir, "16.json").isFile)
        assertTrue(File(dir, "17.json").isFile)
        assertTrue(File(dir, "18.json").isFile)
        assertTrue(File(dir, "19.json").isFile)
        val highest = dir.listFiles().orEmpty().mapNotNull { it.nameWithoutExtension.toIntOrNull() }.max()
        assertEquals(19, highest)
        // O DAO de clientes não altera o identity hash: o banco recém-criado tem o mesmo hash do 19.json gerado pelo Room.
        val expectedHash = JSONObject(File(dir, "19.json").readText()).getJSONObject("database").getString("identityHash")
        val actualHash = db.openHelper.readableDatabase.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }
        assertEquals(expectedHash, actualHash)
    }

    @Test fun `fresh database opens and new dao queries run without schema change`() = runBlocking {
        val dao = db.dao()
        val clientes = db.clientesDao()
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro"))
        dao.saveClient(ClientEntity("manual", "André Souza", "34998112020"))
        dao.saveClient(ClientEntity("robo", "Gustavo Reis", "", source = "whatsapp", nameConfirmed = false))
        dao.saveClient(ClientEntity("c-puro", "Carlos Mendes", "34993214455", source = "contatos"))
        dao.saveClient(ClientEntity("c-nome", "Diego Costa", "34996547788", source = "contatos\u2063Diego Costa"))
        dao.saveClient(ClientEntity("c-apelido", "Paulo Freitas", "34998761122", source = "contatos\u2063Paulo F.\u2063Paulinho"))
        dao.saveClient(ClientEntity("parecido", "Rafael", "34997710045", source = "contatosX"))
        dao.saveClient(ClientEntity("maiuscula", "Rodrigo Alves", "34992586610", source = "Contatos"))

        // clientsFromContacts: só 'contatos' exato ou 'contatos' + separador invisível.
        // (ordem: nome, depois id)
        assertEquals(listOf("c-puro", "c-nome", "c-apelido"), clientes.clientsFromContacts().map { it.id })

        // Horários: contagem inclui cancelado e passado; o futuro só conta CONFIRMED, o mais próximo primeiro.
        assertEquals(0, clientes.appointmentRowCount("manual"))
        assertNull(clientes.firstFutureConfirmed("manual", now))
        dao.insertAppointment(AppointmentEntity("a-past", "manual", "barber", "cut", now - 2 * hour, now - hour, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-cancel", "manual", "barber", "cut", now + hour, now + 2 * hour, "CANCELLED"))
        assertEquals(2, clientes.appointmentRowCount("manual"))
        assertNull("passado e cancelado nao sao futuro", clientes.firstFutureConfirmed("manual", now))
        dao.insertAppointment(AppointmentEntity("a-far", "manual", "barber", "cut", now + 50 * hour, now + 51 * hour, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-near", "manual", "barber", "cut", now + 3 * hour, now + 4 * hour, "CONFIRMED"))
        assertEquals(4, clientes.appointmentRowCount("manual"))
        assertEquals("a-near", clientes.firstFutureConfirmed("manual", now)?.id)
        assertNull(clientes.firstFutureConfirmed("robo", now))
        assertEquals(0, clientes.appointmentRowCount("robo"))

        // Conversas: bindingsOfClientAll enxerga a bloqueada que o bindingsForClient esconde.
        val ativa = "wa:" + "1".repeat(64)
        val bloqueada = "wa:" + "2".repeat(64)
        val marcador = "wa:" + "3".repeat(64)
        val bloqueadaReal = "wa:" + "4".repeat(64)
        val marcadorDesbloqueado = "wa:" + "5".repeat(64)
        dao.saveMessagingBinding(MessagingBindingEntity(ativa, "Gustavo", "robo", paused = false, lastSeenAt = 10L))
        dao.saveMessagingBinding(MessagingBindingEntity(bloqueada, "Gustavo 2", "robo", paused = true, lastSeenAt = 20L, blocked = true))
        dao.saveMessagingBinding(MessagingBindingEntity(marcador, "Mãe", "c-puro", paused = true, lastSeenAt = 0L, blocked = true))
        dao.saveMessagingBinding(MessagingBindingEntity(bloqueadaReal, "Spam", null, paused = true, lastSeenAt = 30L, blocked = true))
        dao.saveMessagingBinding(MessagingBindingEntity(marcadorDesbloqueado, "Antigo", null, paused = false, lastSeenAt = 0L, blocked = false))
        assertEquals(setOf(ativa, bloqueada), clientes.bindingsOfClientAll("robo").map { it.conversationId }.toSet())
        assertEquals(listOf(ativa), dao.bindingsForClient("robo").map { it.conversationId })
        assertEquals(listOf(marcador), clientes.contactPreBlocks().map { it.conversationId })

        // Sessões do cliente.
        dao.saveConversation(ConversationSessionEntity(ativa, "robo", "HUMAN", null, null, null, null, false, 5L, "k1"))
        dao.saveConversation(ConversationSessionEntity(bloqueada, "robo", "MENU", null, null, null, null, false, 6L, "k2"))
        dao.saveConversation(ConversationSessionEntity(bloqueadaReal, "manual", "MENU", null, null, null, null, false, 7L, "k3"))
        assertEquals(2, clientes.sessionCountOfClient("robo"))
        assertEquals(2, clientes.deleteSessionsOfClient("robo"))
        assertEquals(0, clientes.sessionCountOfClient("robo"))
        assertNotNull(dao.conversation(bloqueadaReal))
        assertEquals(0, clientes.deleteSessionsOfClient("robo"))

        // Escritas.
        assertEquals(1, clientes.updateClientPhone("robo", "34998771203"))
        assertEquals("34998771203", dao.client("robo")?.phone)
        assertEquals(1, clientes.updateClientSource("robo", "contatos\u2063Gustavo Reis"))
        assertEquals("contatos\u2063Gustavo Reis", dao.client("robo")?.source)
        assertEquals(1, clientes.updateClientSource("robo", null))
        assertNull(dao.client("robo")?.source)
        assertEquals(0, clientes.updateClientPhone("nao-existe", "1"))

        assertEquals(1, clientes.deleteMessagingBinding(marcador))
        assertNull(dao.messagingBinding(marcador))
        assertEquals(0, clientes.deleteMessagingBinding(marcador))
        assertEquals(1, clientes.deleteClient("robo"))
        assertNull(dao.client("robo"))
        assertEquals(0, clientes.deleteClient("robo"))
        // O DAO novo não encosta no que não é dele: os horários e as outras conversas continuam.
        assertEquals(4, clientes.appointmentRowCount("manual"))
        assertNotNull(dao.messagingBinding(ativa))
    }

    @Test fun `backup round trip keeps contatos source and the pre-block marker blocked`() = runBlocking {
        val dao = db.dao()
        val marcador = "wa:" + "9".repeat(64)
        val origem = "contatos\u2063Diego Costa\u2063Dieguinho"
        dao.saveClient(ClientEntity("c-nome", "Diego Costa", "34996547788", source = origem, nameConfirmed = false))
        dao.saveMessagingBinding(
            MessagingBindingEntity(marcador, "Distribuidora Gelo", null, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        val transfer = LocalDataTransfer(db)
        val backup = transfer.exportJson()
        transfer.erase()
        assertNull(dao.messagingBinding(marcador))
        transfer.restoreJson(backup)

        val cliente = requireNotNull(dao.client("c-nome"))
        assertEquals(origem, cliente.source)
        assertFalse(cliente.nameConfirmed)
        val restaurado = requireNotNull(dao.messagingBinding(marcador))
        assertTrue(restaurado.blocked)
        assertTrue(restaurado.paused)
        assertEquals(0L, restaurado.lastSeenAt)
        assertEquals(0L, restaurado.pausedAt)
        assertNull(restaurado.clientId)
        assertEquals("Distribuidora Gelo", restaurado.displayLabel)
        assertEquals(listOf(marcador), db.clientesDao().contactPreBlocks().map { it.conversationId })
    }

    @Test fun `bindingsForClient upcoming and firstFutureConfirmed break ties deterministically by id`() = runBlocking {
        val dao = db.dao()
        val clientes = db.clientesDao()
        val chatB = "wa:" + "b".repeat(64)
        val chatA = "wa:" + "a".repeat(64)
        dao.saveService(ServiceEntity("s1", "Corte", 30, 5_000L, active = true))
        dao.saveProfessional(ProfessionalEntity("p1", "Ana", active = true))
        dao.saveClient(ClientEntity("c-ordem", "Cliente Ordem", "34999990000"))

        // Insere fora de ordem alfabética para provar que ORDER BY conversationId / ORDER BY startsAtEpochMs,id decide.
        dao.saveMessagingBinding(MessagingBindingEntity(chatB, "B", "c-ordem", paused = false, lastSeenAt = 2_000L, blocked = false))
        dao.saveMessagingBinding(MessagingBindingEntity(chatA, "A", "c-ordem", paused = false, lastSeenAt = 1_000L, blocked = false))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:" + "0".repeat(64), "Bloqueado", "c-ordem", paused = true, lastSeenAt = 3_000L, blocked = true))

        val mesmoHorario = now + hour
        dao.insertAppointment(AppointmentEntity("a-z", "c-ordem", "p1", "s1", mesmoHorario, mesmoHorario + 1_800_000L, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-a", "c-ordem", "p1", "s1", mesmoHorario, mesmoHorario + 1_800_000L, "CONFIRMED"))

        assertEquals(listOf(chatA, chatB), dao.bindingsForClient("c-ordem").map { it.conversationId })
        assertEquals(listOf("a-a", "a-z"), dao.upcoming("c-ordem", now).map { it.id })
        assertEquals("a-a", clientes.firstFutureConfirmed("c-ordem", now)?.id)
    }
}
