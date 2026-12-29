package com.barberflow.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.InstalacaoItemScreen
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Regressoes do lote 05116-busy-b:
 * - Guarda sincrona de 1 quadro (`executionState.inFlight.get() == true` com `host.busy == false` e
 *   `executionState.busy == false`) em `InstalacaoScreen`, `InstalacaoItemScreen`, `ClientesTela`,
 *   `NovoAgendamentoScreen`, `ClienteDetalheSheet` e `ClienteEditarSheet`.
 * - Reabilitacao do botao `Desfazer` quando o toque cai nessa janela de 1 quadro.
 * - Recomposicao de `NovoAgendamentoScreen` quando `args.time` muda (`remember(args.time)`).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class BusyOneFrameB05116Test : ClientesSheetHarness() {

    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private val monday: LocalDate = LocalDate.of(2031, 2, 3)
    private val bookingNowMs: Long =
        LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

    @After
    fun restoreClockAndDestroyUiFirst() {
        agendaNowEpochMs = System::currentTimeMillis
        // Destroi a Activity antes de ClientesSheetHarness.fechaBanco() fechar o Room em memoria.
        fechaHarness()
    }

    private fun appData(
        clients: List<ClientEntity> = emptyList(),
        services: List<ServiceEntity> = emptyList(),
        professionals: List<ProfessionalEntity> = emptyList(),
        professionalServices: List<ProfessionalServiceEntity> = emptyList(),
        workingHours: List<WorkingHoursEntity> = emptyList(),
        workingHoursLoaded: Boolean = true,
        sessions: List<ConversationSessionEntity> = emptyList(),
    ): AppData = AppData(
        services = services,
        professionals = professionals,
        clients = clients,
        appointments = emptyList(),
        workingHours = workingHours,
        timeBlocks = emptyList(),
        messagingBindings = conversasNoBanco.toList(),
        botSettings = null,
        zone = zone,
        workingHoursLoaded = workingHoursLoaded,
        professionalServices = professionalServices,
        conversations = sessions,
    )

    private fun robotLigado(): RobotStatus = RobotStatus(
        licensed = true,
        notificationPermission = true,
        listenerConnected = true,
        operationalConsent = true,
        paused = false,
    )

    private fun showingDialogsCount(): Int = ShadowDialog.getShownDialogs().count { it.isShowing }

    /**
     * Nota: em `NovoAgendamentoScreen`, `remember(args.time)` atualiza `initialPrefilledTime`, mas
     * `selectedTimeText` ainda usa `rememberSaveable` sem chave e `LaunchedEffect` zera
     * `awaitingPrefillHours` em `hoursResolved = data.workingHoursLoaded && selectedProfessional != null`.
     * Este teste garante que a recomposicao com novo `args.time` ocorre sem erro e preserva a tela;
     * nao alega discriminar `remember(args.time)` pela arvore semantica enquanto essas duas chaves
     * nao mudarem.
     */
    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen recomposes cleanly when args time changes`() {
        agendaNowEpochMs = { bookingNowMs }
        val renato = ClientEntity("c1", "Renato Duarte", "34991110001")
        val fabio = ProfessionalEntity("p1", "Fabio")
        val corte = ServiceEntity("s1", "Corte", 30, 4_500L)
        val link = ProfessionalServiceEntity("p1", "s1")
        val hours = WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 12 * 60)
        var args by mutableStateOf(
            Destination.NovoAgendamento(date = monday.toString(), time = "09:00", professionalId = "p1"),
        )
        var dataState by mutableStateOf(
            appData(
                clients = listOf(renato),
                services = listOf(corte),
                professionals = listOf(fabio),
                professionalServices = listOf(link),
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                NovoAgendamentoScreen(
                    db = db,
                    data = dataState,
                    host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                    args = args,
                    onBack = {},
                )
            }
        }

        mostra("Novo agendamento", "Confirmar agendamento")

        args = Destination.NovoAgendamento(date = monday.toString(), time = "10:00", professionalId = "p1")
        Snapshot.sendApplyNotifications()
        settle()

        dataState = dataState.copy(workingHours = listOf(hours), workingHoursLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()

        clicar("Renato Duarte")
        assertTrue(
            "Confirmar agendamento deve habilitar apos carregar expediente",
            clickableWithText("Confirmar agendamento").isEnabled(),
        )
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen blocks synchronous taps while executionState inFlight is true`() {
        agendaNowEpochMs = { bookingNowMs }
        val renato = ClientEntity("c1", "Renato Duarte", "34991110001")
        val fabio = ProfessionalEntity("p1", "Fabio")
        val corte = ServiceEntity("s1", "Corte", 30, 4_500L)
        val link = ProfessionalServiceEntity("p1", "s1")
        val hours = WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 12 * 60)
        val exec = OperationalExecutionState()
        var executeCalls = 0
        var backCalls = 0

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                NovoAgendamentoScreen(
                    db = db,
                    data = appData(
                        clients = listOf(renato),
                        services = listOf(corte),
                        professionals = listOf(fabio),
                        professionalServices = listOf(link),
                        workingHours = listOf(hours),
                    ),
                    host = ScreenHost(
                        busy = false,
                        execute = { executeCalls++ },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    args = Destination.NovoAgendamento(date = monday.toString(), time = "09:00", professionalId = "p1"),
                    onBack = { backCalls++ },
                )
            }
        }

        clicar("Renato Duarte")
        mostra("Trocar")
        assertTrue(clickableWithText("Confirmar agendamento").isEnabled())

        exec.inFlight.set(true)
        assertFalse(exec.busy)

        tocar(nodeWithDescription("Fechar"), "Fechar")
        assertEquals("Fechar nao pode navegar durante inFlight", 0, backCalls)

        clicar("Trocar")
        mostra("Trocar")
        naoMostra("Cadastrar novo cliente")

        clicar("Confirmar agendamento")
        assertEquals("Confirmar agendamento nao pode chamar execute durante inFlight", 0, executeCalls)

        exec.inFlight.set(false)
        clicar("Trocar")
        clicar("Cadastrar novo cliente")
        mostra("Novo cliente")

        exec.inFlight.set(true)
        clicar("Cancelar")
        mostra("Novo cliente")

        exec.inFlight.set(false)
        clicar("Cancelar")
        naoMostra("Novo cliente")

        clicar("Renato Duarte")
        clicar("Confirmar agendamento")
        assertEquals("Confirmar agendamento deve executar apos liberar inFlight", 1, executeCalls)

        tocar(nodeWithDescription("Fechar"), "Fechar")
        assertEquals("Fechar deve navegar apos liberar inFlight", 1, backCalls)
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet blocks synchronous taps while executionState inFlight is true`() {
        semear(listOf(bruno))
        val todos = clientesNoBanco.toList()
        val exec = OperationalExecutionState()
        var executeCalls = 0
        var fechou = 0
        var aberta by mutableStateOf(true)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                if (aberta) {
                    ClienteEditarSheet(
                        cliente = bruno,
                        clientes = todos,
                        nomeNoWhatsApp = null,
                        conversasDoCliente = emptyList(),
                        remocao = PodeRemover.Pode,
                        zone = zone,
                        db = db,
                        acoes = acoes,
                        host = ScreenHost(
                            busy = false,
                            execute = { executeCalls++ },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                        onFechar = {
                            fechou++
                            aberta = false
                        },
                        onUsarCliente = {},
                    )
                }
            }
        }

        repeat(4) { settle() }
        assertEquals(1, showingDialogsCount())

        exec.inFlight.set(true)
        assertFalse(exec.busy)

        digitar(ClientesTextos.CAMPO_NOME, "Outro Nome")
        assertEquals("onValueChange deve ignorar durante inFlight", "Bruno Lima", valorDoCampo(ClientesTextos.CAMPO_NOME))

        clicar(ClientesTextos.SALVAR_CLIENTE)
        assertEquals("Salvar nao pode chamar execute durante inFlight", 0, executeCalls)
        assertEquals(0, fechou)

        clicar(ClientesTextos.CANCELAR)
        assertEquals("Cancelar nao pode fechar folha durante inFlight", 0, fechou)
        assertTrue(aberta)

        clicar(ClientesTextos.REMOVER_CLIENTE)
        assertEquals("Remover nao pode abrir confirmacao durante inFlight", 1, showingDialogsCount())

        exec.inFlight.set(false)
        clicar(ClientesTextos.REMOVER_CLIENTE)
        assertEquals(2, showingDialogsCount())

        exec.inFlight.set(true)
        clicar(ClientesTextos.REMOVER_CONFIRMAR)
        assertEquals("Confirmar remocao nao pode executar durante inFlight", 0, executeCalls)
        assertEquals(2, showingDialogsCount())

        clicar(ClientesTextos.CANCELAR)
        assertEquals("Cancelar confirmacao nao pode fechar durante inFlight", 2, showingDialogsCount())

        exec.inFlight.set(false)
        clicar(ClientesTextos.CANCELAR)
        assertEquals(1, showingDialogsCount())

        clicar(ClientesTextos.CANCELAR)
        esperar("Cancelar deve fechar edicao apos liberar inFlight") { fechou == 1 && !aberta }
    }

    @Test(timeout = 30_000)
    fun `ClienteDetalheSheet blocks synchronous taps while executionState inFlight is true`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        val detalhe = detalheDe("Bruno Lima")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        val exec = OperationalExecutionState()
        var editou = 0
        var executeCalls = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ClienteDetalheSheet(
                    detalhe = detalhe,
                    candidatos = candidatos,
                    acoes = acoes,
                    bindings = bindings,
                    host = ScreenHost(
                        busy = false,
                        execute = { executeCalls++ },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    onFechar = {},
                    onEditar = { editou++ },
                    onBloqueou = { _, _ -> },
                )
            }
        }

        repeat(4) { settle() }
        assertEquals(1, showingDialogsCount())

        exec.inFlight.set(true)
        assertFalse(exec.busy)

        clicar(ClientesTextos.BOTAO_EDITAR)
        assertEquals("Editar nao pode disparar durante inFlight", 0, editou)

        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        assertEquals("Bloquear nao pode abrir confirmacao durante inFlight", 1, showingDialogsCount())

        exec.inFlight.set(false)
        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        assertEquals(2, showingDialogsCount())

        exec.inFlight.set(true)
        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        assertEquals("Confirmar bloqueio nao pode executar durante inFlight", 0, executeCalls)
        assertEquals(2, showingDialogsCount())

        clicar(ClientesTextos.CANCELAR)
        assertEquals("Cancelar confirmacao nao pode fechar durante inFlight", 2, showingDialogsCount())

        exec.inFlight.set(false)
        clicar(ClientesTextos.CANCELAR)
        assertEquals(1, showingDialogsCount())

        clicar(ClientesTextos.BOTAO_EDITAR)
        assertEquals("Editar deve disparar apos liberar inFlight", 1, editou)
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen and InstalacaoItemScreen block synchronous taps while executionState inFlight is true`() {
        val exec = OperationalExecutionState()
        var backCalls = 0
        val opened = mutableListOf<InstallItem>()
        val navigated = mutableListOf<Destination>()
        var showItem by mutableStateOf(false)
        val copia = CopiaActions(
            restoreUri = null,
            onExport = {},
            onPickBackup = {},
            onRestoreDismiss = {},
            onRestoreConfirm = {},
            onEraseConfirmed = {},
        )

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                val host = ScreenHost(
                    busy = false,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                )
                if (showItem) {
                    InstalacaoItemScreen(
                        item = InstallItem.COPIA,
                        db = db,
                        data = appData(),
                        host = host,
                        copia = copia,
                        onBack = { backCalls++ },
                        onboardingNavigate = {},
                        onOpenBarbearia = {},
                        onboardingFinish = {},
                    )
                } else {
                    InstalacaoScreen(
                        db = db,
                        data = appData(),
                        host = host,
                        onBack = { backCalls++ },
                        onOpen = { opened += it },
                    )
                }
            }
        }

        repeat(4) { settle() }
        exec.inFlight.set(true)
        assertFalse(exec.busy)

        tocar(nodeWithDescription("Voltar"), "Voltar")
        clicar(InstallItem.AJUDA.label)
        clicar(InstallItem.MENSAGENS.label)
        clicar("Abrir Clientes")
        assertEquals(0, backCalls)
        assertTrue(opened.isEmpty())
        assertTrue(navigated.isEmpty())

        exec.inFlight.set(false)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        clicar(InstallItem.AJUDA.label)
        clicar(InstallItem.MENSAGENS.label)
        clicar("Abrir Clientes")
        assertEquals(1, backCalls)
        assertEquals(listOf(InstallItem.AJUDA, InstallItem.MENSAGENS), opened)
        assertEquals(listOf<Destination>(Destination.Tab(MainTab.CLIENTES)), navigated)

        backCalls = 0
        showItem = true
        Snapshot.sendApplyNotifications()
        settle()

        exec.inFlight.set(true)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals("InstalacaoItemScreen nao pode voltar durante inFlight", 0, backCalls)

        exec.inFlight.set(false)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals("InstalacaoItemScreen deve voltar apos liberar inFlight", 1, backCalls)
    }

    @Test(timeout = 30_000)
    fun `ClientesTela blocks synchronous taps and reenables Desfazer while executionState inFlight is true`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        val sessaoBruno = ConversationSessionEntity(
            conversationId = conversaBruno.conversationId,
            clientId = bruno.id,
            step = "HUMAN",
            service = null,
            professional = null,
            date = null,
            time = null,
            paused = true,
            updatedAt = at("08:58"),
            bookingKey = "k-b1",
        )
        semear(listOf(bruno), listOf(conversaBruno), listOf(sessaoBruno))
        val exec = OperationalExecutionState()
        val navigated = mutableListOf<Destination>()
        var executeCalls = 0

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                ClientesTela(
                    db = db,
                    data = appData(clients = clientesNoBanco.toList(), sessions = sessoesNoBanco.toList()),
                    host = ScreenHost(
                        busy = false,
                        execute = { bloco ->
                            executeCalls++
                            exec.inFlight.set(true)
                            exec.onBusyChange(true)
                            hostAgora().execute {
                                try {
                                    val result = bloco()
                                    exec.markCommitted()
                                    result
                                } finally {
                                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                                        exec.inFlight.set(false)
                                        exec.onBusyChange(false)
                                    }
                                }
                            }
                        },
                        navigate = { navigated += it },
                        onOpenAppointment = {},
                    ),
                    robot = robotLigado(),
                    esperarAviso = { CompletableDeferred<Unit>().await() },
                )
            }
        }

        repeat(4) { settle() }
        exec.inFlight.set(true)
        assertFalse(exec.busy)

        clicar("Instalação")
        assertTrue("onOpenInstalacao deve ignorar durante inFlight", navigated.isEmpty())

        tocar(nodeWithDescription("${ClientesTextos.BOTAO_DEVOLVER}: Bruno Lima"), "Devolver")
        assertEquals("onReturn deve ignorar durante inFlight", 0, executeCalls)

        clicarLinha("Bruno Lima")
        assertEquals("ClienteLinha nao pode abrir detalhe durante inFlight", 0, showingDialogsCount())

        clicar(ClientesTextos.BOTAO_NOVO_CLIENTE)
        assertEquals("Novo cliente nao pode abrir edicao durante inFlight", 0, showingDialogsCount())

        exec.inFlight.set(false)
        clicar("Instalação")
        assertEquals(listOf<Destination>(Destination.Instalacao), navigated)

        clicarLinha("Bruno Lima")
        assertEquals(1, showingDialogsCount())
        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        assertEquals(2, showingDialogsCount())
        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        esperar("esperava faixa Desfazer apos bloquear Bruno") {
            showingDialogsCount() == 0 &&
                nodeWithTextOrNull(ClientesTextos.DESFAZER) != null &&
                !exec.inFlight.get() &&
                !exec.busy
        }

        executeCalls = 0
        exec.inFlight.set(true)
        clicar(ClientesTextos.DESFAZER)
        assertEquals("Desfazer nao pode executar durante inFlight", 0, executeCalls)

        // Sem reabilitarDesfazer++, o clique anterior deixaria usado=true e travaria o botao.
        exec.inFlight.set(false)
        settle()
        clicar(ClientesTextos.DESFAZER)
        assertEquals("Desfazer deve voltar a funcionar apos inFlight limpar", 1, executeCalls)
        esperar("esperava desbloqueio concluir no banco") {
            binding(conversaBruno.conversationId)?.blocked == false &&
                !exec.inFlight.get() &&
                !exec.busy
        }
    }
}
