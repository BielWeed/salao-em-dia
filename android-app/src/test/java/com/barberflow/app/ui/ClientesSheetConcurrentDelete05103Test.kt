package com.barberflow.app.ui

import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.screens.CLIENT_DELETED_ERROR_MESSAGE
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.ScreenHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Exclusão concorrente de cliente/conversa enquanto [com.barberflow.app.clientesconversas.ClienteEditarSheet] ou
 * [com.barberflow.app.clientesconversas.ClienteDetalheSheet] está aberto ou salvando (lote 0.5.103):
 * o erro não pode ser engolido no estado da folha desmontada, nem um fechamento manual pode vazar erro para depois.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesSheetConcurrentDelete05103Test : ClientesTelaHarness() {

    private fun abrirTelaControlada(
        atualizarDadosAposAcao: Boolean = true,
        antesDeRodarAcao: (suspend () -> Unit)? = null,
    ) {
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
                                    antesDeRodarAcao?.invoke()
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

    @Test(timeout = 30_000)
    fun `concurrent delete while saving edit sheet routes CLIENT_DELETED_ERROR_MESSAGE to host`() {
        semear(clientes = listOf(renato, andre))
        val iniciou = AtomicBoolean(false)
        val liberar = CompletableDeferred<Unit>()
        abrirTelaControlada(antesDeRodarAcao = {
            iniciou.set(true)
            liberar.await()
        })

        try {
            clicarLinha("Renato Dias")
            mostra(ClientesTextos.BOTAO_EDITAR)
            clicar(ClientesTextos.BOTAO_EDITAR)
            mostra(ClientesTextos.EDITAR_TITULO, ClientesTextos.SALVAR_CLIENTE)
            digitar(ClientesTextos.CAMPO_NOME, "Renato Editado")
            clicar(ClientesTextos.SALVAR_CLIENTE)

            esperar("ação de salvar entrou em voo") { iniciou.get() }
            runBlocking { db.clientesDao().deleteClient(renato.id) }
            dados = lerDados()
            settle()
            esperar("folha de edição fechou após exclusão concorrente") {
                !texts().contains(ClientesTextos.EDITAR_TITULO)
            }

            liberar.complete(Unit)
            esperar("aviso de cliente apagado chegou ao host") {
                avisosDoTopo.contains(CLIENT_DELETED_ERROR_MESSAGE)
            }
            esperar("host saiu de ocupado") { !ocupado }
            assertEquals(listOf(CLIENT_DELETED_ERROR_MESSAGE), avisosDoTopo.toList())
            assertTrue("erro não pode virar sucesso ou vazio; veio: $mensagens", mensagens.isEmpty())
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `concurrent delete while removing client routes CLIENT_DELETED_ERROR_MESSAGE to host`() {
        semear(clientes = listOf(renato, andre))
        val iniciou = AtomicBoolean(false)
        val liberar = CompletableDeferred<Unit>()
        abrirTelaControlada(antesDeRodarAcao = {
            iniciou.set(true)
            liberar.await()
        })

        try {
            clicarLinha("Renato Dias")
            clicar(ClientesTextos.BOTAO_EDITAR)
            mostra(ClientesTextos.REMOVER_CLIENTE)
            clicar(ClientesTextos.REMOVER_CLIENTE)
            mostra(ClientesTextos.removerTitulo("Renato Dias"), ClientesTextos.REMOVER_CONFIRMAR)
            clicar(ClientesTextos.REMOVER_CONFIRMAR)

            esperar("ação de remover entrou em voo") { iniciou.get() }
            runBlocking { db.clientesDao().deleteClient(renato.id) }
            dados = lerDados()
            settle()
            esperar("folha de edição fechou após exclusão concorrente") {
                !texts().contains(ClientesTextos.EDITAR_TITULO)
            }

            liberar.complete(Unit)
            esperar("aviso de cliente apagado chegou ao host") {
                avisosDoTopo.contains(CLIENT_DELETED_ERROR_MESSAGE)
            }
            esperar("host saiu de ocupado") { !ocupado }
            assertEquals(listOf(CLIENT_DELETED_ERROR_MESSAGE), avisosDoTopo.toList())
            assertTrue("remoção concorrente não pode devolver sucesso ou vazio; veio: $mensagens", mensagens.isEmpty())
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `concurrent delete during detail sheet Devolver ao robo routes failure to host`() {
        semear(clientes = listOf(bruno, andre), conversas = listOf(conversaBruno, conversaAndre))
        val iniciou = AtomicBoolean(false)
        val liberar = CompletableDeferred<Unit>()
        abrirTelaControlada(antesDeRodarAcao = {
            iniciou.set(true)
            liberar.await()
        })

        try {
            clicarLinha("Bruno Lima")
            mostra(ClientesTextos.SECAO_ROBO, ClientesTextos.BOTAO_DEVOLVER)
            clicar(ClientesTextos.BOTAO_DEVOLVER)

            esperar("ação de devolver entrou em voo") { iniciou.get() }
            runBlocking {
                db.clientesDao().deleteMessagingBinding(conversaBruno.conversationId)
                db.clientesDao().deleteClient(bruno.id)
            }
            dados = lerDados()
            settle()
            esperar("folha de detalhe fechou após exclusão concorrente") {
                !texts().contains(ClientesTextos.SECAO_ROBO)
            }

            liberar.complete(Unit)
            esperar("falha ao devolver chegou ao host") {
                avisosDoTopo.contains(ClientesTextos.DEVOLVER_FALHOU)
            }
            esperar("host saiu de ocupado") { !ocupado }
            assertEquals(listOf(ClientesTextos.DEVOLVER_FALHOU), avisosDoTopo.toList())
            assertTrue("erro de detalhe desmontado não pode virar sucesso ou vazio; veio: $mensagens", mensagens.isEmpty())
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `block finishing after detail sheet unmounts falls back to avisoSemDesfazer without undo strip`() {
        semear(clientes = listOf(bruno, andre), conversas = listOf(conversaBruno, conversaAndre))
        val iniciou = AtomicBoolean(false)
        val liberar = CompletableDeferred<Unit>()
        abrirTelaControlada(antesDeRodarAcao = {
            iniciou.set(true)
            liberar.await()
        })

        try {
            clicarLinha("Bruno Lima")
            mostra(ClientesTextos.SECAO_ROBO, ClientesTextos.BOTAO_BLOQUEAR)
            clicar(ClientesTextos.BOTAO_BLOQUEAR)
            clicar(ClientesTextos.BOTAO_BLOQUEAR)

            esperar("ação de bloquear entrou em voo") { iniciou.get() }
            runBlocking { acoes.removerCliente(bruno.id, agora) }
            dados = lerDados()
            settle()
            esperar("folha de detalhe fechou após remoção do cliente") {
                !texts().contains(ClientesTextos.SECAO_ROBO)
            }

            liberar.complete(Unit)
            val esperado = ClientesTextos.bloqueadoSemDesfazerAviso("Bruno Lima")
            esperar("aviso sem desfazer chegou ao host") { mensagens.contains(esperado) }
            esperar("host saiu de ocupado") { !ocupado }
            assertEquals(listOf(esperado), mensagens.toList())
            assertTrue("bloqueio concluído não deve gerar erro; veio: $avisosDoTopo", avisosDoTopo.isEmpty())
            assertEquals(true, binding(conversaBruno.conversationId)?.blocked)
            naoMostra(ClientesTextos.DESFAZER)
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `timeline 2 forwards error delivered one frame before data refresh when edit sheet closes involuntarily`() {
        semear(clientes = listOf(renato, andre))
        abrirTelaControlada(atualizarDadosAposAcao = false)

        clicarLinha("Renato Dias")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO, ClientesTextos.SALVAR_CLIENTE)
        digitar(ClientesTextos.CAMPO_NOME, "Renato Editado")

        runBlocking { db.clientesDao().deleteClient(renato.id) }
        clicar(ClientesTextos.SALVAR_CLIENTE)

        esperar("erro apareceu dentro da folha ainda aberta") {
            texts().contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        esperar("ação inicial terminou") { !ocupado }
        assertTrue("enquanto a folha está aberta o erro não deve duplicar no host", avisosDoTopo.isEmpty())

        dados = lerDados()
        settle()
        esperar("folha fechou quando dados atualizou") {
            !texts().contains(ClientesTextos.EDITAR_TITULO)
        }
        esperar("erro foi encaminhado ao host no fechamento involuntário") {
            avisosDoTopo.contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        esperar("host saiu de ocupado") { !ocupado }
        assertEquals(listOf(CLIENT_DELETED_ERROR_MESSAGE), avisosDoTopo.toList())
    }

    @Test(timeout = 30_000)
    fun `manual Cancelar after sheet error does not replay error on later deletion`() {
        semear(clientes = listOf(renato, andre))
        abrirTelaControlada(atualizarDadosAposAcao = false)

        clicarLinha("Renato Dias")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO, ClientesTextos.SALVAR_CLIENTE)

        runBlocking { db.clientesDao().deleteClient(renato.id) }
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("erro apareceu dentro da folha") {
            texts().contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        esperar("ação inicial terminou") { !ocupado }
        assertTrue("enquanto a folha está aberta não deve enviar ao host", avisosDoTopo.isEmpty())

        clicar(ClientesTextos.CANCELAR)
        esperar("folha fechou manualmente ao tocar Cancelar") {
            !texts().contains(ClientesTextos.EDITAR_TITULO)
        }

        dados = lerDados()
        settle()
        assertTrue("fechamento manual não pode encaminhar erro ao host", avisosDoTopo.isEmpty())

        clicarLinha("André Souza")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO)
        runBlocking { db.clientesDao().deleteClient(andre.id) }
        dados = lerDados()
        settle()
        esperar("folha de André fechou após exclusão concorrente") {
            !texts().contains(ClientesTextos.EDITAR_TITULO)
        }
        assertTrue("erro limpo no Cancelar não pode vazar para exclusão futura; veio: $avisosDoTopo", avisosDoTopo.isEmpty())
    }
}
