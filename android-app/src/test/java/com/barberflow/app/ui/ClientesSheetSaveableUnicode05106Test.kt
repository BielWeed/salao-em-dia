package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.barberflow.app.barbearia.hasCatalogNameText
import com.barberflow.app.barbearia.isUnicodeSpace
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.limitClientPhone
import com.barberflow.app.barbearia.trimUnicodeSpaces
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.screens.CLIENT_DELETED_ERROR_MESSAGE
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.mergeEditedClient
import com.barberflow.app.screens.resolveSavedClientNameConfirmed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Regressões do lote 05106:
 * - erroNaFolhaDetalhe e erroNaFolhaEditar preservados via rememberSaveable após rotação (recreate()).
 * - mergeEditedClient, resolveSavedClientNameConfirmed e ClienteEditarSheet aplicando trim Unicode
 *   (\u00A0, \u2007, \u202F, \u0085, \u2009, \u3000 e demais espaços Unicode) sem alterar cliente inalterado.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesSheetSaveableUnicode05106Test : ClientesTelaHarness() {
    private var folhaEditarAberta by mutableStateOf(false)
    private var clienteEmEdicaoFolha by mutableStateOf<ClientEntity?>(null)
    private var clientesFolha by mutableStateOf<List<ClientEntity>>(emptyList())

    private fun abrirTelaControlada(atualizarDadosAposAcao: Boolean = false) {
        val emCurso = AtomicBoolean(false)
        dados = lerDados()
        mostrar {
            val atuais = dados
            if (atuais != null && telaVisivel) {
                ClientesTela(
                    db = db,
                    data = atuais,
                    host = ScreenHost(
                        busy = ocupado,
                        execute = execute@{ bloco ->
                            if (!emCurso.compareAndSet(false, true)) return@execute
                            ocupado = true
                            escopoTela.launch {
                                try {
                                    runCatching { bloco() }
                                        .onSuccess { mensagens += it }
                                        .onFailure { avisosDoTopo += it.message.orEmpty() }
                                } finally {
                                    withContext(NonCancellable + Dispatchers.Main) {
                                        emCurso.set(false)
                                        ocupado = false
                                    }
                                }
                                if (atualizarDadosAposAcao) {
                                    val novos = lerDados()
                                    withContext(Dispatchers.Main) { dados = novos }
                                }
                            }
                        },
                        navigate = { destinos += it },
                        onOpenAppointment = {},
                    ),
                    robot = robo,
                    esperarAviso = { relogioDaFaixa(it) },
                )
            }
        }
    }

    private fun abrirFolhaEditarDireta(inicial: ClientEntity?) {
        clientesFolha = clientesDoBanco()
        clienteEmEdicaoFolha = inicial
        folhaEditarAberta = true
        mostrar {
            if (folhaEditarAberta) {
                val alvo = clienteEmEdicaoFolha
                val todos = clientesFolha
                key(alvo?.id ?: "novo") {
                    ClienteEditarSheet(
                        cliente = alvo,
                        clientes = todos,
                        nomeNoWhatsApp = null,
                        conversasDoCliente = emptyList(),
                        remocao = PodeRemover.Pode,
                        zone = zone,
                        db = db,
                        acoes = acoes,
                        host = hostAgora(),
                        onFechar = { folhaEditarAberta = false },
                        onUsarCliente = {},
                    )
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun `rotation preserves erroNaFolhaEditar and forwards error on concurrent delete`() {
        semear(clientes = listOf(renato, andre))
        abrirTelaControlada(atualizarDadosAposAcao = false)

        clicarLinha("Renato Dias")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO, ClientesTextos.SALVAR_CLIENTE)
        digitar(ClientesTextos.CAMPO_NOME, "Renato Editado")

        runBlocking { db.clientesDao().deleteClient(renato.id) }
        clicar(ClientesTextos.SALVAR_CLIENTE)

        esperar("erro apareceu dentro da folha de edição") {
            texts().contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        esperar("ação inicial terminou") { !ocupado }
        assertTrue("enquanto a folha está aberta não deve enviar ao host", avisosDoTopo.isEmpty())

        girar()
        mostra(ClientesTextos.EDITAR_TITULO, CLIENT_DELETED_ERROR_MESSAGE)
        assertTrue("após girar com a folha ainda aberta não deve duplicar no host", avisosDoTopo.isEmpty())

        dados = lerDados()
        settle()
        esperar("folha de edição fechou após exclusão concorrente") {
            !texts().contains(ClientesTextos.EDITAR_TITULO)
        }
        esperar("erro preservado após rotação chegou ao host") {
            avisosDoTopo.contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        assertEquals(listOf(CLIENT_DELETED_ERROR_MESSAGE), avisosDoTopo.toList())
    }

    @Test(timeout = 30_000)
    fun `rotation preserves erroNaFolhaDetalhe and forwards error on concurrent delete`() {
        semear(clientes = listOf(bruno, andre), conversas = listOf(conversaBruno, conversaAndre))
        abrirTelaControlada(atualizarDadosAposAcao = false)

        clicarLinha("Bruno Lima")
        mostra(ClientesTextos.SECAO_ROBO, ClientesTextos.BOTAO_DEVOLVER)

        runBlocking { db.clientesDao().deleteMessagingBinding(conversaBruno.conversationId) }
        clicar(ClientesTextos.BOTAO_DEVOLVER)

        esperar("erro apareceu dentro da folha de detalhe") {
            texts().contains(ClientesTextos.DEVOLVER_FALHOU)
        }
        esperar("ação inicial terminou") { !ocupado }
        assertTrue("enquanto a folha está aberta não deve enviar ao host", avisosDoTopo.isEmpty())

        girar()
        mostra(ClientesTextos.SECAO_ROBO, ClientesTextos.DEVOLVER_FALHOU)
        assertTrue("após girar com a folha ainda aberta não deve duplicar no host", avisosDoTopo.isEmpty())

        runBlocking { db.clientesDao().deleteClient(bruno.id) }
        dados = lerDados()
        settle()
        esperar("folha de detalhe fechou após exclusão concorrente") {
            !texts().contains(ClientesTextos.SECAO_ROBO)
        }
        esperar("erro preservado após rotação chegou ao host") {
            avisosDoTopo.contains(ClientesTextos.DEVOLVER_FALHOU)
        }
        assertEquals(listOf(ClientesTextos.DEVOLVER_FALHOU), avisosDoTopo.toList())
    }

    @Test(timeout = 30_000)
    fun `rotation then manual Cancelar clears erroNaFolhaEditar without leaking to next sheet`() {
        semear(clientes = listOf(renato, andre))
        abrirTelaControlada(atualizarDadosAposAcao = false)

        clicarLinha("Renato Dias")
        clicar(ClientesTextos.BOTAO_EDITAR)
        runBlocking { db.clientesDao().deleteClient(renato.id) }
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("erro apareceu dentro da folha") {
            texts().contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        esperar("ação inicial terminou") { !ocupado }

        girar()
        mostra(ClientesTextos.EDITAR_TITULO, CLIENT_DELETED_ERROR_MESSAGE)
        clicar(ClientesTextos.CANCELAR)
        esperar("folha fechou ao tocar Cancelar") {
            !texts().contains(ClientesTextos.EDITAR_TITULO)
        }

        dados = lerDados()
        settle()
        assertTrue("fechamento manual após rotação não deve encaminhar erro", avisosDoTopo.isEmpty())

        clicarLinha("André Souza")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO)
        runBlocking { db.clientesDao().deleteClient(andre.id) }
        dados = lerDados()
        settle()
        esperar("folha de André fechou após exclusão concorrente") {
            !texts().contains(ClientesTextos.EDITAR_TITULO)
        }
        assertTrue("erro limpo após rotação não pode vazar para outra folha; veio: $avisosDoTopo", avisosDoTopo.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `mergeEditedClient treats unicode spaces as empty and preserves unchanged existing client`() {
        val unicodeSpaces = listOf("\u00A0", "\u2007", "\u202F", "\u0085", "\u2009", "\u3000")
        for (space in unicodeSpaces) {
            assertTrue("isUnicodeSpace deve reconhecer ${space.first().code}", isUnicodeSpace(space.first()))
            assertEquals("", space.trimUnicodeSpaces())
            assertFalse("hasCatalogNameText deve recusar espaço ${space.first().code}", hasCatalogNameText(space))
            assertTrue(
                "limitClientPhone + trimUnicodeSpaces deve esvaziar ${space.first().code}",
                isValidClientPhone(limitClientPhone(space).trimUnicodeSpaces()),
            )
            assertEquals("", limitClientPhone(space).trimUnicodeSpaces())

            val created = mergeEditedClient(
                existing = null,
                initialName = "",
                submittedName = "Carlos Silva",
                submittedPhone = space,
                targetId = "new-${space.first().code}",
            )
            assertEquals("Carlos Silva", created.name)
            assertEquals("", created.phone)
            assertThrows(IllegalArgumentException::class.java) {
                mergeEditedClient(
                    existing = null,
                    initialName = "",
                    submittedName = space,
                    submittedPhone = space,
                    targetId = "new-blank-${space.first().code}",
                )
            }

            val existing = ClientEntity(
                id = "wa-${space.first().code}",
                name = "Carlos Silva",
                phone = "(34) 99888-7777",
                source = "whatsapp",
                nameConfirmed = false,
            )
            val paddedUnchanged = mergeEditedClient(
                existing = existing,
                initialName = "Carlos Silva",
                submittedName = "${space}Carlos Silva$space",
                submittedPhone = "$space(34) 99888-7777$space",
                targetId = existing.id,
                initialPhone = "(34) 99888-7777",
            )
            assertEquals("Carlos Silva", paddedUnchanged.name)
            assertEquals("(34) 99888-7777", paddedUnchanged.phone)
            assertFalse(paddedUnchanged.nameConfirmed)

            val legacyName = "${space}Carlos Silva$space"
            val legacyUnchanged = existing.copy(name = legacyName, phone = space)
            val keptLegacy = mergeEditedClient(
                existing = legacyUnchanged,
                initialName = legacyName,
                submittedName = "Carlos Silva",
                submittedPhone = "",
                targetId = legacyUnchanged.id,
                initialPhone = space,
            )
            assertEquals(legacyName, keptLegacy.name)
            assertEquals(space, keptLegacy.phone)
            assertFalse(keptLegacy.nameConfirmed)

            val bgPhonePreserved = mergeEditedClient(
                existing = existing,
                initialName = "Carlos Silva",
                submittedName = "Carlos Eduardo",
                submittedPhone = "",
                targetId = existing.id,
                initialPhone = space,
            )
            assertEquals("Carlos Eduardo", bgPhonePreserved.name)
            assertEquals("(34) 99888-7777", bgPhonePreserved.phone)
            assertTrue(bgPhonePreserved.nameConfirmed)

            val phoneCleared = mergeEditedClient(
                existing = existing,
                initialName = "Carlos Silva",
                submittedName = "Carlos Silva",
                submittedPhone = space,
                targetId = existing.id,
                initialPhone = "(34) 99888-7777",
            )
            assertEquals("Carlos Silva", phoneCleared.name)
            assertEquals("", phoneCleared.phone)

            assertFalse(
                resolveSavedClientNameConfirmed(
                    existing.copy(name = "${space}Carlos Silva$space", nameConfirmed = false),
                    "Carlos Silva",
                ),
            )
        }

        // U+0085 não é reconhecido por Char.isWhitespace() na JVM, então ClientEntity aceita como legado.
        val legacyNel = ClientEntity(
            id = "wa-nel",
            name = "\u0085",
            phone = "\u0085",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val keptNel = mergeEditedClient(
            existing = legacyNel,
            initialName = "\u0085",
            submittedName = "",
            submittedPhone = "",
            targetId = legacyNel.id,
            initialPhone = "\u0085",
        )
        assertEquals("\u0085", keptNel.name)
        assertEquals("\u0085", keptNel.phone)
        assertFalse(keptNel.nameConfirmed)
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet rejects name containing only unicode spaces`() {
        abrirFolhaEditarDireta(null)
        for (space in listOf("\u00A0", "\u202F", "\u2007", "\u0085", "\u2009", "\u3000")) {
            digitar(ClientesTextos.CAMPO_NOME, space)
            clicar(ClientesTextos.ADICIONAR_CLIENTE)
            mostra(ClientesTextos.INFORME_NOME)
            assertTrue("não deve salvar nome só com espaço Unicode", clientesDoBanco().isEmpty())
            assertTrue(folhaEditarAberta)
        }
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet saves phone containing only unicode spaces as empty and shows Sem telefone`() {
        abrirFolhaEditarDireta(null)
        digitar(ClientesTextos.CAMPO_NOME, "Lucas Andrade")
        digitar(ClientesTextos.CAMPO_TELEFONE, "\u00A0")
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        esperar("gravou novo cliente sem telefone") { clientesDoBanco().any { it.name == "Lucas Andrade" } }
        val criado = clientesDoBanco().single()
        assertEquals("", criado.phone)
        esperar("folha fechou") { !folhaEditarAberta }

        // Reabre na edição: exibe "Sem telefone".
        clientesFolha = clientesDoBanco()
        clienteEmEdicaoFolha = criado
        folhaEditarAberta = true
        settle()
        assertEquals(ClientesTextos.SEM_TELEFONE, textoDesenhadoDoCampo(ClientesTextos.CAMPO_TELEFONE))

        // Edita substituindo telefone vazio por \u2009: continua salvando como "".
        digitar(ClientesTextos.CAMPO_TELEFONE, "\u2009")
        digitar(ClientesTextos.CAMPO_NOME, "Lucas Andrade Neto")
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("atualizou nome mantendo telefone vazio") {
            clienteNoBanco(criado.id)?.name == "Lucas Andrade Neto"
        }
        val atualizado = requireNotNull(clienteNoBanco(criado.id))
        assertEquals("", atualizado.phone)
        esperar("folha fechou após edição") { !folhaEditarAberta }

        // Também valida limpar um telefone preenchido com \u00A0 e \u2009.
        val comTelefone = cliente("Bruno Lima", "(34) 99702-3344")
        semear(listOf(comTelefone))
        clientesFolha = clientesDoBanco()
        clienteEmEdicaoFolha = comTelefone
        folhaEditarAberta = true
        settle()
        digitar(ClientesTextos.CAMPO_TELEFONE, "\u00A0\u2009")
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("limpou telefone com espaços Unicode") {
            clienteNoBanco(comTelefone.id)?.phone == ""
        }
        esperar("folha fechou após limpar telefone") { !folhaEditarAberta }

        clientesFolha = clientesDoBanco()
        clienteEmEdicaoFolha = clienteNoBanco(comTelefone.id)
        folhaEditarAberta = true
        settle()
        assertEquals(ClientesTextos.SEM_TELEFONE, textoDesenhadoDoCampo(ClientesTextos.CAMPO_TELEFONE))
    }
}
