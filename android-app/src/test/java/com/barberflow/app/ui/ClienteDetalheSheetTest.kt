package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.activity.ComponentDialog
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.FotoBloqueio
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.juntoEventKey
import com.barberflow.app.contatos.marcadoEventKey
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.variosEventKey
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * A folha de detalhe de uma pessoa (telas 04, 04b a 04f, 05, 06, 06a, 06b e 06c). Banco de verdade em memória: cada toque
 * é conferido no que ficou gravado. O elenco é o inventado do desenho; agora são 09:10 de 20/12/2026.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteDetalheSheetTest : ClientesSheetHarness() {
    private var aberta by mutableStateOf(true)
    private var abriuEditar = 0
    private val avisos = mutableListOf<String>()
    private val fotosRecebidas = mutableListOf<FotoBloqueio>()
    private val bloqueouAntes = mutableListOf<Pair<String, String>>()

    private fun abrir(nome: String, roboLigado: Boolean = true, comGanchoDeBloquearAntes: Boolean = false) {
        aberta = true
        val detalhe = detalheDe(nome, roboLigado)
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar {
            if (aberta) {
                ClienteDetalheSheet(
                    detalhe = detalhe,
                    candidatos = candidatos,
                    acoes = acoes,
                    bindings = bindings,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onEditar = { abriuEditar++ },
                    onBloqueou = { aviso, fotos ->
                        avisos += aviso
                        fotosRecebidas += fotos
                    },
                    onBloquearAntes = if (comGanchoDeBloquearAntes) { id, nomeWa -> bloqueouAntes += id to nomeWa } else null,
                )
            }
        }
    }

    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private val andre = cliente("André Souza", "(34) 99811-2020")
    private val felipe = cliente("Felipe Ramos", "(34) 99540-1188")
    private val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
    private val marcos = cliente("Marcos Silva", "(34) 99633-1290")

    private fun clicarCorrigir(nomeNoWhatsApp: String) =
        tocar(nodeWithDescription("Corrigir conversa $nomeNoWhatsApp"), "Corrigir conversa $nomeNoWhatsApp")

    // ---- 04: Com você ------------------------------------------------------------------------------------------------

    @Test
    fun `com voce detail shows ele volta sozinho as 09 58 with devolver primary and bloquear`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno), horarios = listOf(horaDe(bruno.id, "10:00", "2026-12-03")))
        abrir("Bruno Lima")
        mostra(
            "Bruno Lima", "(34) 99702-3344 · Cadastrado por você", "Última visita 3 dez",
            "ROBÔ PARA ESTA PESSOA", "Com você — robô pausado",
            "Você respondeu no WhatsApp, então o robô parou. Ele volta sozinho às 09:58.",
            "Devolver ao robô", "Bloquear", "NO WHATSAPP", "Aparece como “Bruno Lima”", "Editar",
        )
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa Bruno Lima"))
        naoMostra("Desbloquear", "É um cliente que já tenho")

        clicar("Devolver ao robô")
        esperar("a conversa voltou ao robô") { binding(conversaBruno.conversationId)?.paused == false }
        esperar("a folha fechou") { !aberta }
        assertEquals(listOf("Conversa devolvida ao robô."), mensagens.toList())
        assertEquals("devolver tira o aviso do celular", listOf(conversaBruno.conversationId), saiuDaEspera.toList())
        assertFalse("devolver não bloqueia", binding(conversaBruno.conversationId)!!.blocked)
    }

    @Test
    fun `devolver that the robot refuses keeps the sheet open and says why`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        abrir("Bruno Lima")
        // A conversa some do banco depois de a folha abrir (limpeza, restauração): o toque não pode fingir que devolveu.
        runBlocking { db.clientesDao().deleteMessagingBinding(conversaBruno.conversationId) }

        clicar("Devolver ao robô")
        esperar("o motivo aparece na folha") { texts().contains("Não foi possível devolver ao robô. Tente de novo.") }
        // Era o teste L3 da tela Conversas: o motivo da recusa é anunciado na hora pelo leitor de tela.
        assertEquals(
            androidx.compose.ui.semantics.LiveRegionMode.Assertive,
            nodeWithText("Não foi possível devolver ao robô. Tente de novo.").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertTrue("a folha continua aberta", aberta)
        assertTrue("nada foi dito no topo como se desse certo", mensagens.all { it.isEmpty() })
    }

    @Test(timeout = 30_000)
    fun `devolver during data maintenance keeps the sheet open and asks to wait`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        abrir("Bruno Lima")

        val enteredMaintenance = CompletableDeferred<Unit>()
        val releaseMaintenance = CompletableDeferred<Unit>()
        val maintenanceJob = CoroutineScope(Dispatchers.IO).launch {
            DataMaintenanceLock.withMaintenance {
                enteredMaintenance.complete(Unit)
                releaseMaintenance.await()
            }
        }
        try {
            runBlocking { withTimeout(5_000L) { enteredMaintenance.await() } }
            assertTrue(DataMaintenanceLock.isMaintenanceActive)

            clicar("Devolver ao robô")
            val aviso = "Espere a cópia ou o apagamento de dados terminar e tente de novo."
            esperar("o aviso de manutenção aparece na folha") { texts().contains(aviso) }
            assertEquals(
                androidx.compose.ui.semantics.LiveRegionMode.Assertive,
                nodeWithText(aviso).config.getOrNull(SemanticsProperties.LiveRegion),
            )
            assertTrue("a folha continua aberta", aberta)
            assertTrue("a conversa não foi devolvida durante a manutenção", binding(conversaBruno.conversationId)!!.paused)
            assertTrue("nada foi dito no topo como se desse certo", mensagens.all { it.isEmpty() })
        } finally {
            releaseMaintenance.complete(Unit)
            val joined = runCatching { runBlocking { withTimeout(5_000L) { maintenanceJob.join() } } }.isSuccess
            if (!joined && maintenanceJob.isActive) maintenanceJob.cancel()
        }
    }

    // ---- 04b e 04f: o robô responde, pediu o barbeiro ------------------------------------------------------------------

    @Test
    fun `robot answering detail shows only bloquear`() {
        semear(listOf(andre), listOf(conversa("a1", "André Souza", andre)), horarios = listOf(horaDe(andre.id, "10:00", "2026-11-28")))
        abrir("André Souza")
        mostra("Respondendo", "O robô responde esta pessoa sozinho.", "Bloquear", "Aparece como “André Souza”")
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa André Souza"))
        naoMostra("Devolver ao robô", "Desbloquear")
    }

    @Test
    fun `barber request nobody answered says so volta quando voce devolver and offers devolver`() {
        val conversaFelipe = conversa("f1", "Felipe Ramos", felipe, lastSeenAt = at("09:06"))
        val sessao = ConversationSessionEntity(conversaFelipe.conversationId, felipe.id, "HUMAN", null, null, null, null, false, at("09:06"), "k")
        semear(listOf(felipe), listOf(conversaFelipe), sessoes = listOf(sessao))
        abrir("Felipe Ramos")
        mostra("Pediu atendimento", "O robô parou e espera você. Só volta quando você devolver.", "Devolver ao robô", "Bloquear")
        naoMostra("Desbloquear")
    }

    // ---- 04d: bloqueado -------------------------------------------------------------------------------------------------

    @Test
    fun `blocked detail shows desbloquear and unblocks the conversation`() {
        val conversaRodrigo = conversa("d1", "Rodrigo Alves", rodrigo, paused = true, blocked = true)
        semear(listOf(rodrigo), listOf(conversaRodrigo))
        abrir("Rodrigo Alves")
        mostra("Bloqueado", "Desbloquear")
        naoMostra("Bloquear", "Devolver ao robô")

        // Uma conversa só e nenhuma ativa: não há o que avisar, desbloqueia direto.
        clicar("Desbloquear")
        naoMostra("Desbloquear Rodrigo Alves?")
        esperar("desbloqueou") { binding(conversaRodrigo.conversationId)?.blocked == false }
        esperar("a folha fechou") { !aberta }
        assertEquals(listOf("Conversa desbloqueada."), mensagens.toList())
    }

    @Test
    fun `a person with one blocked conversation and one active can unblock the blocked one without touching the other`() {
        val ativa = conversa("m1", "Marcos Silva", marcos, paused = true, pausedAt = at("09:00"))
        val bloqueada = conversa("m2", "Marcos", marcos, paused = true, blocked = true)
        semear(listOf(marcos), listOf(ativa, bloqueada))
        abrir("Marcos Silva")
        mostra("Desbloquear", "Bloquear")

        // O robô vai parar na ativa: pergunta antes, e "Cancelar" não grava nada.
        clicar("Desbloquear")
        mostra(
            "Desbloquear Marcos Silva?",
            "Esta pessoa tem outra conversa ativa. Ao desbloquear, o robô vai parar de responder até você indicar em Corrigir qual conversa é dele.",
            "Cancelar",
        )
        assertTrue("só perguntar não desbloqueia", binding(bloqueada.conversationId)!!.blocked)
        clicar("Cancelar")
        settle()
        assertTrue("cancelar não grava nada", binding(bloqueada.conversationId)!!.blocked)
        assertEquals(binding(ativa.conversationId)!!.pausedAt, at("09:00"))
        assertTrue(mensagens.isEmpty())
        assertTrue(aberta)
        naoMostra("Desbloquear Marcos Silva?")

        clicar("Desbloquear")
        clicar("Desbloquear")
        esperar("desbloqueou a bloqueada") { binding(bloqueada.conversationId)?.blocked == false }
        val daAtiva = binding(ativa.conversationId)!!
        assertTrue("a outra conversa continua como estava (pausada pelo dono)", daAtiva.paused)
        assertEquals(at("09:00"), daAtiva.pausedAt)
        assertFalse(daAtiva.blocked)
    }

    @Test
    fun `desbloquear of a marker deletes the row and keeps the client`() {
        val diego = cliente("Diego Costa", "(34) 99654-7788", source = encodeOrigem(OrigemCliente.Contatos("Diego Costa")))
        semear(listOf(diego))
        // O marcador só nasce pelo caminho de dados (T12/T13 vão chamá-lo); a folha nunca o cria sozinha.
        assertTrue(runBlocking { acoes.preBloquearCliente(diego.id, "Diego Costa") })
        recarregarConversas()
        abrir("Diego Costa")
        mostra("Bloqueado", "Desbloquear", "Nome no app", "Nome no WhatsApp")
        naoMostra("Bloquear")

        clicar("Desbloquear")
        esperar("o marcador foi apagado") { conversasDoBanco().isEmpty() }
        esperar("a folha fechou") { !aberta }
        assertNotNull("o cliente continua cadastrado", clienteNoBanco(diego.id))
        assertEquals(listOf("Conversa desbloqueada."), mensagens.toList())
    }

    @Test
    fun `blocked person with two conversations says they come back as two and unblocks without asking`() {
        val a = conversa("d1", "Rodrigo Alves", rodrigo, paused = true, blocked = true)
        val b = conversa("d2", "Rodrigo", rodrigo, paused = true, blocked = true)
        semear(listOf(rodrigo), listOf(a, b))
        abrir("Rodrigo Alves")
        mostra("Se desbloquear, as 2 conversas voltam e você indica qual é dele em Corrigir; até lá o robô não responde.")
        naoMostra("O robô não responde esta pessoa. Se desbloquear, ele volta a responder na próxima mensagem.")
        clicar("Desbloquear")
        esperar("as duas desbloquearam") { binding(a.conversationId)?.blocked == false && binding(b.conversationId)?.blocked == false }
    }

    @Test
    fun `desbloquear on a merged blocked conversation and marker unblocks the conversation and deletes the marker`() {
        val convCaio = conversa("c1", "Caio", null, paused = true, blocked = true)
        val marcCaio = MessagingBindingEntity(
            conversationId = preBlockId("k-caio"), displayLabel = "Caio", clientId = null, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        semear(conversas = listOf(convCaio, marcCaio))
        runBlocking {
            db.dao().insertEvent(InboundEventEntity(variosEventKey(marcCaio.conversationId), at("08:00")))
            db.dao().insertEvent(InboundEventEntity(marcadoEventKey(marcCaio.conversationId), at("08:00")))
            db.dao().insertEvent(InboundEventEntity(juntoEventKey(marcCaio.conversationId, convCaio.conversationId), at("08:00")))
        }
        abrir("Caio")
        mostra(
            "Bloqueado",
            "O robô não responde esta pessoa. Se desbloquear, ele volta a responder na próxima mensagem.",
            "Desbloquear",
        )
        naoMostra("Se desbloquear, as 2 conversas voltam e você indica qual é dele em Corrigir; até lá o robô não responde.")

        clicar("Desbloquear")
        esperar("desbloqueou a conversa e apagou o marcador") {
            binding(convCaio.conversationId)?.blocked == false && binding(marcCaio.conversationId) == null
        }
        esperar("a folha fechou") { !aberta }
        assertNull(binding(marcCaio.conversationId))
        assertTrue(runBlocking { db.clientesDao().contactPreBlocks().isEmpty() })
        assertEquals(listOf("Conversa desbloqueada."), mensagens.toList())
    }

    @Test
    fun `desbloquear keeps a contacts block that may belong to another person of the same name and says so`() {
        val conv = conversa("c1", "Caio", null, paused = true, blocked = true)
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId("k-outro-caio"), displayLabel = "Caio", clientId = null, paused = true,
            lastSeenAt = 0L, blocked = true, pausedAt = 0L,
        )
        semear(conversas = listOf(conv, marcador))
        abrir("Caio")
        clicar("Desbloquear")
        esperar("desbloqueou a conversa") { binding(conv.conversationId)?.blocked == false }
        esperar("a folha fechou") { !aberta }
        assertNotNull("o outro bloqueio continua", binding(marcador.conversationId))
        assertEquals(
            listOf("Conversa desbloqueada. Ainda há um bloqueio com este nome em Bloqueados. Se for outro número desta pessoa, desbloqueie lá também."),
            mensagens.toList(),
        )
    }

    // ---- 05: bloquear, numa transação, com a foto do Desfazer ---------------------------------------------------------

    @Test
    fun `block asks first and blocks in one go handing the photo to the screen`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        abrir("Bruno Lima")

        clicar("Bloquear")
        mostra("Bloquear Bruno Lima?", "O robô não vai mais responder essa pessoa. Você pode desbloquear depois.", "Cancelar")
        assertFalse("só perguntar não bloqueia", binding(conversaBruno.conversationId)!!.blocked)

        clicar("Cancelar")
        settle()
        assertFalse(binding(conversaBruno.conversationId)!!.blocked)
        assertTrue(avisos.isEmpty())

        clicar("Bloquear")
        clicar("Bloquear")
        esperar("bloqueou") { binding(conversaBruno.conversationId)?.blocked == true }
        esperar("a folha fechou") { !aberta }
        assertEquals(listOf("Bruno Lima bloqueado."), avisos)
        assertEquals(1, fotosRecebidas.size)
        val foto = fotosRecebidas.single()
        assertFalse("a foto é de ANTES de bloquear", foto.binding.blocked)
        assertTrue("e guarda a pausa que ele tinha", foto.binding.paused)
        assertEquals(at("08:58"), foto.binding.pausedAt)
    }

    @Test
    fun `block of a person with two conversations blocks both and gives one photo each`() {
        val a = conversa("m1", "Marcos", marcos, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos), listOf(a, b))
        abrir("Marcos Silva")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("as duas bloquearam") { binding(a.conversationId)?.blocked == true && binding(b.conversationId)?.blocked == true }
        esperar("a folha fechou") { !aberta }
        assertEquals(2, fotosRecebidas.size)
        assertEquals(setOf(a.conversationId, b.conversationId), fotosRecebidas.map { it.binding.conversationId }.toSet())
    }

    // ---- 04c e 09f: bloquear antes de escrever ---------------------------------------------------------------------------

    @Test
    fun `contact that never wrote offers bloquear only when the screen wired the hook and never creates a marker itself`() {
        val diego = cliente("Diego Costa", "(34) 99654-7788", source = encodeOrigem(OrigemCliente.Contatos("Diego Costa")))
        semear(listOf(diego))
        abrir("Diego Costa", comGanchoDeBloquearAntes = true)
        mostra(
            "Ainda não escreveu", "O robô responde quando ele escrever pela primeira vez.", "Bloquear",
            "Nome no app", "Nome no WhatsApp",
        )
        assertFalse("nome único: o botão está ligado", desligado("Bloquear"))
        clicar("Bloquear")
        assertEquals(listOf("c-diego-costa" to "Diego Costa"), bloqueouAntes)
        assertTrue("a folha não grava marcador: quem decide é a tela dos contatos", conversasDoBanco().isEmpty())
    }

    @Test
    fun `bloquear is off and explains why when the whatsapp name is shared with another person`() {
        val diego = cliente("Diego Costa", "(34) 99654-7788", source = encodeOrigem(OrigemCliente.Contatos("Diego Costa")))
        val outroDiego = cliente("Diego Costa Jr", "(34) 99100-0001", source = encodeOrigem(OrigemCliente.Contatos("diego costa")))
        semear(listOf(diego, outroDiego))
        abrir("Diego Costa", comGanchoDeBloquearAntes = true)
        mostra("Bloquear", "Mude um dos nomes nos contatos para escolher Bloquear")
        assertTrue("com nome repetido o botão está desligado", desligado("Bloquear"))
        runCatching { clicar("Bloquear") }
        assertTrue("e o toque não chega à tela", bloqueouAntes.isEmpty())
    }

    @Test
    fun `without the hook a person that never wrote has no bloquear and a registered by hand client shows the hint`() {
        val paulo = cliente("Paulo Freitas", "(34) 99100-0099")
        val diego = cliente("Diego Costa", "(34) 99654-7788", source = encodeOrigem(OrigemCliente.Contatos("Diego Costa")))
        semear(listOf(paulo, diego))
        abrir("Paulo Freitas", comGanchoDeBloquearAntes = true)
        mostra("Ainda não escreveu", "Quando ele escrever, você pode bloquear aqui")
        naoMostra("Bloquear", "NO WHATSAPP")
    }

    // ---- 06 e 06c: quem não é cliente --------------------------------------------------------------------------------------

    @Test
    fun `nao cadastrado offers e um cliente que ja tenho and bloquear and has no editar`() {
        val estranho = conversa("e1", "+55 34 99877-1203", null, lastSeenAt = at("09:05"))
        semear(listOf(bruno), listOf(estranho))
        abrir("+55 34 99877-1203")
        mostra(
            "+55 34 99877-1203", "Escreveu há 5 min · não é cliente", "Respondendo",
            "Na próxima mensagem, o robô pergunta o nome e cadastra.", "É um cliente que já tenho", "Bloquear",
        )
        naoMostra("Editar", "NO WHATSAPP", "Devolver ao robô")

        clicar("É um cliente que já tenho")
        mostra("É um cliente que já tenho", "Escolha qual cliente cadastrado corresponde a esta conversa.", "Bruno Lima", "Confirmar", "Voltar")
        assertTrue("Confirmar só liga com alguém escolhido", desligado("Confirmar"))

        clicar("Bruno Lima")
        assertFalse(desligado("Confirmar"))
        clicar("Confirmar")
        esperar("ligou a conversa ao cliente") { binding(estranho.conversationId)?.clientId == bruno.id }
        esperar("a folha fechou") { !aberta }
        assertEquals(listOf("Cliente da conversa atualizado."), mensagens.toList())
    }

    @Test
    fun `thiago com voce not a client offers devolver and ja tenho`() {
        val thiago = conversa("t1", "Thiago", null, paused = true, pausedAt = at("08:40"), lastSeenAt = at("08:40"))
        semear(emptyList(), listOf(thiago))
        abrir("Thiago")
        mostra(
            "Escreveu às 08:40 · não é cliente", "Você respondeu no WhatsApp. O robô volta sozinho às 09:40.",
            "Devolver ao robô", "É um cliente que já tenho", "Bloquear",
        )
        naoMostra("Editar")
    }

    // ---- 06a e 06b: duas conversas, corrigir -------------------------------------------------------------------------------

    @Test
    fun `two conversations show two aparece como lines each with corrigir and no devolver`() {
        semear(listOf(marcos), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrir("Marcos Silva")
        mostra(
            "2 conversas neste cliente", "Aparece como “Marcos”", "Aparece como “Marcos Silva”", "Bloquear",
        )
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa Marcos"))
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa Marcos Silva"))
        assertEquals(0, allNodes().count { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Corrigir" } })
        naoMostra("Devolver ao robô")
    }

    @Test
    fun `corrigir offers outro cliente and separar de marcos silva and separar unlinks only that conversation`() {
        val a = conversa("m1", "Marcos", marcos, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos, andre), listOf(a, b))
        abrir("Marcos Silva")
        // O primeiro Corrigir é o da primeira conversa da lista.
        clicarCorrigir("Marcos")
        mostra(
            "Corrigir conversa", "ESTA CONVERSA APARECE COMO “MARCOS”", "É outro cliente", "Escolher o cliente certo",
            "Separar de Marcos Silva", "O robô pergunta o nome de novo",
            "Marcos Silva tem 2 conversas no WhatsApp. Para ninguém ver o horário de outra pessoa, o robô parou nas duas.",
        )
        naoMostra("Devolver ao robô", "NO WHATSAPP")

        clicar("Separar de Marcos Silva")
        mostra("Separar")
        clicar("Separar")
        esperar("separou a conversa") { binding(a.conversationId)?.clientId == null }
        esperar("a folha fechou") { !aberta }
        assertEquals("a outra conversa continua do cliente", marcos.id, binding(b.conversationId)?.clientId)
        assertEquals(listOf("Conversa separada do cliente."), mensagens.toList())
    }

    @Test
    fun `outro cliente moves the conversation to the chosen client`() {
        val a = conversa("m1", "Marcos", marcos, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos, andre), listOf(a, b))
        abrir("Marcos Silva")
        clicarCorrigir("Marcos")
        clicar("É outro cliente")
        mostra("É outro cliente", "André Souza", "Confirmar")
        naoMostra("Marcos Silva")
        assertTrue(desligado("Confirmar"))
        clicar("André Souza")
        clicar("Confirmar")
        esperar("a conversa foi para o André") { binding(a.conversationId)?.clientId == andre.id }
        esperar("a folha fechou") { !aberta }
        assertEquals("a outra segue com o Marcos", marcos.id, binding(b.conversationId)?.clientId)
    }

    @Test
    fun `outro cliente lists the other clients in pt-BR alphabetical order`() {
        // Era o teste "Trocar cliente na Conversas ordena em pt-BR": o seletor de Corrigir usa a mesma ordem da lista.
        val zelia = cliente("Zélia")
        val ana = cliente("ana")
        val atila = cliente("Átila")
        val erico = cliente("Érico")
        val a = conversa("m1", "Marcos", marcos, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos, zelia, ana, atila, erico), listOf(a, b))
        abrir("Marcos Silva")
        clicarCorrigir("Marcos")
        clicar("É outro cliente")
        mostra("ana", "Átila", "Érico", "Zélia", "Confirmar")
        val esperada = listOf("ana", "Átila", "Érico", "Zélia")
        val naTela = texts().filter { it in esperada }
        assertEquals("os clientes aparecem em ordem alfabética pt-BR", esperada, naTela)
    }

    @Test
    fun `voltar in corrigir goes back to the detail inside the same sheet`() {
        semear(listOf(marcos), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrir("Marcos Silva")
        clicarCorrigir("Marcos")
        mostra("Corrigir conversa")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("2 conversas neste cliente", "NO WHATSAPP")
        naoMostra("Corrigir conversa")
    }

    @Test
    fun `the phone back button goes one step at a time and only closes the sheet from the detail`() {
        semear(listOf(marcos, andre), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrir("Marcos Silva")
        clicarCorrigir("Marcos")
        clicar("É outro cliente")
        mostra("André Souza", "Confirmar")
        val voltarDoCelular = {
            (ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            repeat(5) { settle() }
        }

        voltarDoCelular()
        assertTrue("do seletor volta para Corrigir, sem fechar", aberta)
        mostra("Corrigir conversa")
        naoMostra("Confirmar")

        voltarDoCelular()
        assertTrue("de Corrigir volta para a ficha, sem fechar", aberta)
        mostra("2 conversas neste cliente", "NO WHATSAPP")
        naoMostra("Corrigir conversa")

        voltarDoCelular()
        esperar("da ficha, fecha") { !aberta }
    }

    // ---- 04e: robô desligado para todos ----------------------------------------------------------------------------------------

    @Test
    fun `robot off says when it comes back and still lets the owner block`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        abrir("Bruno Lima", roboLigado = false)
        mostra(
            "Robô desligado para todos", "Ligue no topo de Clientes. Enquanto estiver desligado, ninguém recebe resposta.",
            "Quando ligar, Bruno continua com você até 09:58", "Bloquear", "Devolver ao robô",
        )
    }

    @Test
    fun `robot off with two conversations tells owner to resolve in corrigir without devolver`() {
        semear(
            listOf(marcos),
            listOf(
                conversa("m1", "Marcos", marcos, paused = true),
                conversa("m2", "Marcos Silva", marcos, paused = true),
            ),
        )
        abrir("Marcos Silva", roboLigado = false)
        mostra(
            "Robô desligado para todos",
            "Ligue no topo de Clientes. Enquanto estiver desligado, ninguém recebe resposta.",
            "Quando ligar, Marcos não recebe resposta até você resolver as 2 conversas em Corrigir",
            "Aparece como “Marcos”",
            "Aparece como “Marcos Silva”",
            "Bloquear",
        )
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa Marcos"))
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa Marcos Silva"))
        naoMostra("Devolver ao robô")
    }

    // ---- Editar e ocupado ---------------------------------------------------------------------------------------------------------

    @Test
    fun `editar asks the screen to open the edit sheet`() {
        semear(listOf(andre), listOf(conversa("a1", "André Souza", andre)))
        abrir("André Souza")
        clicar("Editar")
        assertEquals(1, abriuEditar)
    }

    @Test
    fun `sheet cannot be dismissed while busy and buttons that write are off`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        abrir("Bruno Lima")
        ocupado = true
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(desligado("Devolver ao robô"))
        assertTrue(desligado("Bloquear"))

        val folha = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava a folha aberta", folha)
        val alturaDoBloquear = {
            roots().last().walk().first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Bloquear" } }.boundsInWindow.top
        }
        repeat(5) { settle() }
        val antes = alturaDoBloquear()
        folha!!.onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        assertEquals("a folha não pode deslizar para fora no voltar enquanto grava", antes, alturaDoBloquear(), 1f)
        assertTrue("voltar não fecha enquanto grava", folha.isShowing)
        roots().last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertTrue("arrastar não fecha enquanto grava", folha.isShowing)
        assertTrue(aberta)

        ocupado = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(desligado("Devolver ao robô"))
    }

    @Test
    fun `erro in detalhe is cleared when opening corrigir`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        abrir("Bruno Lima")
        runBlocking { db.clientesDao().deleteMessagingBinding(conversaBruno.conversationId) }

        clicar("Devolver ao robô")
        esperar("erro aparece no detalhe") { texts().contains("Não foi possível devolver ao robô. Tente de novo.") }
        clicarCorrigir("Bruno Lima")
        mostra("Corrigir conversa")
        naoMostra("Não foi possível devolver ao robô. Tente de novo.")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        naoMostra("Não foi possível devolver ao robô. Tente de novo.")
    }

    @Test
    fun `erro in detalhe is cleared when opening e um cliente que ja tenho`() {
        val estranho = conversa("e1", "Thiago", null, paused = true, pausedAt = at("08:40"), lastSeenAt = at("08:40"))
        semear(listOf(bruno), listOf(estranho))
        abrir("Thiago")
        runBlocking { db.clientesDao().deleteMessagingBinding(estranho.conversationId) }

        clicar("Devolver ao robô")
        esperar("erro aparece no detalhe") { texts().contains("Não foi possível devolver ao robô. Tente de novo.") }
        clicar("É um cliente que já tenho")
        mostra("É um cliente que já tenho", "Bruno Lima")
        naoMostra("Não foi possível devolver ao robô. Tente de novo.")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        naoMostra("Não foi possível devolver ao robô. Tente de novo.")
    }

    @Test
    fun `erro in escolher is cleared when going back by button or phone back`() {
        val a = conversa("m1", "Marcos", marcos, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos, andre), listOf(a, b))
        abrir("Marcos Silva")
        clicarCorrigir("Marcos")
        clicar("É outro cliente")
        runBlocking { db.clientesDao().deleteMessagingBinding(a.conversationId) }

        // 1) Voltar pelo botão da etapa limpa o erro.
        clicar("André Souza")
        clicar("Confirmar")
        esperar("erro aparece em escolher") { texts().contains("Não foi possível trocar o cliente. Tente de novo.") }
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("Corrigir conversa")
        naoMostra("Não foi possível trocar o cliente. Tente de novo.")

        // 2) Voltar pelo botão físico do celular também limpa o erro.
        clicar("É outro cliente")
        clicar("André Souza")
        clicar("Confirmar")
        esperar("erro reaparece em escolher") { texts().contains("Não foi possível trocar o cliente. Tente de novo.") }
        (ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        mostra("Corrigir conversa")
        naoMostra("Não foi possível trocar o cliente. Tente de novo.")
    }

    @Test
    fun `when conversaEmFoco disappears while in escolher, sheet falls back to detalhe with erro and step state cleared`() {
        val a = conversa("m1", "Marcos", marcos, paused = true)
        val b = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos, andre), listOf(a, b))
        var detalheAtual by mutableStateOf(detalheDe("Marcos Silva"))
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar {
            if (aberta) {
                ClienteDetalheSheet(
                    detalhe = detalheAtual,
                    candidatos = candidatos,
                    acoes = acoes,
                    bindings = bindings,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onEditar = { abriuEditar++ },
                    onBloqueou = { aviso, fotos ->
                        avisos += aviso
                        fotosRecebidas += fotos
                    },
                )
            }
        }

        clicarCorrigir("Marcos")
        clicar("É outro cliente")
        runBlocking { db.clientesDao().deleteMessagingBinding(a.conversationId) }
        clicar("André Souza")
        clicar("Confirmar")
        esperar("erro aparece em escolher") { texts().contains("Não foi possível trocar o cliente. Tente de novo.") }

        conversasNoBanco.remove(a)
        detalheAtual = detalheDe("Marcos Silva")
        Snapshot.sendApplyNotifications()
        settle()

        mostra("Aparece como “Marcos Silva”", "Bloquear")
        assertNotNull(nodeWithDescriptionOrNull("Corrigir conversa Marcos Silva"))
        naoMostra("Não foi possível trocar o cliente. Tente de novo.", "É outro cliente", "Corrigir conversa")

        conversasNoBanco.add(0, a)
        detalheAtual = detalheDe("Marcos Silva")
        Snapshot.sendApplyNotifications()
        settle()

        mostra("2 conversas neste cliente")
        naoMostra("Corrigir conversa", "É outro cliente", "Não foi possível trocar o cliente. Tente de novo.")
    }

    @Test
    fun `escolher cliente with empty candidates shows clear empty notice without clipping`() {
        val thiago = conversa("t1", "Thiago", null, paused = true, pausedAt = at("08:40"), lastSeenAt = at("08:40"))
        semear(emptyList(), listOf(thiago))
        abrir("Thiago")

        mostra("É um cliente que já tenho")
        clicar("É um cliente que já tenho")

        val aviso = "Não há outros clientes cadastrados para ligar esta conversa."
        mostra("É um cliente que já tenho", aviso, "Confirmar", "Voltar")
        assertTrue("Confirmar fica desligado sem candidatos", desligado("Confirmar"))

        val janela = roots().last().boundsInRoot
        val avisoNo = nodeWithText(aviso)
        assertTrue(
            "aviso vazio visível sem corte na janela ($janela); bounds=${avisoNo.boundsInRoot}",
            avisoNo.boundsInRoot.height > 0f &&
                avisoNo.boundsInRoot.top >= janela.top - 0.5f &&
                avisoNo.boundsInRoot.bottom <= janela.bottom + 0.5f &&
                avisoNo.boundsInRoot.left >= janela.left - 0.5f &&
                avisoNo.boundsInRoot.right <= janela.right + 0.5f,
        )

        clicar("Voltar")
        mostra("Devolver ao robô", "É um cliente que já tenho")
        naoMostra(aviso)
    }
}
