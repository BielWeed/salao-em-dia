package com.barberflow.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.EscolherClienteConteudo
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.REMOVER_RECUSADO_FUTURO_SEM_DATA
import com.barberflow.app.clientesconversas.RoboAgora
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.clientesconversas.montarDetalhe
import com.barberflow.app.clientesconversas.textoRemocaoRecusada
import com.barberflow.app.data.ClientEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

/**
 * Guardas de carregamento e de fuso (lote 0.5.113) nas folhas de cliente:
 * - [ClienteEditarSheet] exige `clientsLoaded` para salvar/duplicado e `remocaoCarregada` para remover, sem formatar data no fuso fallback.
 * - [montarDetalhe] não afirma "Ainda não veio" nem formata horas/datas no fuso fallback antes do carregamento.
 * - [ClienteDetalheSheet] bloqueia ações enquanto `!dadosCarregados`, bloqueia "Devolver ao robô" enquanto `!sessoesCarregadas`
 *   e [EscolherClienteConteudo] mostra "Carregando…" em vez de lista vazia falsa.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesSheetsGuards05113Test : ClientesSheetHarness() {
    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private val maria = cliente("Maria Souza", "(34) 99811-2020")

    @Test
    fun `novo cliente com clientsLoaded false mantem salvar desabilitado e nao grava`() {
        var aberta by mutableStateOf(true)
        var clientsLoaded by mutableStateOf(false)
        mostrar {
            if (aberta) {
                ClienteEditarSheet(
                    cliente = null,
                    clientes = emptyList(),
                    nomeNoWhatsApp = null,
                    conversasDoCliente = emptyList(),
                    remocao = PodeRemover.Pode,
                    zone = zone,
                    db = db,
                    acoes = acoes,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onUsarCliente = {},
                    clientsLoaded = clientsLoaded,
                )
            }
        }

        digitar(ClientesTextos.CAMPO_NOME, "Lucas Andrade")
        digitar(ClientesTextos.CAMPO_TELEFONE, "(34) 99450-7781")
        assertTrue("sem lista de clientes carregada, Adicionar cliente fica desabilitado", desligado(ClientesTextos.ADICIONAR_CLIENTE))
        assertTrue("nenhum cliente foi gravado antes de carregar", clientesDoBanco().isEmpty())

        clientsLoaded = true
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("com clientsLoaded true o botão volta a habilitar", desligado(ClientesTextos.ADICIONAR_CLIENTE))
    }

    @Test
    fun `duplicado salvo apos rotacao com clientsLoaded false fica aguardando em vez de salvar normal`() {
        semear(listOf(maria, bruno))
        var aberta by mutableStateOf(true)
        var clientesAtual by mutableStateOf<List<ClientEntity>>(listOf(maria, bruno))
        var clientsLoaded by mutableStateOf(true)
        mostrar {
            if (aberta) {
                ClienteEditarSheet(
                    cliente = bruno,
                    clientes = clientesAtual,
                    nomeNoWhatsApp = null,
                    conversasDoCliente = emptyList(),
                    remocao = PodeRemover.Pode,
                    zone = zone,
                    db = db,
                    acoes = acoes,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onUsarCliente = {},
                    clientsLoaded = clientsLoaded,
                )
            }
        }

        digitar(ClientesTextos.CAMPO_TELEFONE, "(34) 99811-2020")
        clicar(ClientesTextos.SALVAR_CLIENTE)
        mostra(ClientesTextos.USAR_ESSE_CLIENTE, ClientesTextos.SALVAR_MESMO_ASSIM)

        clientsLoaded = false
        clientesAtual = emptyList()
        girar()

        mostra("Carregando…")
        naoMostra(ClientesTextos.USAR_ESSE_CLIENTE, ClientesTextos.SALVAR_MESMO_ASSIM)
        assertTrue("com duplicadoId pendente e clientsLoaded false, salvar fica desabilitado", desligado(ClientesTextos.SALVAR_CLIENTE))
    }

    @Test
    fun `editar cliente com remocaoCarregada false desabilita remover e com fuso pendente nao exibe 30_12`() {
        semear(listOf(bruno))
        val futuro = Instant.parse("2026-12-30T02:30:00Z").toEpochMilli()
        val utc = ZoneId.of("UTC")
        assertEquals(
            REMOVER_RECUSADO_FUTURO_SEM_DATA,
            textoRemocaoRecusada(PodeRemover.TemFuturo(futuro), utc, agora, storeZoneLoaded = false),
        )
        assertFalse(
            textoRemocaoRecusada(PodeRemover.TemFuturo(futuro), utc, agora, storeZoneLoaded = false).orEmpty().contains("30/12"),
        )

        var aberta by mutableStateOf(true)
        var remocaoAtual by mutableStateOf<PodeRemover>(PodeRemover.Pode)
        var remocaoCarregada by mutableStateOf(false)
        var storeZoneLoaded by mutableStateOf(true)
        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                if (aberta) {
                    ClienteEditarSheet(
                        cliente = bruno,
                        clientes = listOf(bruno),
                        nomeNoWhatsApp = null,
                        conversasDoCliente = emptyList(),
                        remocao = remocaoAtual,
                        zone = utc,
                        db = db,
                        acoes = acoes,
                        host = hostAgora(),
                        onFechar = { aberta = false },
                        onUsarCliente = {},
                        remocaoCarregada = remocaoCarregada,
                    )
                }
            }
        }

        assertTrue("sem remocaoCarregada, Remover cliente fica desabilitado", desligado(ClientesTextos.REMOVER_CLIENTE))
        mostra("Carregando…")
        naoMostra(ClientesTextos.REMOVER_AVISO)

        remocaoAtual = PodeRemover.TemFuturo(futuro)
        remocaoCarregada = true
        storeZoneLoaded = false
        Snapshot.sendApplyNotifications()
        settle()

        mostra(REMOVER_RECUSADO_FUTURO_SEM_DATA)
        naoMostra(ClientesTextos.REMOVER_CLIENTE)
        assertTrue(
            "sem fuso da loja carregado, não exibe 30/12 no fuso fallback UTC",
            texts().none { it.contains("30/12") },
        )
    }

    @Test
    fun `montarDetalhe protege appointmentsLoaded false e storeZoneLoaded false`() {
        val pausedAt = Instant.parse("2026-12-20T02:30:00Z").toEpochMilli()
        val instante = Instant.parse("2026-12-20T02:45:00Z").toEpochMilli()
        val utc = ZoneId.of("UTC")
        val convBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = pausedAt, lastSeenAt = pausedAt)
        val estranho = conversa("e1", "Thiago", null, paused = true, pausedAt = pausedAt, lastSeenAt = pausedAt)
        val visita = horaDe(bruno.id, "10:00", "2026-12-03")
        semear(listOf(bruno), listOf(convBruno, estranho), horarios = listOf(visita))

        val carregandoHorarios = montarDetalhe(
            linha = linhaDe("Bruno Lima"),
            clients = clientesNoBanco,
            bindings = conversasNoBanco,
            sessions = sessoesNoBanco,
            appointments = emptyList(),
            now = instante,
            zone = utc,
            robo = RoboAgora.RESPONDE,
            appointmentsLoaded = false,
            storeZoneLoaded = true,
        )
        assertEquals("Carregando…", carregandoHorarios.subtitulos[1])
        assertFalse(carregandoHorarios.subtitulos.contains(ClientesTextos.AINDA_NAO_VEIO))

        val semFuso = montarDetalhe(
            linha = linhaDe("Bruno Lima"),
            clients = clientesNoBanco,
            bindings = conversasNoBanco,
            sessions = sessoesNoBanco,
            appointments = horariosNoBanco,
            now = instante,
            zone = utc,
            robo = RoboAgora.RESPONDE,
            appointmentsLoaded = true,
            storeZoneLoaded = false,
        )
        assertEquals("Carregando…", semFuso.subtitulos[1])
        assertTrue(semFuso.status.carregando)
        assertTrue(semFuso.status.texto.contains("Carregando"))
        assertFalse("não formata hora no fuso fallback UTC", semFuso.status.texto.contains("03:30"))
        assertFalse("não formata hora no fuso fallback SP", semFuso.status.texto.contains("00:30"))

        val semFusoDesligado = montarDetalhe(
            linha = linhaDe("Bruno Lima"),
            clients = clientesNoBanco,
            bindings = conversasNoBanco,
            sessions = sessoesNoBanco,
            appointments = horariosNoBanco,
            now = instante,
            zone = utc,
            robo = RoboAgora.DESLIGADO,
            appointmentsLoaded = true,
            storeZoneLoaded = false,
        )
        assertEquals("Carregando…", semFusoDesligado.status.quandoLigar)
        assertTrue(semFusoDesligado.status.carregando)

        val naoClienteSemFuso = montarDetalhe(
            linha = linhaDe("Thiago"),
            clients = clientesNoBanco,
            bindings = conversasNoBanco,
            sessions = sessoesNoBanco,
            appointments = emptyList(),
            now = instante,
            zone = utc,
            robo = RoboAgora.RESPONDE,
            appointmentsLoaded = true,
            storeZoneLoaded = false,
        )
        assertEquals("Escreveu há 15 min · não é cliente", naoClienteSemFuso.subtitulos.single())
        assertFalse("não formata às HH:mm no fuso fallback", naoClienteSemFuso.subtitulos.single().contains("às 02:30"))
        assertFalse("não formata às HH:mm no fuso SP", naoClienteSemFuso.subtitulos.single().contains("às 23:30"))
    }

    @Test
    fun `ClienteDetalheSheet bloqueia acoes sem dadosCarregados e devolver sem sessoesCarregadas`() {
        val convBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(convBruno))
        var aberta by mutableStateOf(true)
        var dadosCarregados by mutableStateOf(false)
        var sessoesCarregadas by mutableStateOf(false)
        val detalhe = detalheDe("Bruno Lima")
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
                    onEditar = {},
                    onBloqueou = { _, _ -> },
                    dadosCarregados = dadosCarregados,
                    sessoesCarregadas = sessoesCarregadas,
                )
            }
        }

        assertTrue(desligado(ClientesTextos.BOTAO_EDITAR))
        assertTrue(desligado(ClientesTextos.BOTAO_DEVOLVER))
        assertTrue(desligado(ClientesTextos.BOTAO_BLOQUEAR))
        assertFalse(nodeWithDescription("Corrigir conversa Bruno Lima").isEnabled())

        dadosCarregados = true
        sessoesCarregadas = false
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(desligado(ClientesTextos.BOTAO_EDITAR))
        assertFalse(desligado(ClientesTextos.BOTAO_BLOQUEAR))
        assertTrue(nodeWithDescription("Corrigir conversa Bruno Lima").isEnabled())
        assertTrue("sem sessoesCarregadas, Devolver ao robô continua bloqueado", desligado(ClientesTextos.BOTAO_DEVOLVER))

        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        mostra(ClientesTextos.CANCELAR)
        dadosCarregados = false
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue("diálogo de confirmação bloqueia confirmar sem dadosCarregados", desligado(ClientesTextos.BOTAO_BLOQUEAR))
        assertFalse("diálogo de confirmação mantém cancelar habilitado sem dadosCarregados", desligado(ClientesTextos.CANCELAR))
    }

    @Test
    fun `EscolherClienteConteudo mostra Carregando em vez de vazio falso quando dadosCarregados false`() {
        var dadosCarregados by mutableStateOf(false)
        mostrar {
            EscolherClienteConteudo(
                titulo = ClientesTextos.BOTAO_JA_TENHO,
                candidatos = emptyList(),
                escolhido = null,
                ocupado = false,
                erro = null,
                onEscolher = {},
                onVoltar = {},
                onConfirmar = {},
                dadosCarregados = dadosCarregados,
            )
        }

        mostra("Carregando…")
        naoMostra("Não há outros clientes cadastrados para ligar esta conversa.")
        assertTrue(desligado(ClientesTextos.CONFIRMAR))

        dadosCarregados = true
        Snapshot.sendApplyNotifications()
        settle()

        mostra("Não há outros clientes cadastrados para ligar esta conversa.")
        naoMostra("Carregando…")
        assertTrue(desligado(ClientesTextos.CONFIRMAR))
    }
}
