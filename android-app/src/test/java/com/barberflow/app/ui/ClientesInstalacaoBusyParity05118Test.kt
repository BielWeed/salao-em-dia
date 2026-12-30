package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.CLIENT_DELETED_ERROR_MESSAGE
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.InstalacaoItemScreen
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Regressoes de paridade de `executionState.busy` e `inFlight` (lote `05118k-clientes-busy`):
 * - `ClientesScreen`: `erroPendenteAoFechar` nao e descartado com `executionState.busy` ou
 *   `inFlight`, e `RoboGeralCard` / `FabOuAvisoDesfazer` acompanham `executionState.busy`.
 * - `ClienteEditarSheet`: `salvandoSemMudanca` nao fecha com `executionState.busy` ou `inFlight`,
 *   e `readOnly`/`enabled` acompanham apenas `host.busy || executionState.busy`.
 * - `ClienteDetalheSheet`: `acoesBloqueadas`/`devolverBloqueado` acompanham `executionState.busy`
 *   (sem vazar `inFlight` na composicao) e `LaunchedEffect` pos-acao aguarda `busy`/`inFlight`.
 * - `InstalacaoScreen` e `InstalacaoItemScreen`: `RobotToggleRow` e `CopiaPanel` acompanham
 *   `executionState.busy`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class ClientesInstalacaoBusyParity05118Test : ClientesSheetHarness() {

    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private var robotKeysDir: File? = null
    private var localScope: CoroutineScope? = null

    @After
    fun limparAmbiente() {
        localScope?.cancel()
        localScope = null
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Destroi a Activity antes de ClientesSheetHarness.fechaBanco() fechar o Room em memoria.
        fechaHarness()
        ActivationRuntime.resetForTest()
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "",
        )
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
        robotKeysDir?.deleteRecursively()
        robotKeysDir = null
    }

    private fun appData(
        clients: List<ClientEntity> = emptyList(),
        sessions: List<ConversationSessionEntity> = emptyList(),
    ): AppData = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = clients,
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = conversasNoBanco.toList(),
        botSettings = null,
        zone = zone,
        clientsLoaded = true,
        appointmentsLoaded = true,
        messagingBindingsLoaded = true,
        conversations = sessions,
        conversationsLoaded = true,
    )

    private fun robotLigado(): RobotStatus = RobotStatus(
        licensed = true,
        notificationPermission = true,
        listenerConnected = true,
        operationalConsent = true,
        paused = false,
    )

    private fun prepareHealthyRobot(context: Context) {
        val settings = MessagingSettings(context)
        settings.clearLocalData()
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
            "0123456789abcdef",
        )
        val keysDir = File(context.cacheDir, "busy-05118k-${System.nanoTime()}").apply { mkdirs() }
        robotKeysDir = keysDir
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(
                store = object : ActivationStore {
                    override fun read(): String? = token
                    override fun write(value: String) = Unit
                    override fun clear() = Unit
                },
                verifier = keys.verifier,
                deviceId = { deviceId },
            ),
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = true
            }
        }
        shadowOf(context.packageManager).installPackage(info)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == label }
                }
        } ?: error("campo '$label' nao encontrado; textos=${texts()}")

    private fun findRobotToggleRowSwitchOrNull(): SemanticsNode? =
        allNodes().firstOrNull { node ->
            node.role() == Role.Switch &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == "Robô ligado" }
                }
        }

    private fun scrollToNode(find: () -> SemanticsNode?): SemanticsNode {
        for (i in 0 until 25) {
            val found = find()
            val root = roots().first()
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f &&
                    bounds.top >= 0f &&
                    bounds.bottom <= root.boundsInRoot.bottom + 1f
                ) {
                    return found
                }
            }
            val scrollable = root.walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: return found ?: error("no nao encontrado sem scroll; textos=${texts()}")
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val delta = if (found != null && found.boundsInRoot.top < 0f) {
                -minOf(240f, axis.value())
            } else {
                minOf(240f, axis.maxValue() - axis.value())
            }
            if (delta == 0f) return found ?: error("no nao encontrado; textos=${texts()}")
            if (scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, delta) != true) {
                return found ?: error("scroll falhou; textos=${texts()}")
            }
            repeat(2) { settle() }
        }
        return find() ?: error("no nao encontrado apos scroll; textos=${texts()}")
    }

    @Test(timeout = 30_000)
    fun `ClientesTela holds erroPendenteAoFechar while executionState busy and delivers later`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { localScope = it }
        val exec = OperationalExecutionState()
        val errosEntregues = CopyOnWriteArrayList<String>()
        semear(listOf(bruno))
        var dataState by mutableStateOf(appData(clients = listOf(bruno)))

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                ClientesTela(
                    db = db,
                    data = dataState,
                    host = ScreenHost(
                        busy = false,
                        execute = { bloco ->
                            if (!exec.inFlight.compareAndSet(false, true)) return@ScreenHost
                            scope.launch {
                                try {
                                    bloco()
                                } catch (notice: FeedbackNotice) {
                                    errosEntregues += notice.message.orEmpty()
                                } finally {
                                    exec.inFlight.set(false)
                                }
                            }
                        },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    robot = robotLigado(),
                    esperarAviso = { CompletableDeferred<Unit>().await() },
                )
            }
        }

        clicarLinha("Bruno Lima")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO)

        runBlocking { db.clientesDao().deleteClient(bruno.id) }
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("erro de cliente apagado apareceu na folha") {
            texts().contains(CLIENT_DELETED_ERROR_MESSAGE) && !exec.inFlight.get()
        }

        exec.onBusyChange(true)
        dataState = dataState.copy(clients = emptyList())
        Snapshot.sendApplyNotifications()
        settle()

        esperar("folha fechou ao sumir cliente") {
            nodeWithTextOrNull(ClientesTextos.SALVAR_CLIENTE) == null
        }
        repeat(3) {
            Thread.sleep(20)
            settle()
        }
        assertTrue(
            "erroPendenteAoFechar nao pode disparar com exec.busy=true; veio=$errosEntregues",
            errosEntregues.isEmpty(),
        )

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        esperar("erroPendenteAoFechar deve ser entregue ao liberar exec.busy") {
            errosEntregues.contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        assertEquals(listOf(CLIENT_DELETED_ERROR_MESSAGE), errosEntregues.toList())
    }

    @Test(timeout = 30_000)
    fun `ClientesTela keeps erroPendenteAoFechar while inFlight without losing it`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { localScope = it }
        val exec = OperationalExecutionState()
        val errosEntregues = CopyOnWriteArrayList<String>()
        semear(listOf(bruno))
        var dataState by mutableStateOf(appData(clients = listOf(bruno)))

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                ClientesTela(
                    db = db,
                    data = dataState,
                    host = ScreenHost(
                        busy = false,
                        execute = { bloco ->
                            if (!exec.inFlight.compareAndSet(false, true)) return@ScreenHost
                            scope.launch {
                                try {
                                    bloco()
                                } catch (notice: FeedbackNotice) {
                                    errosEntregues += notice.message.orEmpty()
                                } finally {
                                    exec.inFlight.set(false)
                                }
                            }
                        },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    robot = robotLigado(),
                    esperarAviso = { CompletableDeferred<Unit>().await() },
                )
            }
        }

        clicarLinha("Bruno Lima")
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO)

        runBlocking { db.clientesDao().deleteClient(bruno.id) }
        clicar(ClientesTextos.SALVAR_CLIENTE)
        esperar("erro de cliente apagado apareceu na folha") {
            texts().contains(CLIENT_DELETED_ERROR_MESSAGE) && !exec.inFlight.get()
        }

        // Janela de 1 quadro: apenas inFlight=true com host.busy=false e exec.busy=false.
        exec.inFlight.set(true)
        dataState = dataState.copy(clients = emptyList())
        Snapshot.sendApplyNotifications()
        settle()

        esperar("folha fechou ao sumir cliente") {
            nodeWithTextOrNull(ClientesTextos.SALVAR_CLIENTE) == null
        }
        repeat(3) {
            Thread.sleep(20)
            settle()
        }
        assertTrue(
            "erroPendenteAoFechar nao pode colidir com inFlight=true; veio=$errosEntregues",
            errosEntregues.isEmpty(),
        )

        // Simula o ciclo real de operationalExecute concluindo a operacao em voo.
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        exec.inFlight.set(false)
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        esperar("erroPendenteAoFechar deve sobreviver a inFlight=true e ser entregue") {
            errosEntregues.contains(CLIENT_DELETED_ERROR_MESSAGE)
        }
        assertEquals(listOf(CLIENT_DELETED_ERROR_MESSAGE), errosEntregues.toList())
    }

    @Test(timeout = 30_000)
    fun `ClientesTela disables RoboGeralCard and FabOuAvisoDesfazer while executionState busy`() {
        val conversaBruno = conversa(
            "b1",
            "Bruno Lima",
            bruno,
            paused = true,
            pausedAt = at("08:58"),
        )
        semear(listOf(bruno), listOf(conversaBruno))
        val exec = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                ClientesTela(
                    db = db,
                    data = appData(clients = listOf(bruno)),
                    host = ScreenHost(
                        busy = false,
                        // Como no app, avisa que está gravando. Sem isso a ficha confere o banco no meio da gravação e às
                        // vezes se fecha antes de acender a faixa Desfazer (era a falha intermitente deste teste).
                        execute = { bloco ->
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
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    robot = robotLigado(),
                    esperarAviso = { CompletableDeferred<Unit>().await() },
                )
            }
        }

        assertTrue(
            "chave do RoboGeralCard deve iniciar habilitada",
            nodeWithDescription(ClientesTextos.DESCRICAO_CHAVE).isEnabled(),
        )

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(
            "chave do RoboGeralCard deve desabilitar com exec.busy=true",
            nodeWithDescription(ClientesTextos.DESCRICAO_CHAVE).isEnabled(),
        )

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(nodeWithDescription(ClientesTextos.DESCRICAO_CHAVE).isEnabled())

        clicarLinha("Bruno Lima")
        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        clicar(ClientesTextos.BOTAO_BLOQUEAR)
        // Duas esperas: quando falhar de novo, a mensagem diz se faltou gravar no banco ou desenhar a faixa.
        esperar("bloqueio gravado no banco") { binding(conversaBruno.conversationId)?.blocked == true }
        esperar("faixa Desfazer apareceu") { nodeWithTextOrNull(ClientesTextos.DESFAZER) != null }
        esperar("gravação do bloqueio terminou") { !exec.inFlight.get() && !exec.busy }

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        val desfazerBusy = clickableWithText(ClientesTextos.DESFAZER)
        assertFalse(
            "Desfazer deve desabilitar com exec.busy=true",
            desfazerBusy.isEnabled(),
        )
        invokeOnClickDirectly(desfazerBusy)
        assertTrue(binding(conversaBruno.conversationId)!!.blocked)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText(ClientesTextos.DESFAZER).isEnabled())
        clicar(ClientesTextos.DESFAZER)
        esperar("Desfazer deve desbloquear apos liberar exec.busy") {
            binding(conversaBruno.conversationId)?.blocked == false
        }
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet keeps salvandoSemMudanca open and applies readOnly enabled on busy`() {
        semear(listOf(bruno))
        val todos = clientesNoBanco.toList()
        val exec = OperationalExecutionState()
        var aberta by mutableStateOf(true)
        var fechou = 0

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
                            execute = { exec.onBusyChange(true) },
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
        clicar(ClientesTextos.SALVAR_CLIENTE)
        assertTrue("exec.busy deve estar true", exec.busy)
        repeat(3) { settle() }

        assertEquals("salvandoSemMudanca nao pode fechar com exec.busy=true", 0, fechou)
        assertTrue(aberta)

        val campoNome = findEditableField(ClientesTextos.CAMPO_NOME)
        val campoTelefone = findEditableField(ClientesTextos.CAMPO_TELEFONE)
        assertFalse(campoNome.config.contains(SemanticsProperties.Disabled))
        assertFalse(campoTelefone.config.contains(SemanticsProperties.Disabled))
        assertFalse(
            "campo Nome deve estar readOnly com exec.busy=true",
            campoNome.config.contains(SemanticsActions.SetText),
        )
        assertFalse(
            "campo Telefone deve estar readOnly com exec.busy=true",
            campoTelefone.config.contains(SemanticsActions.SetText),
        )
        assertFalse(clickableWithText(ClientesTextos.SALVAR_CLIENTE).isEnabled())
        assertFalse(clickableWithText(ClientesTextos.REMOVER_CLIENTE).isEnabled())
        assertFalse(clickableWithText(ClientesTextos.CANCELAR).isEnabled())

        exec.markCommitted()
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        esperar("salvandoSemMudanca deve fechar apos liberar exec.busy") {
            fechou == 1 && !aberta
        }
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet keeps salvandoSemMudanca open during inFlight without leaking UI`() {
        semear(listOf(bruno))
        val todos = clientesNoBanco.toList()
        val exec = OperationalExecutionState()
        var aberta by mutableStateOf(true)
        var fechou = 0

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
                            execute = { exec.inFlight.set(true) },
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
        clicar(ClientesTextos.SALVAR_CLIENTE)
        assertTrue(exec.inFlight.get())
        assertFalse(exec.busy)
        repeat(3) { settle() }

        assertEquals("salvandoSemMudanca nao pode fechar com inFlight=true", 0, fechou)
        assertTrue(aberta)
        // Composicao nao pode ler inFlight: campos e botoes seguem habilitados ate exec.busy subir.
        assertTrue(
            findEditableField(ClientesTextos.CAMPO_NOME).config.contains(SemanticsActions.SetText),
        )
        assertTrue(clickableWithText(ClientesTextos.SALVAR_CLIENTE).isEnabled())

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        exec.inFlight.set(false)
        exec.markCommitted()
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        esperar("salvandoSemMudanca deve fechar apos liberar inFlight e exec.busy") {
            fechou == 1 && !aberta
        }
    }

    @Test(timeout = 30_000)
    fun `ClienteDetalheSheet gates acoesBloqueadas devolverBloqueado and post-action close`() {
        val conversaBruno = conversa(
            "b1",
            "Bruno Lima",
            bruno,
            paused = true,
            pausedAt = at("08:58"),
        )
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
        var detalheAtual by mutableStateOf(detalheDe("Bruno Lima"))
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        val exec = OperationalExecutionState()
        var editou = 0
        var fechou = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ClienteDetalheSheet(
                    detalhe = detalheAtual,
                    candidatos = candidatos,
                    acoes = acoes,
                    bindings = bindings,
                    host = ScreenHost(
                        busy = false,
                        execute = { exec.onBusyChange(true) },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    onFechar = { fechou++ },
                    onEditar = { editou++ },
                    onBloqueou = { _, _ -> },
                )
            }
        }

        repeat(4) { settle() }
        assertTrue(clickableWithText(ClientesTextos.BOTAO_EDITAR).isEnabled())
        assertTrue(clickableWithText(ClientesTextos.BOTAO_DEVOLVER).isEnabled())
        assertTrue(clickableWithText(ClientesTextos.BOTAO_BLOQUEAR).isEnabled())
        assertTrue(nodeWithDescription("Corrigir conversa Bruno Lima").isEnabled())

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(clickableWithText(ClientesTextos.BOTAO_EDITAR).isEnabled())
        assertFalse(clickableWithText(ClientesTextos.BOTAO_DEVOLVER).isEnabled())
        assertFalse(clickableWithText(ClientesTextos.BOTAO_BLOQUEAR).isEnabled())
        assertFalse(nodeWithDescription("Corrigir conversa Bruno Lima").isEnabled())

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        // inFlight nao pode vazar para composicao, mas ainda bloqueia o callback vivo.
        exec.inFlight.set(true)
        assertTrue(clickableWithText(ClientesTextos.BOTAO_EDITAR).isEnabled())
        invokeOnClickDirectly(clickableWithText(ClientesTextos.BOTAO_EDITAR))
        assertEquals(0, editou)

        exec.inFlight.set(false)
        clicar(ClientesTextos.BOTAO_DEVOLVER)
        assertTrue(exec.busy)

        // Mesmo que o Flow ja remova devolverConversaId, a folha aguarda exec.busy cair.
        detalheAtual = detalheAtual.copy(devolverConversaId = null)
        Snapshot.sendApplyNotifications()
        settle()
        assertEquals("pos-acao nao pode fechar com exec.busy=true", 0, fechou)

        // Com apenas inFlight=true tambem nao pode fechar ate o ciclo encerrar.
        exec.inFlight.set(true)
        exec.markCommitted()
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertEquals("pos-acao nao pode fechar com inFlight=true", 0, fechou)

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        exec.inFlight.set(false)
        exec.markCommitted()
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        esperar("pos-acao deve fechar apos liberar exec.busy e inFlight") { fechou == 1 }
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen disables RobotToggleRow and controls when executionState busy is true`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prepareHealthyRobot(context)
        val exec = OperationalExecutionState()
        var executeCalls = 0
        var backCalls = 0

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                InstalacaoScreen(
                    db = db,
                    data = appData(),
                    host = ScreenHost(
                        busy = false,
                        execute = { executeCalls++ },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    onBack = { backCalls++ },
                    onOpen = {},
                )
            }
        }

        esperar("RobotToggleRow habilitada com robo saudavel") {
            findRobotToggleRowSwitchOrNull()?.isEnabled() == true
        }

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(nodeWithDescription("Voltar").isEnabled())
        assertFalse(clickableWithText(InstallItem.AJUDA.label).isEnabled())
        val switchBusy = scrollToNode(::findRobotToggleRowSwitchOrNull)
        assertFalse("RobotToggleRow deve desabilitar com exec.busy=true", switchBusy.isEnabled())
        invokeOnClickDirectly(switchBusy)
        assertEquals(0, executeCalls)
        assertEquals(0, backCalls)

        assertFalse(
            scrollToNode {
                allNodes().firstOrNull { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child ->
                            child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                                .any { it.text == InstallItem.COPIA.label }
                        }
                }
            }.isEnabled(),
        )

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(scrollToNode(::findRobotToggleRowSwitchOrNull).isEnabled())
        assertTrue(nodeWithDescription("Voltar").isEnabled())
    }

    @Test(timeout = 30_000)
    fun `InstalacaoItemScreen CopiaPanel disables Fazer copia agora and Voltar on busy`() {
        val exec = OperationalExecutionState()
        var backCalls = 0
        var exportCalls = 0
        val copia = CopiaActions(
            restoreUri = null,
            onExport = { exportCalls++ },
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
                InstalacaoItemScreen(
                    item = InstallItem.COPIA,
                    db = db,
                    data = appData(),
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    copia = copia,
                    onBack = { backCalls++ },
                    onboardingNavigate = {},
                    onOpenBarbearia = {},
                    onboardingFinish = {},
                )
            }
        }

        val botaoExportarIdle = clickableWithText("Fazer cópia agora")
        assertTrue(nodeWithDescription("Voltar").isEnabled())
        assertTrue(botaoExportarIdle.isEnabled())

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val voltarBusy = nodeWithDescription("Voltar")
        val exportarBusy = clickableWithText("Fazer cópia agora")
        assertFalse("Voltar deve desabilitar com exec.busy=true", voltarBusy.isEnabled())
        assertFalse(
            "Fazer copia agora deve desabilitar com exec.busy=true",
            exportarBusy.isEnabled(),
        )
        invokeOnClickDirectly(voltarBusy)
        invokeOnClickDirectly(exportarBusy)
        assertEquals(0, backCalls)
        assertEquals(0, exportCalls)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(nodeWithDescription("Voltar").isEnabled())
        tocar(clickableWithText("Fazer cópia agora"), "Fazer cópia agora")
        assertEquals(1, exportCalls)
    }
}
