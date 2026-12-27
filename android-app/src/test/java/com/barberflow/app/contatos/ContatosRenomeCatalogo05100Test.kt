package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões de consistência do [Catalogo] dentro do loop de `aprenderClientes` em [ContatosRenomeSync]:
 * cada cliente atualizado em `clients.source` precisa refletir imediatamente no catálogo para os clientes seguintes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
internal class ContatosRenomeCatalogo05100Test {
    private lateinit var db: AppDatabase

    private val dao get() = db.dao()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun lidos(vararg contatos: ContatoCelular) =
        LeituraContatos.Lidos(contatos.toList(), truncado = false)

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(
            chave.hashCode().toLong(),
            chave,
            nome,
            numeros.map { NumeroContato(it, null, Phone.TYPE_MOBILE, null) },
        )

    private fun trazido(
        id: String,
        nome: String,
        telefone: String,
        nomeNoWhatsApp: String?,
        apelido: String? = null,
        chave: String,
    ) = ClientEntity(
        id = id,
        name = nome,
        phone = telefone,
        source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp, apelido, preBlockId(chave))),
    )

    private fun origemDe(clientId: String): OrigemCliente.Contatos =
        decodeOrigem(runBlocking { dao.client(clientId) }!!.source) as OrigemCliente.Contatos

    private suspend fun sincronizar(leitura: LeituraContatos): ResultadoRenomeSync.Concluido =
        ContatosRenomeSync(
            db = db,
            fonte = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos = leitura
            },
            temPermissao = { true },
        ).sincronizar() as ResultadoRenomeSync.Concluido

    @Test
    fun `renaming two contacts with same unique phone to Helena updates only the first client`() = runBlocking {
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99000-1111", "Ana Velha", chave = "k-1"))
        dao.saveClient(trazido("c-bruna", "Bruna", "(34) 99000-1111", "Bruna Velha", chave = "k-2"))
        val leitura = lidos(
            contato("k-1", "Helena", "(34) 99000-1111"),
            contato("k-2", "Helena", "+55 34 99000-1111"),
        )

        val r = sincronizar(leitura)

        assertEquals(1, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Helena", origemDe("c-ana").nomeNoWhatsApp)
        assertEquals("Ana Velha", origemDe("c-ana").apelido)
        assertEquals("Bruna Velha", origemDe("c-bruna").nomeNoWhatsApp)
        assertNull(origemDe("c-bruna").apelido)

        // Como Helena não foi gravada em duplicidade, o reconhecimento na primeira mensagem encontra c-ana.
        val chat = "wa:" + "a".repeat(64)
        val reconheceu = db.withTransaction {
            reconhecerNaPrimeiraMensagem(db, chat, "Helena", 10_000L, null, leitura)
        }
        assertTrue(reconheceu)
        assertEquals("c-ana", dao.messagingBinding(chat)!!.clientId)
    }

    @Test
    fun `first rename from Ana Velha to Bia keeps Ana Velha as alias and blocks second client from taking Ana Velha`() = runBlocking {
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99000-1111", "Ana Velha", chave = "k-1"))
        dao.saveClient(trazido("c-bruna", "Bruna", "(34) 99000-2222", "Bruna Velha", chave = "k-2"))

        val r = sincronizar(
            lidos(
                contato("k-1", "Bia", "(34) 99000-1111"),
                contato("k-2", "Ana Velha", "(34) 99000-2222"),
            ),
        )

        assertEquals(1, r.clientesAtualizados)
        assertEquals("Bia", origemDe("c-ana").nomeNoWhatsApp)
        assertEquals("Ana Velha", origemDe("c-ana").apelido)
        assertEquals("Bruna Velha", origemDe("c-bruna").nomeNoWhatsApp)
        assertNull(origemDe("c-bruna").apelido)
    }

    @Test
    fun `first client renaming from Ana Velha to Bia blocks second client that had Ana Velha from taking Bia`() = runBlocking {
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99111-3333", "Ana Velha", chave = "k-1"))
        dao.saveClient(trazido("c-carla", "Carla", "(34) 99111-3333", "Ana Velha", chave = "k-2"))

        val r = sincronizar(
            lidos(
                contato("k-1", "Bia", "(34) 99111-3333"),
                contato("k-2", "Bia", "+55 34 99111-3333"),
            ),
        )

        assertEquals(1, r.clientesAtualizados)
        assertEquals("Bia", origemDe("c-ana").nomeNoWhatsApp)
        assertEquals("Ana Velha", origemDe("c-ana").apelido)
        assertEquals("Ana Velha", origemDe("c-carla").nomeNoWhatsApp)
        assertNull(origemDe("c-carla").apelido)
    }

    @Test
    fun `dropping an old alias on rename frees it for a later client in the same sync`() = runBlocking {
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99000-1111", "Ana Velha", apelido = "Ana Antiga", chave = "k-1"))
        dao.saveClient(trazido("c-carla", "Carla", "(34) 99000-2222", "Carla Velha", chave = "k-2"))

        val r = sincronizar(
            lidos(
                contato("k-1", "Bia", "(34) 99000-1111"),
                contato("k-2", "Ana Antiga", "(34) 99000-2222"),
            ),
        )

        assertEquals(2, r.clientesAtualizados)
        assertEquals("Bia", origemDe("c-ana").nomeNoWhatsApp)
        assertEquals("Ana Velha", origemDe("c-ana").apelido)
        assertEquals("Ana Antiga", origemDe("c-carla").nomeNoWhatsApp)
        assertEquals("Carla Velha", origemDe("c-carla").apelido)
    }

    @Test
    fun `when first client has real conversation and is skipped second client can take Helena`() = runBlocking {
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99000-1111", "Ana Velha", chave = "k-1"))
        dao.saveClient(trazido("c-bruna", "Bruna", "(34) 99000-1111", "Bruna Velha", chave = "k-2"))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = "wa:conversa-ana",
                displayLabel = "Ana Velha",
                clientId = "c-ana",
                paused = false,
                lastSeenAt = 5_000L,
                blocked = false,
            ),
        )

        val r = sincronizar(
            lidos(
                contato("k-1", "Helena", "(34) 99000-1111"),
                contato("k-2", "Helena", "+55 34 99000-1111"),
            ),
        )

        assertEquals(1, r.clientesAtualizados)
        assertEquals("Ana Velha", origemDe("c-ana").nomeNoWhatsApp)
        assertNull(origemDe("c-ana").apelido)
        assertEquals("Helena", origemDe("c-bruna").nomeNoWhatsApp)
        assertEquals("Bruna Velha", origemDe("c-bruna").apelido)
    }
}
