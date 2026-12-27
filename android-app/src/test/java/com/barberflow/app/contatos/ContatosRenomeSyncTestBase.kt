package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before

/**
 * Base comum de [ContatosRenomeSyncTest] e [ContatosRenomeSyncParte2Test], que dividem a antiga
 * ContatosRenomeSyncTest em duas classes abaixo do teto de 44 testes do runner.
 */
internal abstract class ContatosRenomeSyncTestBase {
    protected lateinit var db: AppDatabase
    protected lateinit var acoes: ClientesAcoes

    @Before fun setUp() {
        ContatosProviderFalso.zerar()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        acoes = ClientesAcoes(db)
    }

    @After fun tearDown() = db.close()

    protected val dao get() = db.dao()
    protected val clientes get() = db.clientesDao()

    /** Fonte de mentira: devolve a leitura combinada e conta quantas vezes foi chamada. */
    protected class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        var chamadas = 0
        override suspend fun ler(): LeituraContatos {
            chamadas++
            return leitura
        }
    }

    protected fun lidos(vararg contatos: ContatoCelular, truncado: Boolean = false) = LeituraContatos.Lidos(contatos.toList(), truncado)

    protected fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.map { NumeroContato(it, null, Phone.TYPE_MOBILE, null) })

    protected fun sincronizar(leitura: LeituraContatos, temPermissao: Boolean = true): ResultadoRenomeSync = runBlocking {
        ContatosRenomeSync(db, FonteFalsa(leitura), { temPermissao }).sincronizar()
    }

    /** Cliente trazido dos contatos. [chave] é a LOOKUP_KEY do contato (o que a T13 grava); sem ela é o formato antigo. */
    protected fun trazido(id: String, nome: String, telefone: String, nomeNoWhatsApp: String?, apelido: String? = null, chave: String? = null) =
        ClientEntity(id, nome, telefone, encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp, apelido, chave?.let { preBlockId(it) })))

    protected fun origemDe(clientId: String): OrigemCliente.Contatos =
        decodeOrigem(runBlocking { dao.client(clientId) }!!.source) as OrigemCliente.Contatos

    protected fun marcador(id: String, rotulo: String, clientId: String? = null) = MessagingBindingEntity(
        conversationId = id, displayLabel = rotulo, clientId = clientId, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L,
    )

    protected fun conversa(id: String, rotulo: String, clientId: String?, bloqueada: Boolean = false) = MessagingBindingEntity(
        conversationId = id, displayLabel = rotulo, clientId = clientId, paused = false, lastSeenAt = 5_000L, blocked = bloqueada,
    )

    protected fun concluido(resultado: ResultadoRenomeSync) = resultado as ResultadoRenomeSync.Concluido

    protected fun todasAsLinhas(): Pair<List<ClientEntity>, List<MessagingBindingEntity>> = runBlocking {
        val reais = listOf("wa:conversa-real", "wa:outra-conversa").mapNotNull { dao.messagingBinding(it) }
        val ids = listOf("c-carlos", "c-diego", "c-gustavo", "c-paulo", "c-mae", "c-rafael", "c-manual", "c-robo", "c-escreveu", "c-outro")
        ids.mapNotNull { dao.client(it) } to (clientes.contactPreBlocks() + reais).distinctBy { it.conversationId }.sortedBy { it.conversationId }
    }
}
