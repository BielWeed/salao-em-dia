package com.barberflow.app.contatos

import android.Manifest
import android.database.MatrixCursor
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.room.Room
import com.barberflow.app.barbearia.MAX_PHONE_LENGTH
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões do lote 0.5.88-P:
 * - #1 colisão de `LOOKUP_KEY` em `ContatosRenomeSync`, `ContatosListaTela` e `QualNumeroSheet`;
 * - #3 `formatPhone` preservando pausas/ramais, `00...`, `0800`/`0300` e DDD inválido;
 * - #4 corte de `#` em `trimForComparison` e validação de `mainDigits` com teto total em `isValidClientPhone`;
 * - #5 `0055` sem DDD rejeitado em `isValidClientPhone` (preservando `phoneComparisonKey` e `ContatosLeitorTest`);
 * - #6 marcador ativo refletido em homônimo no reconhecimento e na lista;
 * - #7 revogação de `READ_CONTACTS` em `ON_RESUME` fecha lista já lida;
 * - #8 cursor omitindo colunas opcionais em `AndroidContatosFonte` (e caindo em `NORMALIZED_NUMBER`).
 *
 * (Item #2 — truncamento 120 chars em `ContatosReconhecimento` — foi deliberadamente segurado neste lote.)
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosPhonesFixes0588Test : ClientesHarness() {
    private var db: AppDatabase? = null

    @After
    fun limpar() {
        db?.close()
        db = null
        ContatosProviderFalso.zerar()
    }

    private class FonteFalsa(@Volatile var leitura: LeituraContatos) : ContatosFonte {
        val chamadas = AtomicInteger()
        override suspend fun ler(): LeituraContatos {
            chamadas.incrementAndGet()
            return leitura
        }
    }

    private fun criarBanco(): AppDatabase =
        Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .build()
            .also { db = it }

    private fun num(
        texto: String,
        normalizado: String? = null,
        tipo: Int = Phone.TYPE_MOBILE,
        rotulo: String? = null,
    ) = NumeroContato(texto, normalizado, tipo, rotulo)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: NumeroContato) =
        ContatoCelular(id, chave, nome, numeros.toList())

    private fun marcador(id: String, rotulo: String, clientId: String? = null) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = true,
        lastSeenAt = 0L,
        blocked = true,
        pausedAt = 0L,
    )

    private fun voltarAoApp() {
        val ciclo = activity.lifecycle as LifecycleRegistry
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        settle()
    }

    // ---- #1: colisão de LOOKUP_KEY ----------------------------------------------------------------------------------

    @Test
    fun `ContatosRenomeSync returns null on duplicate LOOKUP_KEY and never renames client or marker`() = runBlocking {
        val banco = criarBanco()
        val dao = banco.dao()
        val hashDup = preBlockId("k-dup")
        dao.saveClient(
            ClientEntity(
                id = "c-ana",
                name = "Ana",
                phone = "(34) 99111-0001",
                source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "Ana Velha", chaveHash = hashDup)),
                nameConfirmed = true,
            ),
        )
        dao.saveClient(
            ClientEntity(
                id = "c-carlos",
                name = "Carlos",
                phone = "(34) 99333-0003",
                source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "Carlos Velho", chaveHash = preBlockId("k-carlos"))),
                nameConfirmed = true,
            ),
        )
        dao.saveMessagingBinding(marcador(hashDup, "Ana Velha", clientId = "c-ana"))
        val agenda = listOf(
            contato(1L, "k-dup", "Ana Nova", num("(34) 99111-0001")),
            contato(2L, "k-dup", "Bruno Novo", num("(34) 99222-0002")),
            contato(3L, "k-carlos", "Carlos Novo", num("(34) 99333-0003")),
        )

        val resultado = ContatosRenomeSync(banco, FonteFalsa(LeituraContatos.Lidos(agenda, truncado = false)), { true })
            .sincronizar() as ResultadoRenomeSync.Concluido

        assertEquals(1, resultado.clientesAtualizados)
        assertEquals(0, resultado.marcadoresAtualizados)
        val origemAna = decodeOrigem(dao.client("c-ana")!!.source) as OrigemCliente.Contatos
        assertEquals("Ana Velha", origemAna.nomeNoWhatsApp)
        assertNull(origemAna.apelido)
        assertEquals("Ana Velha", dao.messagingBinding(hashDup)!!.displayLabel)
        val origemCarlos = decodeOrigem(dao.client("c-carlos")!!.source) as OrigemCliente.Contatos
        assertEquals("Carlos Novo", origemCarlos.nomeNoWhatsApp)
    }

    @Test
    fun `ContatosRenomeSync ignores marker without client when LOOKUP_KEY collides`() = runBlocking {
        val banco = criarBanco()
        val dao = banco.dao()
        val hashDup = preBlockId("k-dup")
        dao.saveMessagingBinding(marcador(hashDup, "Ana Velha", clientId = null))
        val agenda = listOf(
            contato(1L, "k-dup", "Ana Nova", num("(34) 99111-0001")),
            contato(2L, "k-dup", "Bruno Novo", num("(34) 99222-0002")),
        )

        val resultado = ContatosRenomeSync(banco, FonteFalsa(LeituraContatos.Lidos(agenda, truncado = false)), { true })
            .sincronizar() as ResultadoRenomeSync.Concluido

        assertEquals(0, resultado.clientesAtualizados)
        assertEquals(0, resultado.marcadoresAtualizados)
        assertEquals("Ana Velha", dao.messagingBinding(hashDup)!!.displayLabel)
    }

    @Test
    fun `ContatosRenomeSync does not migrate marker into collided LOOKUP_KEY or overwrite another marker`() = runBlocking {
        val banco = criarBanco()
        val dao = banco.dao()
        val hashVelha = preBlockId("k-velha")
        val hashDup = preBlockId("k-dup")
        dao.saveClient(
            ClientEntity(
                id = "c-ana",
                name = "Ana",
                phone = "(34) 99111-0001",
                nameConfirmed = true,
            ),
        )
        dao.saveMessagingBinding(marcador(hashVelha, "Ana Velha", clientId = "c-ana"))
        dao.saveMessagingBinding(marcador(hashDup, "Bruno", clientId = null))
        val agenda = listOf(
            contato(1L, "k-dup", "Ana Nova", num("(34) 99111-0001")),
            contato(2L, "k-dup", "Bruno", num("(34) 99222-0002")),
        )

        val resultado = ContatosRenomeSync(banco, FonteFalsa(LeituraContatos.Lidos(agenda, truncado = false)), { true })
            .sincronizar() as ResultadoRenomeSync.Concluido

        assertEquals(0, resultado.clientesAtualizados)
        assertEquals(1, resultado.marcadoresAtualizados)
        val m1 = dao.messagingBinding(hashVelha)
        assertNotNull(m1)
        assertEquals("Ana Nova", m1!!.displayLabel)
        assertTrue(m1.blocked)
        assertEquals("c-ana", m1.clientId)
        val m2 = dao.messagingBinding(hashDup)
        assertNotNull(m2)
        assertEquals("Bruno", m2!!.displayLabel)
        assertTrue(m2.blocked)
        assertNull(m2.clientId)

        val repetido = ContatosRenomeSync(banco, FonteFalsa(LeituraContatos.Lidos(agenda, truncado = false)), { true })
            .sincronizar() as ResultadoRenomeSync.Concluido
        assertEquals(0, repetido.clientesAtualizados)
        assertEquals(0, repetido.marcadoresAtualizados)
        assertEquals(m2, dao.messagingBinding(hashDup))
    }

    @Test
    fun `chaveUi isolates colliding LOOKUP_KEY while keeping unique key unchanged`() {
        val dup1 = contato(1L, "k-dup", "Ana Dup", num("(34) 99111-0001"))
        val dup2 = contato(2L, "k-dup", "Bruno Dup", num("(34) 99222-0002"))
        val unica = contato(3L, "k-unica", "Carlos Único", num("(34) 99333-0003"))
        val lista = reconhecerContatos(listOf(dup1, dup2, unica), emptyList(), emptyList(), truncado = false)

        val colididas = chavesColididas(lista)
        assertEquals(setOf("k-dup"), colididas)
        assertEquals("k-dup#1", lista[0].chaveUi(colididas))
        assertEquals("k-dup#2", lista[1].chaveUi(colididas))
        assertEquals("k-unica", lista[2].chaveUi(colididas))

        // Chave crua colidida não casa com nenhum dos dois contatos; chaveUi casa só com o dono.
        assertTrue(escolhasValidas(lista, mapOf("k-dup" to MarcaContato(TipoEscolha.CLIENTE))).isEmpty())
        val validas = escolhasValidas(
            lista,
            mapOf(
                "k-dup#1" to MarcaContato(TipoEscolha.CLIENTE),
                "k-unica" to MarcaContato(TipoEscolha.BLOQUEAR),
            ),
        )
        assertEquals(listOf("Ana Dup", "Carlos Único"), validas.map { it.contato.contato.nome })
        assertEquals("k-dup", validas.first().contato.chave)
    }

    @Test
    fun `ContatosListaTela keeps duplicate LOOKUP_KEY selections separate and preserves real chave on save`() {
        val dup1 = contato(
            1L,
            "k-dup",
            "Ana Dup",
            num("(34) 3211-0001", tipo = Phone.TYPE_HOME),
            num("(34) 99111-0001", tipo = Phone.TYPE_MOBILE),
        )
        val dup2 = contato(
            2L,
            "k-dup",
            "Bruno Dup",
            num("(34) 3222-0002", tipo = Phone.TYPE_WORK),
            num("(34) 99222-0002", tipo = Phone.TYPE_MOBILE),
        )
        val estado = ContatosListaEstado()
        val salvos = mutableListOf<ContatosEscolhas>()
        mostrar {
            ContatosListaTela(
                estado = estado,
                leitura = LeituraContatos.Lidos(listOf(dup1, dup2), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = { salvos += it },
                onFechar = {},
            )
        }

        tocar(nodeWithDescription("Cliente, Ana Dup"), "Cliente Ana Dup")
        mostra("Qual número é o do WhatsApp?", "Ana Dup tem 2 números nos contatos. O robô precisa saber qual é o do WhatsApp.")
        clicar("Usar este número")
        assertEquals(mapOf("k-dup#1" to MarcaContato(TipoEscolha.CLIENTE, indiceNumero = 1)), estado.marcas)
        mostra("1 cliente")

        tocar(nodeWithDescription("Cliente, Bruno Dup"), "Cliente Bruno Dup")
        mostra("Qual número é o do WhatsApp?", "Bruno Dup tem 2 números nos contatos. O robô precisa saber qual é o do WhatsApp.")
        clicar("Usar este número")
        assertEquals(
            mapOf(
                "k-dup#1" to MarcaContato(TipoEscolha.CLIENTE, indiceNumero = 1),
                "k-dup#2" to MarcaContato(TipoEscolha.CLIENTE, indiceNumero = 1),
            ),
            estado.marcas,
        )
        mostra("2 clientes")

        clicar("Salvar escolhas")
        val escolhas = salvos.single().escolhas
        assertEquals(listOf(1L, 2L), escolhas.map { it.contato.contato.contactId })
        assertEquals(listOf("k-dup", "k-dup"), escolhas.map { it.contato.chave })
        assertEquals(listOf("(34) 99111-0001", "(34) 99222-0002"), escolhas.map { it.numero!!.numero })
    }

    @Test
    fun `QualNumeroSheet resets chosen index when contactId changes with same LOOKUP_KEY`() {
        val dup1 = contato(
            1L,
            "k-dup",
            "Ana Dup",
            num("(34) 3211-0001", tipo = Phone.TYPE_WORK),
            num("(34) 99111-0001", tipo = Phone.TYPE_MOBILE),
        )
        val dup2 = contato(
            2L,
            "k-dup",
            "Bruno Dup",
            num("(34) 3222-0002", tipo = Phone.TYPE_WORK),
            num("(34) 99222-0002", tipo = Phone.TYPE_MOBILE),
        )
        var ativo by mutableStateOf(dup1)
        val escolhidos = mutableListOf<Int>()
        mostrar {
            QualNumeroSheet(
                contato = ativo,
                onUsar = { escolhidos += it },
                onCancelar = {},
            )
        }

        val opcaoFixoAna = allNodes().first { node ->
            node.role() == Role.RadioButton &&
                node.walk().any { c -> c.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "(34) 3211-0001" } }
        }
        tocar(opcaoFixoAna, "fixo Ana")
        ativo = dup2
        settle()
        mostra("Bruno Dup tem 2 números nos contatos. O robô precisa saber qual é o do WhatsApp.")
        clicar("Usar este número")
        assertEquals(listOf(1), escolhidos)
    }

    // ---- #3: formatPhone --------------------------------------------------------------------------------------------

    @Test
    fun `formatPhone preserves dial pauses, 00 prefix, 0800, 0300 and invalid DDD`() {
        assertEquals("0800 123 4567", formatPhone("0800 123 4567"))
        assertEquals("0300 123 4567", formatPhone("0300 123 4567"))
        assertEquals("001 212 555 0143", formatPhone("001 212 555 0143"))
        assertEquals("0055 34 99123-4567", formatPhone("0055 34 99123-4567"))
        assertEquals("0055 99999-9999", formatPhone("0055 99999-9999"))
        assertEquals("10991234567", formatPhone("10991234567"))
        assertEquals("3012345678", formatPhone("3012345678"))
        assertEquals("550800123456", formatPhone("550800123456"))
        assertEquals("(34) 99123-4567,1", formatPhone("(34) 99123-4567,1"))
        assertEquals("(34) 99123-4567;1", formatPhone("(34) 99123-4567;1"))
        assertEquals("(34) 99123-4567#12", formatPhone("(34) 99123-4567#12"))

        // Controles válidos continuam formatando normalmente.
        assertEquals("(34) 99123-4567", formatPhone("34991234567"))
        assertEquals("(34) 99123-4567", formatPhone("+55 34 99123-4567"))
        assertEquals("(34) 3212-4567", formatPhone("553432124567"))
    }

    // ---- #4: # em trimForComparison e mainDigits em isValidClientPhone ----------------------------------------------

    @Test
    fun `hash pause is cut in comparison and isValidClientPhone validates main digits within MAX_PHONE_LENGTH`() {
        assertEquals("1132456789", phoneComparisonKey("011 3245-6789#12"))
        assertEquals("", phoneComparisonKey("#12"))
        assertTrue(phonesMatchForComparison("011 3245-6789#12", "(11) 3245-6789"))
        assertTrue(phonesMatchForComparison("+1 202 555 0143#12", "+1 (202) 555-0143"))
        assertTrue(phoneMatchesDigitQuery("011 3245-6789#12", "(11) 3245-6789"))
        assertFalse(phoneMatchesDigitQuery("011 3245-6789#12", "678912"))

        assertTrue(isValidClientPhone("+55 34 99999-9999,123"))
        assertTrue(isValidClientPhone("+55 34 99999-9999;123"))
        assertTrue(isValidClientPhone("+55 34 99999-9999#12"))
        assertFalse(isValidClientPhone(",12345678"))
        assertFalse(isValidClientPhone("#12345678"))
        assertFalse(isValidClientPhone("12345678#abc"))
        assertFalse(isValidClientPhone("1234567890123456,1"))
        assertFalse(isValidClientPhone("+55 34 99999-9999," + "1".repeat(MAX_PHONE_LENGTH)))
        assertFalse(isValidClientPhone("+55 99999-9999,123"))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+55 99999-9999,123"),
        )
    }

    // ---- #5 (escopo aprovado): 0055 sem DDD em isValidClientPhone ---------------------------------------------------

    @Test
    fun `isValidClientPhone rejects 0055 without valid DDD while preserving phoneComparisonKey contract`() {
        assertFalse(isValidClientPhone("0055 99999-9999"))
        assertFalse(isValidClientPhone("0055999999999"))
        assertFalse(isValidClientPhone("00 55 99999-9999"))
        assertFalse(isValidClientPhone("0055 3212-4567"))
        assertFalse(isValidClientPhone("0055 00 99123-4567"))
        assertFalse(isValidClientPhone("0055 34 1234"))
        assertFalse(isValidClientPhone("0055 34 99123-45678"))
        assertFalse(isValidClientPhone("0055 99999-9999,123"))
        assertEquals(
            "Com 0055, coloque o DDD: por exemplo 0055 34 99999-9999.",
            clientPhoneErrorText("0055 99999-9999"),
        )

        assertTrue(isValidClientPhone("0055 34 99999-9999"))
        assertTrue(isValidClientPhone("0055 34 3212-4567"))
        assertTrue(isValidClientPhone("0055 034 99123-4567"))
        assertTrue(isValidClientPhone("0055 34 99999-9999,123"))
        assertTrue(isValidClientPhone("00351 912 345 678"))

        // Decisão do lote 0.5.88-P: phoneComparisonKey mantém o contrato existente de ClientPresentationTest/ContatosLeitorTest.
        assertEquals("0055991234567", phoneComparisonKey("0055 99123-4567"))
        assertEquals("", phoneComparisonKey("+55 015 34 99123-4567"))
    }

    // ---- #6: marcador ativo em homônimo -----------------------------------------------------------------------------

    @Test
    fun `active block marker on homonym blocks Cliente selector on the other homonym without affecting unique names`() {
        val r1 = contato(1L, "k-r1", "Rafael", num("(34) 99771-0045"))
        val r2 = contato(2L, "k-r2", "Rafael", num("(34) 99602-3318"))
        val mae = contato(3L, "k-mae", "Mãe", num("(34) 99555-0001"))
        val bruno = contato(6L, "k-bruno", "Bruno", num("(34) 99555-0002"))
        val mR1 = marcador(preBlockId("k-r1"), "Rafael")
        val mMaeOrfao = marcador(preBlockId("cliente:c-removido"), "Mãe")

        val lista = reconhecerContatos(
            contatos = listOf(r1, r2, mae, bruno),
            clientes = emptyList(),
            conversas = listOf(mR1, mMaeOrfao),
            truncado = false,
        )

        assertTrue(lista[0].nomeRepetido)
        assertTrue(lista[1].nomeRepetido)
        assertEquals(preBlockId("k-r1"), lista[0].marcadorId)
        assertEquals(preBlockId("k-r1"), lista[1].marcadorId)
        assertFalse(lista[0].temSeletor())
        assertFalse(lista[1].temSeletor())

        // Após desacoplar H6 (d22a96ce2), contato único com marcador órfão pelo nome também reflete TEM_MARCADOR na tela.
        assertFalse(lista[2].nomeRepetido)
        assertEquals(preBlockId("cliente:c-removido"), lista[2].marcadorId)
        assertFalse(lista[2].temSeletor())

        // Contato único sem marcador segue livre com seletor habilitado.
        assertFalse(lista[3].nomeRepetido)
        assertNull(lista[3].marcadorId)
        assertTrue(lista[3].temSeletor())

        // Rótulo não servível (começa com "~") isolado em par de homônimos não propaga marcador entre eles.
        val t1 = contato(4L, "k-t1", "~Lucas", num("(34) 99444-0001"))
        val t2 = contato(5L, "k-t2", "~Lucas", num("(34) 99444-0002"))
        val mNaoServivel = marcador(preBlockId("k-tilde"), "~Lucas")
        val listaNaoServivel = reconhecerContatos(
            contatos = listOf(t1, t2),
            clientes = emptyList(),
            conversas = listOf(mNaoServivel),
            truncado = false,
        )
        assertTrue(listaNaoServivel.all { it.nomeRepetido && it.marcadorId == null && it.temSeletor() })

        // Na tela, nenhum dos dois Rafael nem a Mãe (com marcador órfão) oferecem Cliente/Bloquear; Bruno continua livre.
        mostrar {
            ContatosListaTela(
                estado = ContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(r1, r2, mae, bruno), truncado = false),
                clientes = emptyList(),
                conversas = listOf(mR1, mMaeOrfao),
                onSalvar = {},
                onFechar = {},
            )
        }
        assertEquals(3, texts().count { it == ContatosTextos.JA_BLOQUEADO })
        assertNull(nodeWithDescriptionOrNull("Cliente, Rafael, (34) 99602-3318"))
        assertNull(nodeWithDescriptionOrNull("Cliente, Mãe"))
        assertNotNull(nodeWithDescriptionOrNull("Cliente, Bruno"))
    }

    @Test
    fun `orphan marker with same name disables selector for all homonyms`() {
        val r1 = contato(1L, "k-r1", "Rafael", num("(34) 99771-0045"))
        val r2 = contato(2L, "k-r2", "Rafael", num("(34) 99602-3318"))
        val mOrfao = marcador(preBlockId("cliente:c-removido"), "Rafael")

        val lista = reconhecerContatos(listOf(r1, r2), emptyList(), listOf(mOrfao), truncado = false)

        assertTrue(lista.all { it.marcadorId == preBlockId("cliente:c-removido") })
        assertTrue(lista.none { it.temSeletor() })
    }

    // ---- #7: revogação de READ_CONTACTS em ON_RESUME ----------------------------------------------------------------

    @Test
    fun `ContatosListaDialogo hides loaded contacts when READ_CONTACTS is revoked before ON_RESUME`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val carlos = contato(1L, "k-carlos", "Carlos Mendes", num("(34) 99321-4455"))
        val fonte = FonteFalsa(LeituraContatos.Lidos(listOf(carlos), truncado = false))
        mostrar {
            ContatosListaDialogo(
                fonte = fonte,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
        mostra("Carlos Mendes")
        assertEquals(1, fonte.chamadas.get())

        // Com permissão mantida, ON_RESUME não relê.
        voltarAoApp()
        mostra("Carlos Mendes")
        assertEquals(1, fonte.chamadas.get())

        // Ao revogar e voltar ao app, oculta a lista imediatamente sem expor contatos.
        shadowOf(app).denyPermissions(Manifest.permission.READ_CONTACTS)
        voltarAoApp()
        mostra(ContatosTextos.SEM_ACESSO_TITULO)
        naoMostra("Carlos Mendes")

        // Ao conceder novamente e voltar, relê a lista.
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        voltarAoApp()
        mostra("Carlos Mendes")
        assertEquals(2, fonte.chamadas.get())
    }

    @Test
    fun `ContatosListaDialogo does not interrupt active save when READ_CONTACTS is revoked before ON_RESUME`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val carlos = contato(1L, "k-carlos", "Carlos Mendes", num("(34) 99321-4455"))
        val fonte = FonteFalsa(LeituraContatos.Lidos(listOf(carlos), truncado = false))
        mostrar {
            ContatosListaDialogo(
                fonte = fonte,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                salvando = true,
            )
        }
        mostra("Carlos Mendes")

        shadowOf(app).denyPermissions(Manifest.permission.READ_CONTACTS)
        voltarAoApp()
        mostra("Carlos Mendes")
        naoMostra(ContatosTextos.SEM_ACESSO_TITULO)
    }

    // ---- #8: cursor omitindo colunas opcionais ----------------------------------------------------------------------

    @Test
    fun `AndroidContatosFonte reads cursor omitting optional columns and falls back to NORMALIZED_NUMBER`() = runBlocking {
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
        val fonte = AndroidContatosFonte(RuntimeEnvironment.getApplication().contentResolver)

        // Só CONTACT_ID e NUMBER.
        ContatosProviderFalso.aoConsultar = {
            MatrixCursor(arrayOf(Phone.CONTACT_ID, Phone.NUMBER)).apply {
                addRow(arrayOf<Any?>(1L, "(34) 99123-4567"))
                addRow(arrayOf<Any?>(1L, "(34) 3212-4567"))
            }
        }
        val soObrigatorias = (fonte.ler() as LeituraContatos.Lidos).contatos.single()
        assertEquals("id:1", soObrigatorias.chave)
        assertEquals("(34) 99123-4567", soObrigatorias.nome)
        assertEquals(listOf("(34) 99123-4567", "(34) 3212-4567"), soObrigatorias.numeros.map { it.numero })
        assertTrue(soObrigatorias.numeros.all { it.numeroNormalizado == null && it.tipo == Phone.TYPE_OTHER && it.rotulo == null })

        // NUMBER ausente, mas NORMALIZED_NUMBER presente.
        ContatosProviderFalso.aoConsultar = {
            MatrixCursor(arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NORMALIZED_NUMBER)).apply {
                addRow(arrayOf<Any?>(2L, "Maria Sem Number", "+5534998887766"))
            }
        }
        val soNormalizado = (fonte.ler() as LeituraContatos.Lidos).contatos.single()
        assertEquals("id:2", soNormalizado.chave)
        assertEquals("Maria Sem Number", soNormalizado.nome)
        assertEquals(listOf("+5534998887766"), soNormalizado.numeros.map { it.numero })
        assertEquals("+5534998887766", soNormalizado.numeros.single().numeroNormalizado)

        // Sem NUMBER e sem NORMALIZED_NUMBER -> Falhou (não explode).
        ContatosProviderFalso.aoConsultar = {
            MatrixCursor(arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY)).apply {
                addRow(arrayOf<Any?>(3L, "Sem Coluna"))
            }
        }
        assertSame(LeituraContatos.Falhou, fonte.ler())

        // Sem CONTACT_ID -> Falhou (não explode).
        ContatosProviderFalso.aoConsultar = {
            MatrixCursor(arrayOf(Phone.NUMBER)).apply {
                addRow(arrayOf<Any?>("(34) 99123-4567"))
            }
        }
        assertSame(LeituraContatos.Falhou, fonte.ler())
    }
}
