package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.acknowledgeUncertainAndWarnings
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.diagnostics.DiagnosticReport
import com.barberflow.app.diagnostics.DiagnosticSafetySnapshot
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.scheduleBlockRange
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.writeDiagnosticJsonToUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Testes de regressão em Robolectric/Compose para rotação, validação de telefone e acessibilidade.
 * Cada método usa [FreshSandboxRunner] porque lê dados do Room e realiza `recreate()`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ScreenDefectsTest : ShellHarness() {

    private class QueryGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class GatedOutboxDb(context: Context) {
        private val activeGate = AtomicReference<QueryGate?>()
        private val allReleases = ConcurrentLinkedQueue<CountDownLatch>()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() == Looper.getMainLooper()) return@QueryCallback
                    val normalized = sql.trimStart()
                    val isOutboxUpdate = normalized.startsWith("UPDATE", ignoreCase = true) &&
                        normalized.contains("outbox", ignoreCase = true)
                    if (!isOutboxUpdate) return@QueryCallback
                    val gate = activeGate.get() ?: return@QueryCallback
                    if (activeGate.compareAndSet(gate, null)) {
                        gate.entered.countDown()
                        gate.release.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
            .also { it.openHelper.writableDatabase }

        fun armOutboxUpdate(): QueryGate = QueryGate().also {
            allReleases.add(it.release)
            activeGate.set(it)
        }

        fun release(gate: QueryGate) {
            activeGate.compareAndSet(gate, null)
            gate.release.countDown()
        }

        fun releaseAll() {
            activeGate.getAndSet(null)?.release?.countDown()
            allReleases.forEach { it.countDown() }
            allReleases.clear()
        }
    }

    private fun closeLocalDb(session: GatedOutboxDb) {
        session.releaseAll()
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ShellTestActivity.database = db
        session.db.close()
    }

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun ShellTestActivity.awaitContentDescription(description: String) {
        fun present() = roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { desc -> desc == description || desc.startsWith("$description, ") }
        }
        var tries = 0
        while (!present() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("esperava descrição '$description' na tela; textos: ${texts(this)}", present())
    }

    private fun ShellTestActivity.awaitEnabledByContentDescription(description: String) {
        var tries = 0
        while (tries++ < 40) {
            val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
                candidate.config.contains(SemanticsActions.OnClick) &&
                    candidate.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
            }
            if (node != null && !node.config.contains(SemanticsProperties.Disabled)) return
            Thread.sleep(25)
            settle()
        }
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == description || desc.startsWith("$description, ") }
                }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.clickPrefix(prefix: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(prefix) }
                }
        } ?: error("nenhum botão começando com '$prefix' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$prefix' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.findVerticalScrollable(): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.verticalScrollValue(): Float =
        findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun ShellTestActivity.awaitVerticalScroll(predicate: (Float) -> Boolean): Float {
        var value = verticalScrollValue()
        var tries = 0
        while (!predicate(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = verticalScrollValue()
        }
        return value
    }

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float) {
        val node = findVerticalScrollable()
        val ok = node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    private fun ShellTestActivity.findTextField(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.setText(label: String, value: String) {
        val node = findTextField(label)
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun ShellTestActivity.editableText(label: String): String =
        findTextField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.assertLabeledSwitch(expectedLabel: String) {
        val switches = roots(this).flatMap { it.walk().toList() }
            .filter { it.config.contains(SemanticsProperties.ToggleableState) }
        assertTrue("esperava ao menos um Switch na tela; textos: ${texts(this)}", switches.isNotEmpty())
        val matching = switches.firstOrNull { node ->
            val role = node.config.getOrNull(SemanticsProperties.Role)
            val nodeTexts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            role == Role.Switch && (
                nodeTexts.any { it.contains(expectedLabel) } ||
                    descriptions.any { it.contains(expectedLabel) }
                )
        }
        assertNotNull(
            "esperava Switch com Role.Switch e rótulo '$expectedLabel'; encontrados: ${
                switches.map {
                    Triple(
                        it.config.getOrNull(SemanticsProperties.Role),
                        it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text },
                        it.config.getOrNull(SemanticsProperties.ContentDescription),
                    )
                }
            }",
            matching,
        )
    }

    @Test
    fun `rotation keeps client edit, service edit, professional detail, client conversation sheet and time picker open`() {
        val chatId = "wa:" + "8".repeat(56) + "12345678"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            db.dao().saveMessagingBinding(MessagingBindingEntity(chatId, "Lucas Zap", "c1", paused = true, lastSeenAt = 500))
        }

        // 1) ClientesScreen: edição de cliente sobrevive à rotação
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        clientes.showsUnmerged("Maria")
        clientes.clickLinha("Maria")
        clientes.click("Editar")
        clientes.shows("Editar cliente", "Salvar cliente")
        val clientesRotated = recreateActivity()
        clientesRotated.shows("Editar cliente", "Salvar cliente")

        // 2) BarbeariaScreen: edição de serviço e detalhe do profissional sobrevivem à rotação
        val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        barbearia.shows("Corte", "Rafael")
        barbearia.click("Corte")
        barbearia.shows("Editar serviço", "Salvar serviço")
        val serviceRotated = recreateActivity()
        serviceRotated.shows("Editar serviço", "Salvar serviço")
        serviceRotated.click("Cancelar")
        serviceRotated.doesNotShow("Editar serviço")

        serviceRotated.click("Rafael")
        serviceRotated.shows("Salvar nome", "Aceita novas reservas")
        val proRotated = recreateActivity()
        proRotated.shows("Salvar nome", "Aceita novas reservas")

        // 3) Folha de uma pessoa em Clientes (era o menu ⋮ da Conversas): aberta, sobrevive à rotação
        val conversas = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        conversas.showsUnmerged("Maria")
        conversas.clickLinha("Maria")
        conversas.shows("Lucas Zap")
        assertTrue(
            roots(conversas).asReversed().flatMap { it.walk().toList() }.any { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Corrigir conversa Lucas Zap")
            },
        )
        val conversasRotated = recreateActivity()
        conversasRotated.shows("Lucas Zap")
        assertTrue(
            roots(conversasRotated).asReversed().flatMap { it.walk().toList() }.any { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Corrigir conversa Lucas Zap")
            },
        )

        // 4) NovoAgendamentoScreen: seletor de horário (encaixe) sobrevive à rotação
        val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        novo.shows("Horários livres de Rafael", "Outro horário")
        novo.click("Outro horário")
        novo.shows("Selecionar", "Cancelar")
        val novoRotated = recreateActivity()
        novoRotated.shows("Selecionar", "Cancelar")
    }

    @Test
    fun `rotation preserves activation code, tone, timeout minutes, example dialog choice and open dialogs`() {
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        val chatId = "wa:" + "9".repeat(56) + "87654321"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", futureStart, futureStart + 1_800_000L, "CONFIRMED"),
            )
            db.dao().insertReminder(
                ReminderEntity("r1", "a1", futureStart - 1_800_000L, "PENDING", "req-rotation-1"),
            )
            db.dao().saveMessagingBinding(MessagingBindingEntity(chatId, "Maria Zap", "c1", paused = true, lastSeenAt = 500))
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(
                    timeoutMinutes = 30,
                    metricsConsent = true,
                    stylePresetId = ConversationStyles.PADRAO,
                ),
            )
        }

        // 1) ActivationPanel: código colado sobrevive à rotação
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        ActivationRuntime.resetForTest()
        try {
            val ativacao = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)))
            ativacao.shows("Código de ativação")
            ativacao.setText("Código de ativação", "BF1-TESTE-ROTACAO")
            val ativacaoRotated = recreateActivity()
            ativacaoRotated.shows("Código de ativação")
            assertEquals("BF1-TESTE-ROTACAO", ativacaoRotated.editableText("Código de ativação"))
        } finally {
            ActivationRuntime.resetForTest()
        }

        // 2) SettingsPanel: tom escolhido, Minutos sem resposta e diálogo confirmRevoke sobrevivem à rotação
        val mensagens = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        mensagens.shows("Jeito de falar", "Formal", "Mais opções")
        mensagens.click("Formal")
        mensagens.click("Mais opções")
        mensagens.shows("Minutos sem resposta")
        mensagens.setText("Minutos sem resposta", "45")
        val mensagensRotated = recreateActivity()
        mensagensRotated.shows("Jeito de falar", "Minutos sem resposta")
        assertTrue("o tom Formal escolhido precisa sobreviver à rotação", mensagensRotated.isSelected("Formal"))
        assertEquals("45", mensagensRotated.editableText("Minutos sem resposta"))

        val consentCheckbox = roots(mensagensRotated).flatMap { it.walk().toList() }
            .first { it.config.contains(SemanticsProperties.ToggleableState) }
        consentCheckbox.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        mensagensRotated.shows("Desativar e apagar contagens?")
        val revokeRotated = recreateActivity()
        revokeRotated.shows("Desativar e apagar contagens?")
        revokeRotated.click("Manter contagens")
        revokeRotated.doesNotShow("Desativar e apagar contagens?")

        // 3) ExemploConversaDialog: escolha de estilo dentro do diálogo sobrevive à rotação
        revokeRotated.click("Ver exemplo")
        revokeRotated.shows("Exemplo de conversa", "Descontraído")
        if (texts(revokeRotated).any { it == "Mostrar tudo" }) {
            revokeRotated.click("Mostrar tudo")
        }
        fun ShellTestActivity.awaitBubbleText(snippet: String) {
            fun descriptions() = roots(this).last().walk()
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                .toList()
            var on = descriptions()
            var tries = 0
            while (on.none { it.contains(snippet) } && tries++ < 200) {
                Thread.sleep(25)
                settle()
                on = descriptions()
            }
            assertTrue("esperava '$snippet' nas descrições dos balões; tem: $on", on.any { it.contains(snippet) })
        }
        revokeRotated.click("Descontraído")
        revokeRotated.awaitBubbleText("Fechou, Carla! Horário reservado, te esperamos!")
        val exampleRotated = recreateActivity()
        exampleRotated.shows("Exemplo de conversa")
        exampleRotated.awaitBubbleText("Fechou, Carla! Horário reservado, te esperamos!")

        // 4) Corrigir › É outro cliente em Clientes (era o diálogo "Trocar cliente" da Conversas): sobrevive à rotação
        val conversas = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        conversas.showsUnmerged("Maria")
        conversas.clickLinha("Maria")
        conversas.shows("Maria Zap")
        val corrigirDialog = roots(conversas).asReversed().flatMap { it.walk().toList() }.first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Corrigir conversa Maria Zap")
        }
        check(corrigirDialog.config[SemanticsActions.OnClick].action!!.invoke()) { "Corrigir recusou o toque" }
        settle()
        conversas.click("É outro cliente")
        conversas.shows("Confirmar")
        val dialogRotated = recreateActivity()
        dialogRotated.shows("Confirmar", "É outro cliente")

        // 5) OperationsHistoryPanel: diálogos de escolher horário e cancelar lembrete sobrevivem à rotação
        val historico = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        historico.shows("Escolher horário", "Cancelar")
        historico.click("Escolher horário")
        historico.shows("Fechar")
        val pickerRotated = recreateActivity()
        pickerRotated.shows("Fechar")
        pickerRotated.click("Fechar")
        pickerRotated.doesNotShow("Fechar")

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ESPERA_MUDANCA_LUGAR_MS))
        settle()
        pickerRotated.click("Cancelar")
        pickerRotated.shows("Cancelar este lembrete?", "Cancelar lembrete")
        val cancelRotated = recreateActivity()
        cancelRotated.shows("Cancelar este lembrete?", "Cancelar lembrete")
    }

    @Test
    fun `client phone validation rejects invalid phones and accepts empty or valid ones in Clientes and NovoAgendamento`() {
        val phoneErrorText = "Informe de 8 a 15 dígitos, sem letras, ou deixe em branco."

        // 1) ClientesScreen
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        // Catálogo vazio: a tela não tem o botão flutuante, o caminho é "Cadastrar à mão".
        clientes.click("Cadastrar à mão")
        clientes.shows("Adicionar cliente")
        clientes.setText("Nome", "João")

        for (invalid in listOf("abc", "1", "---")) {
            clientes.setText("Telefone", invalid)
            clientes.click("Adicionar cliente")
            clientes.shows(phoneErrorText)
            repeat(3) { settle() }
            assertTrue("telefone inválido '$invalid' não pode salvar cliente", runBlocking { db.dao().clients().first() }.isEmpty())
        }

        // Vazio continua permitido
        clientes.setText("Telefone", "")
        clientes.click("Adicionar cliente")
        clientes.shows("Cliente salvo.")
        val savedEmpty = awaitDb({ db.dao().clients().first() }, { it.size == 1 })
        assertEquals("João", savedEmpty.single().name)
        assertEquals("", savedEmpty.single().phone)

        // 2) Cadastro rápido em NovoAgendamentoScreen
        val novo = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        novo.shows("Cadastrar novo cliente")
        novo.click("Cadastrar novo cliente")
        novo.shows("Salvar cliente")
        novo.setText("Nome do cliente", "Pedro")
        novo.setText("Telefone", "123a")
        novo.click("Salvar cliente")
        novo.shows(phoneErrorText)
        repeat(3) { settle() }
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)

        novo.setText("Telefone", "(34) 99123-4567")
        novo.click("Salvar cliente")
        novo.shows("Cliente salvo.")
        val allClients = awaitDb({ db.dao().clients().first() }, { it.size == 2 })
        val pedro = allClients.first { it.name == "Pedro" }
        assertEquals("(34) 99123-4567", pedro.phone)
    }

    @Test
    fun `accessibility enforces 48dp touch height on Dia Semana selector and TalkBack labels on the switches`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
        }

        // 1) Agenda: seletor Dia/Semana >= 48 dp de área tocável
        val agenda = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        agenda.shows("Dia", "Semana")
        val density = agenda.resources.displayMetrics.density
        for (label in listOf("Dia", "Semana")) {
            val tabNode = roots(agenda).flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Role) == Role.Tab &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            } ?: error("aba '$label' não encontrada na Agenda")
            val heightDp = tabNode.boundsInRoot.height / density
            assertTrue("seletor '$label' precisa de pelo menos 48 dp de altura; veio ${heightDp}dp", heightDp >= 48f)
        }

        // 2) A chave do robô em Clientes (era a da Conversas) tem rótulo TalkBack e Role.Switch: RoboGeralCardTest
        //    (`on shows robo ligado atendendo 5 agora with switch on`) confere os dois; aqui ela não aparece em toda leitura de estado.

        // 3) Instalação: Switch "Robô ligado" com rótulo TalkBack e Role.Switch
        val instalacao = relaunch(AppNavigationState().navigate(Destination.Instalacao))
        instalacao.shows("Robô ligado")
        instalacao.assertLabeledSwitch("Robô ligado")

        // 4) Barbearia: Switch "Serviço ativo" (edição de serviço) e "Aceita novas reservas" (detalhe do profissional)
        val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        barbearia.shows("Corte", "Rafael")
        barbearia.click("Corte")
        barbearia.shows("Serviço ativo")
        barbearia.assertLabeledSwitch("Serviço ativo")
        barbearia.click("Cancelar")
        barbearia.doesNotShow("Editar serviço")

        barbearia.click("Rafael")
        barbearia.shows("Aceita novas reservas")
        barbearia.assertLabeledSwitch("Aceita novas reservas")
    }

    @Test
    fun `agenda refreshes clock on resume and removes elapsed free slots`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 12 * 60))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            // Às 09:00:00 o minuto corrente já começou (cutoffMs avança para 09:01, igual a FreeSlots).
            activity.shows("09:01")
            activity.awaitContentDescription("09:01, livre até 12:00, agendar")

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(monday, LocalTime.of(12, 30, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.shows("Nenhum agendamento neste dia.")
            assertTrue(
                "não esperava descrição 'livre até 12:00' após encerrar expediente",
                roots(activity).flatMap { it.walk().toList() }
                    .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                    .none { it.contains("livre até 12:00") },
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `agenda syncs initial date to saved non-Brasilia timezone near midnight`() {
        // 2031-02-03T02:30:00Z é segunda 00:30 em America/Noronha (UTC-2), mas ainda domingo 23:30 em Brasília (UTC-3).
        val noronhaInstant = Instant.parse("2031-02-03T02:30:00Z").toEpochMilli()
        agendaNowEpochMs = { noronhaInstant }
        try {
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Noronha"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 12 * 60))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.awaitContentDescription("09:00, livre até 12:00, agendar")
            activity.doesNotShow("Ir para hoje")

            var mondaySelected = false
            var tries = 0
            while (!mondaySelected && tries++ < 40) {
                mondaySelected = roots(activity).flatMap { it.walk().toList() }.any { node ->
                    node.config.getOrNull(SemanticsProperties.Selected) == true &&
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                            .any { it == "Seg, dia 3" || it.startsWith("Seg, dia 3, ") }
                }
                if (!mondaySelected) {
                    Thread.sleep(25)
                    settle()
                }
            }
            assertTrue("o chip 'Seg, dia 3' deveria estar selecionado no fuso America/Noronha", mondaySelected)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `clientes refreshes clock on resume and updates relative appointment status`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2031, 2, 3)
        var fakeNow = LocalDateTime.of(day.minusDays(1), LocalTime.of(23, 55, 0)).atZone(zone).toInstant().toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        try {
            val start = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            activity.showsUnmerged("Maria", "Amanhã, 12:00")

            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(day, LocalTime.of(0, 5, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.showsUnmerged("Hoje, 12:00")
            activity.doesNotShowUnmerged("Amanhã, 12:00")
        } finally {
            clientesNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `block date follows saved non-Brasilia timezone near midnight`() {
        // 2031-02-03T02:30:00Z e segunda 00:30 em America/Noronha, mas ainda domingo 02/02 23:30 em Brasilia.
        val noronhaInstant = Instant.parse("2031-02-03T02:30:00Z").toEpochMilli()
        agendaNowEpochMs = { noronhaInstant }
        try {
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Noronha"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            }
            val barbearia = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            barbearia.shows("Rafael")
            barbearia.click("Rafael")
            barbearia.click("Folgas e bloqueios")
            barbearia.shows("Data: 03/02/2031")
            barbearia.doesNotShow("Data: 02/02/2031")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotation keeps TeamSchedulePanel time picker, date picker and removal confirmation open`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        }
        val barbearia = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        barbearia.shows("Rafael")
        barbearia.click("Rafael")
        barbearia.shows("Horários de atendimento", "Abertura", "09:00")

        // 1) ScheduleTime: seletor de horário sobrevive à rotação
        barbearia.click("Abertura")
        barbearia.shows("Selecionar", "Cancelar")
        val timeRotated = recreateActivity()
        timeRotated.shows("Selecionar", "Cancelar")
        timeRotated.click("Cancelar")
        timeRotated.doesNotShow("Selecionar")

        // 2) ScheduleRemove: confirmação de remoção sobrevive à rotação
        timeRotated.shows("Segunda-feira", "09:00–18:00")
        timeRotated.awaitEnabledByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        timeRotated.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        timeRotated.shows("Confirmar remoção", "Remover este horário? Os agendamentos existentes serão mantidos.")
        val removeRotated = recreateActivity()
        removeRotated.shows("Confirmar remoção", "Remover este horário? Os agendamentos existentes serão mantidos.")
        removeRotated.click("Cancelar")
        removeRotated.doesNotShow("Confirmar remoção")

        // 3) dateDialog: seletor de data de folga/bloqueio sobrevive à rotação
        removeRotated.click("Folgas e bloqueios")
        removeRotated.shows("Data:")
        removeRotated.clickPrefix("Data: ")
        removeRotated.shows("Selecione a data", "Selecionar", "Cancelar")
        val dateRotated = recreateActivity()
        dateRotated.shows("Selecione a data", "Selecionar", "Cancelar")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h640dp")
    @Test
    fun `opening Barbearia section from Ajuda clears open professional detail and scrolls to section on repeated visits`() {
        runBlocking {
            for (index in 1..14) {
                db.dao().saveService(ServiceEntity("s$index", "Serviço $index", 30, 3_500L))
            }
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviço 1", "Rafael")
        activity.click("Rafael")
        activity.shows("Salvar nome", "Aceita novas reservas")

        // Sai para Hoje -> Instalação -> Ajuda -> "Equipe e horários" ("Cadastrar equipe")
        activity.click("Hoje")
        activity.shows("PREVISTO NO DIA")
        activity.click("Instalação")
        activity.shows("Ajuda")
        activity.click("Ajuda")
        activity.shows("Vamos preparar seu salão", "Cadastrar equipe")
        activity.click("Cadastrar equipe")

        activity.shows("Salão", "Serviços", "Equipe", "Rafael")
        activity.doesNotShow("Salvar nome", "Aceita novas reservas")
        val firstEquipeScroll = activity.awaitVerticalScroll { it > 0f }
        assertTrue(
            "1ª ida a Equipe pela Ajuda deve rolar até a seção Equipe; scroll=$firstEquipeScroll",
            firstEquipeScroll > 0f,
        )

        // Volta ao topo, abre Rafael novamente e repete a ida pela Ajuda -> deve limpar Rafael e rolar de novo até Equipe.
        activity.scrollVerticallyBy(-100_000f)
        val backAtTop = activity.awaitVerticalScroll { it == 0f }
        assertEquals("scroll deveria voltar ao topo antes da 2ª ida", 0f, backAtTop, 0.01f)
        activity.click("Rafael")
        activity.shows("Salvar nome")

        activity.click("Hoje")
        activity.click("Instalação")
        activity.click("Ajuda")
        activity.shows("Cadastrar equipe")
        activity.click("Cadastrar equipe")

        activity.shows("Salão", "Equipe", "Rafael")
        activity.doesNotShow("Salvar nome", "Aceita novas reservas")
        val secondEquipeScroll = activity.awaitVerticalScroll { it > 0f }
        assertTrue(
            "2ª ida a Equipe pela Ajuda deve voltar a rolar até a seção Equipe; scroll=$secondEquipeScroll",
            secondEquipeScroll > 0f,
        )

        // Abre Rafael e volta pela Ajuda clicando em "Serviços" -> deve limpar Rafael e voltar ao topo.
        activity.click("Rafael")
        activity.shows("Salvar nome")
        activity.click("Hoje")
        activity.click("Instalação")
        activity.click("Ajuda")
        activity.shows("Vamos preparar seu salão")
        activity.awaitContentDescription("Serviços, feito")
        activity.clickByContentDescription("Serviços, feito")

        activity.shows("Salão", "Serviço 1")
        activity.doesNotShow("Salvar nome", "Aceita novas reservas")
        val servicosScroll = activity.awaitVerticalScroll { it == 0f }
        assertEquals("ida a Serviços pela Ajuda deve abrir no topo", 0f, servicosScroll, 0.01f)
    }

    @Config(sdk = [34], qualifiers = "w360dp-h400dp")
    @Test
    fun `navigating between Instalacao items starts the next item at the top`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.AJUDA)))
        activity.shows("Vamos preparar seu salão")
        activity.awaitContentDescription("Ligar o robô no WhatsApp, pendente")

        activity.scrollVerticallyBy(600f)
        val scrollInAjuda = activity.awaitVerticalScroll { it > 0f }
        assertTrue(
            "Ajuda precisa estar rolada antes de trocar para outro item; scroll=$scrollInAjuda",
            scrollInAjuda > 0f,
        )

        // O passo 5 agora abre Clientes (D10); o passo 4 abre outro item da Instalação, que é o que este teste mede.
        activity.clickByContentDescription("Ativar o aparelho, pendente")
        activity.shows("Ativação", "Código deste aparelho")
        assertEquals(
            "novo item da Instalação deve abrir no topo sem herdar rolagem do item anterior",
            0f,
            activity.verticalScrollValue(),
            0.01f,
        )
    }

    @Test
    fun `saving timezone in Funcionamento reanchors all day blocks for Rio_Branco and Noronha and announces count`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")
        val (allDay1Start, allDay1End) = scheduleBlockRange(LocalDate.of(2031, 12, 25), saoPaulo, allDay = true, start = 0, end = 0)
        val (timedStart, timedEnd) = scheduleBlockRange(LocalDate.of(2031, 12, 25), saoPaulo, allDay = false, start = 14 * 60, end = 16 * 60)

        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(timezone = saoPaulo.id))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveTimeBlock(TimeBlockEntity("all-day-1", "p1", allDay1Start, allDay1End, "Folga — dia inteiro"))
            db.dao().saveTimeBlock(TimeBlockEntity("timed-1", "p1", timedStart, timedEnd, "Bloqueio manual"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Atual: Horário de Brasília", "Acre", "Salvar horário")

        // Há um bloqueio parcial futuro (timed-1): pede confirmação antes de gravar e reancorar folgas.
        activity.click("Acre")
        activity.click("Salvar horário")
        activity.shows(
            "Trocar o fuso?",
            "Seus bloqueios de horário vão aparecer com outra hora no app.",
            "Trocar",
            "Voltar",
        )
        activity.click("Trocar")
        activity.doesNotShow("Trocar o fuso?")
        activity.shows(
            "Fuso horário salvo. 1 folga de dia inteiro foi ajustada para o novo fuso.",
            "Atual: Acre",
        )
        awaitDb({ db.dao().settingsValue() }, { it?.timezone == "America/Rio_Branco" })
        val afterAcre = runBlocking { db.dao().allTimeBlocks().associateBy { it.id } }
        assertEquals(Instant.parse("2031-12-25T05:00:00Z").toEpochMilli(), afterAcre["all-day-1"]?.startsAtEpochMs)
        assertEquals(Instant.parse("2031-12-26T05:00:00Z").toEpochMilli(), afterAcre["all-day-1"]?.endsAtEpochMs)
        assertEquals(timedStart, afterAcre["timed-1"]?.startsAtEpochMs)
        assertEquals(timedEnd, afterAcre["timed-1"]?.endsAtEpochMs)

        // Com 2 folgas de dia inteiro, trocar para Fernando de Noronha reancora ambas e avisa no plural.
        val (allDay2Start, allDay2End) = scheduleBlockRange(LocalDate.of(2031, 12, 28), rioBranco, allDay = true, start = 0, end = 0)
        runBlocking {
            db.dao().saveTimeBlock(TimeBlockEntity("all-day-2", "p1", allDay2Start, allDay2End, "Folga — dia inteiro"))
        }
        activity.click("Fernando de Noronha")
        activity.click("Salvar horário")
        activity.shows(
            "Trocar o fuso?",
            "Seus bloqueios de horário vão aparecer com outra hora no app.",
            "Trocar",
            "Voltar",
        )
        activity.click("Trocar")
        activity.doesNotShow("Trocar o fuso?")
        activity.shows(
            "Fuso horário salvo. 2 folgas de dia inteiro foram ajustadas para o novo fuso.",
            "Atual: Fernando de Noronha",
        )
        awaitDb({ db.dao().settingsValue() }, { it?.timezone == "America/Noronha" })
        val afterNoronha = runBlocking { db.dao().allTimeBlocks().associateBy { it.id } }
        assertEquals(Instant.parse("2031-12-25T02:00:00Z").toEpochMilli(), afterNoronha["all-day-1"]?.startsAtEpochMs)
        assertEquals(Instant.parse("2031-12-26T02:00:00Z").toEpochMilli(), afterNoronha["all-day-1"]?.endsAtEpochMs)
        assertEquals(Instant.parse("2031-12-28T02:00:00Z").toEpochMilli(), afterNoronha["all-day-2"]?.startsAtEpochMs)
        assertEquals(Instant.parse("2031-12-29T02:00:00Z").toEpochMilli(), afterNoronha["all-day-2"]?.endsAtEpochMs)
        assertEquals(timedStart, afterNoronha["timed-1"]?.startsAtEpochMs)
        assertEquals(timedEnd, afterNoronha["timed-1"]?.endsAtEpochMs)
    }

    @Test
    fun `rotation preserves unsaved timezone selection in Funcionamento when saved zone is not Brasilia`() {
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(timezone = "America/Manaus"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Atual: Amazonas, Rondônia e Roraima", "Acre", "Salvar horário")
        settle()
        assertTrue(
            "o fuso salvo (Manaus) deve começar selecionado antes de o barbeiro tocar",
            activity.isSelected("Amazonas, Rondônia e Roraima"),
        )

        // Escolhe Acre sem salvar e gira a tela: a emissão assíncrona de Manaus não pode descartar a escolha.
        activity.click("Acre")
        assertTrue(activity.isSelected("Acre"))
        assertFalse(activity.isSelected("Amazonas, Rondônia e Roraima"))

        val rotated = recreateActivity()
        rotated.shows("Atual: Amazonas, Rondônia e Roraima", "Acre")
        repeat(3) { settle() }
        assertTrue("a escolha não salva (Acre) precisa sobreviver à rotação", rotated.isSelected("Acre"))
        assertFalse(rotated.isSelected("Amazonas, Rondônia e Roraima"))
        assertEquals("America/Manaus", runBlocking { db.dao().settingsValue()?.timezone })

        // Também funciona ao escolher Horário de Brasília sem salvar e girar.
        rotated.click("Horário de Brasília")
        assertTrue(rotated.isSelected("Horário de Brasília"))
        val rotatedBrasilia = recreateActivity()
        rotatedBrasilia.shows("Atual: Amazonas, Rondônia e Roraima", "Horário de Brasília")
        repeat(3) { settle() }
        assertTrue(
            "a escolha não salva (Horário de Brasília) precisa sobreviver à rotação",
            rotatedBrasilia.isSelected("Horário de Brasília"),
        )
        assertFalse(rotatedBrasilia.isSelected("Amazonas, Rondônia e Roraima"))

        // Salvar finalmente grava o novo fuso e libera a sincronização com o banco.
        rotatedBrasilia.click("Acre")
        rotatedBrasilia.click("Salvar horário")
        rotatedBrasilia.shows("Atual: Acre")
        val saved = awaitDb({ db.dao().settingsValue() }, { it?.timezone == "America/Rio_Branco" })
        assertEquals("America/Rio_Branco", saved?.timezone)
    }

    @Test
    fun `agenda keeps following today after the picked day becomes today`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        fun at(day: Int, hour: Int, minute: Int = 0) =
            LocalDateTime.of(LocalDate.of(2031, 2, day), LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
        var fakeNow = at(3, 23, 55)
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                listOf("João", "Maria", "Paula").forEachIndexed { i, name ->
                    db.dao().saveClient(ClientEntity("c$i", name, ""))
                    val start = at(monday.dayOfMonth + i, 10)
                    db.dao().insertAppointment(AppointmentEntity("a$i", "c$i", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
                }
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("João")
            activity.clickByContentDescription("Ter, dia 4")
            activity.shows("Ir para hoje")
            activity.showsInDescription("Maria")

            // Terça chega: o dia escolhido é hoje, e a faixa some.
            controller!!.pause(); settle()
            fakeNow = at(4, 8)
            controller!!.resume(); settle()
            activity.showsInDescription("Maria")
            activity.doesNotShow("Ir para hoje")

            // Quarta chega: a Agenda acompanha, em vez de ficar presa na terça.
            controller!!.pause(); settle()
            fakeNow = at(5, 8)
            controller!!.resume(); settle()
            activity.showsInDescription("Paula")
            activity.doesNotShow("Maria", "Ir para hoje")
            assertTrue(descriptions(activity).none { "Maria" in it })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `agenda tracks midnight rollover after picking tomorrow and returning to today via day chip`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = LocalDate.of(2031, 2, 4)
        var fakeNow = LocalDateTime.of(monday, LocalTime.of(23, 55, 0)).atZone(zone).toInstant().toEpochMilli()
        val mondayStart = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val tuesdayStart = LocalDateTime.of(tuesday, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "João", ""))
                db.dao().saveClient(ClientEntity("c2", "Maria", ""))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().insertAppointment(AppointmentEntity("a-mon", "c1", "p1", "s1", mondayStart, mondayStart + 1_800_000L, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a-tue", "c2", "p1", "s1", tuesdayStart, tuesdayStart + 1_800_000L, "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("João")
            activity.doesNotShow("Ir para hoje", "Maria")
            assertTrue(descriptions(activity).none { "Maria" in it })

            // Escolhe amanhã e volta para hoje pelo chip da faixa de dias.
            activity.clickByContentDescription("Ter, dia 4")
            activity.shows("Ir para hoje")
            activity.showsInDescription("Maria")
            activity.doesNotShow("João")
            assertTrue(descriptions(activity).none { "João" in it })

            activity.clickByContentDescription("Seg, dia 3")
            activity.showsInDescription("João")
            activity.doesNotShow("Ir para hoje", "Maria")
            assertTrue(descriptions(activity).none { "Maria" in it })

            // Avança o relógio para depois da meia-noite: a Agenda deve acompanhar o novo hoje (terça dia 4).
            controller!!.pause(); settle()
            fakeNow = LocalDateTime.of(tuesday, LocalTime.of(0, 5, 0)).atZone(zone).toInstant().toEpochMilli()
            controller!!.resume(); settle()

            activity.showsInDescription("Maria")
            activity.doesNotShow("João", "Ir para hoje")
            assertTrue(descriptions(activity).none { "João" in it })
            var tuesdaySelected = false
            var tries = 0
            while (!tuesdaySelected && tries++ < 40) {
                tuesdaySelected = roots(activity).flatMap { it.walk().toList() }.any { node ->
                    node.config.getOrNull(SemanticsProperties.Selected) == true &&
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                            .any { it == "Ter, dia 4" || it.startsWith("Ter, dia 4, ") }
                }
                if (!tuesdaySelected) {
                    Thread.sleep(25)
                    settle()
                }
            }
            assertTrue("o chip 'Ter, dia 4' deveria acompanhar a virada da meia-noite", tuesdaySelected)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `agenda hides free slots of single active barber on days with paused barber appointments and keeps them on clean days`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0, 0)).atZone(zone).toInstant().toEpochMilli()
        val rafaelStart = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val brunoStart = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", ""))
                db.dao().saveClient(ClientEntity("c2", "Carlos", ""))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno", active = false))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-mon", "p1", 1, 9 * 60, 12 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-tue", "p1", 2, 9 * 60, 12 * 60))
                db.dao().insertAppointment(AppointmentEntity("a-rafael", "c1", "p1", "s1", rafaelStart, rafaelStart + 1_800_000L, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a-bruno", "c2", "p2", "s1", brunoStart, brunoStart + 1_800_000L, "CONFIRMED"))
            }

            // Segunda: 1 ativo (Rafael) + 1 pausado (Bruno) com horário hoje -> mostra ambos, sem "Livre até".
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Maria", "Carlos", "Corte · Rafael", "Corte · Bruno")
            repeat(3) { settle() }
            activity.doesNotShow("Todos")
            val mondayUnmergedTexts = unmergedRoots(activity).flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
            val mondayDescriptions = roots(activity).flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertTrue(
                "Não deve exibir '+ Agendar' quando há agendamento de barbeiro pausado; textos sem mesclar: $mondayUnmergedTexts",
                "+ Agendar" !in mondayUnmergedTexts,
            )
            assertTrue(
                "Não deve intercalar faixas 'Livre até' quando há agendamento de barbeiro pausado; textos sem mesclar: $mondayUnmergedTexts",
                mondayUnmergedTexts.none { it.startsWith("Livre até") },
            )
            assertTrue(
                "Não deve expor descrição de slot livre quando há agendamento de barbeiro pausado; descrições: $mondayDescriptions",
                mondayDescriptions.none { it.contains("livre até") },
            )

            // Terça: o barbeiro pausado não tem horários -> faixas livres do único ativo continuam visíveis.
            activity.clickByContentDescription("Ter, dia 4")
            activity.shows("09:00")
            activity.awaitContentDescription("09:00, livre até 12:00, agendar")
            val tuesdayUnmergedTexts = unmergedRoots(activity).flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
            assertTrue("esperava 'Livre até 12:00' na árvore sem mesclar; tem: $tuesdayUnmergedTexts", "Livre até 12:00" in tuesdayUnmergedTexts)
            assertTrue("esperava '+ Agendar' na árvore sem mesclar; tem: $tuesdayUnmergedTexts", "+ Agendar" in tuesdayUnmergedTexts)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotation keeps TeamSchedulePanel conflict confirmation dialogs open and confirms saved draft`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        fun at(date: LocalDate, hour: Int, minute: Int): Long =
            LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

        val fakeNow = at(monday, 8, 0)
        val a1 = AppointmentEntity("a1", "c1", "p1", "s1", at(monday, 12, 0), at(monday, 12, 30), "CONFIRMED")
        val a2 = AppointmentEntity("a2", "c1", "p1", "s1", at(monday, 12, 30), at(monday, 13, 0), "CONFIRMED")
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", ""))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
                db.dao().insertAppointment(a1)
                db.dao().insertAppointment(a2)
            }

            val barbearia = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            barbearia.shows("Rafael")
            barbearia.click("Rafael")

            // 1) Diálogo de conflito de bloqueio sobrevive à rotação e Voltar não salva.
            barbearia.click("Folgas e bloqueios")
            barbearia.shows("Data: 03/02/2031", "Salvar bloqueio")
            barbearia.click("Salvar bloqueio")
            val blockMsg =
                "2 clientes já marcados nesse período. Os agendamentos continuam marcados; avise os clientes ou remarque."
            barbearia.shows("Salvar bloqueio?", blockMsg, "Confirmar", "Voltar")
            val blockRotated = recreateActivity()
            blockRotated.shows("Salvar bloqueio?", blockMsg, "Confirmar", "Voltar")
            blockRotated.click("Voltar")
            blockRotated.doesNotShow("Salvar bloqueio?")
            assertTrue(runBlocking { db.dao().allTimeBlocks() }.isEmpty())

            // 2) Diálogo de conflito de encurtar jornada sobrevive à rotação e Confirmar grava depois da rotação.
            blockRotated.shows("Segunda-feira", "09:00–18:00")
            blockRotated.awaitContentDescription("Editar horário de Segunda-feira, 09:00–18:00")
            blockRotated.clickByContentDescription("Editar horário de Segunda-feira, 09:00–18:00")
            blockRotated.click("Tem intervalo?")
            blockRotated.click("Salvar alteração")
            val scheduleMsg =
                "2 clientes já marcados fora da nova jornada. Os agendamentos continuam marcados; avise os clientes ou remarque."
            blockRotated.shows("Salvar jornada?", scheduleMsg, "Confirmar", "Voltar")
            val scheduleRotated = recreateActivity()
            scheduleRotated.shows("Salvar jornada?", scheduleMsg, "Confirmar", "Voltar")
            scheduleRotated.click("Confirmar")
            scheduleRotated.doesNotShow("Salvar jornada?")
            val savedHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p1" } }, { it.size == 2 })
            assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 18 * 60), savedHours.map { it.startMinute to it.endMinute })
            scheduleRotated.shows("Jornada salva. Agendamentos existentes foram preservados.")
            assertEquals(a1, runBlocking { db.dao().appointment("a1") })
            assertEquals(a2, runBlocking { db.dao().appointment("a2") })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `changing timezone in Funcionamento with future confirmed appointments asks confirmation, survives rotation and saves on Trocar`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        fun at(year: Int, month: Int, day: Int, hour: Int) =
            LocalDateTime.of(year, month, day, hour, 0).atZone(saoPaulo).toInstant().toEpochMilli()

        val future1Start = at(2031, 7, 10, 10)
        val future2Start = at(2031, 7, 10, 11)
        val pastStart = at(2020, 1, 10, 10)
        val cancelledStart = at(2031, 7, 11, 14)
        val (partialStart, partialEnd) = scheduleBlockRange(LocalDate.of(2031, 7, 12), saoPaulo, allDay = false, start = 15 * 60, end = 16 * 60)

        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(timezone = saoPaulo.id))
            db.dao().saveClient(ClientEntity("c-tz-1", "Aline", ""))
            db.dao().saveClient(ClientEntity("c-tz-2", "Breno", ""))
            db.dao().saveService(ServiceEntity("s-tz-1", "Corte", 30, 4_000L))
            db.dao().saveProfessional(ProfessionalEntity("p-tz-1", "Rodrigo"))
            db.dao().insertAppointment(AppointmentEntity("a-f1", "c-tz-1", "p-tz-1", "s-tz-1", future1Start, future1Start + 1_800_000L, "CONFIRMED"))
            db.dao().insertAppointment(AppointmentEntity("a-f2", "c-tz-2", "p-tz-1", "s-tz-1", future2Start, future2Start + 1_800_000L, "CONFIRMED"))
            db.dao().insertAppointment(AppointmentEntity("a-past", "c-tz-1", "p-tz-1", "s-tz-1", pastStart, pastStart + 1_800_000L, "CONFIRMED"))
            db.dao().insertAppointment(AppointmentEntity("a-canc", "c-tz-2", "p-tz-1", "s-tz-1", cancelledStart, cancelledStart + 1_800_000L, "CANCELLED"))
            db.dao().saveTimeBlock(TimeBlockEntity("b-part", "p-tz-1", partialStart, partialEnd, "Bloqueio manual"))
        }

        val expectedMsg = "2 horários já marcados vão aparecer com outra hora no app. Confira com os clientes."
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Atual: Horário de Brasília", "Acre", "Salvar horário")

        activity.click("Acre")
        activity.click("Salvar horário")
        activity.shows("Trocar o fuso?", expectedMsg, "Trocar", "Voltar")
        assertEquals("America/Sao_Paulo", runBlocking { db.dao().settingsValue()?.timezone })

        // Rotação mantém o diálogo de confirmação aberto; Voltar fecha sem gravar.
        val rotated = recreateActivity()
        rotated.shows("Trocar o fuso?", expectedMsg, "Trocar", "Voltar")
        rotated.click("Voltar")
        rotated.doesNotShow("Trocar o fuso?")
        assertEquals("America/Sao_Paulo", runBlocking { db.dao().settingsValue()?.timezone })

        // Confirmar em Trocar salva o novo fuso preservando os instantes dos agendamentos e sem jargão.
        rotated.click("Salvar horário")
        rotated.shows("Trocar o fuso?", expectedMsg, "Trocar", "Voltar")
        rotated.click("Trocar")
        rotated.doesNotShow("Trocar o fuso?")
        rotated.shows("Fuso horário salvo.", "Atual: Acre")
        assertTrue(
            "mensagem de fuso salvo não deve trazer jargão técnico; tem: ${texts(rotated)}",
            texts(rotated).none { it.contains("Instantes dos agendamentos") },
        )
        assertEquals("America/Rio_Branco", awaitDb({ db.dao().settingsValue()?.timezone }, { it == "America/Rio_Branco" }))
        assertEquals(future1Start, runBlocking { db.dao().appointment("a-f1")?.startsAtEpochMs })
        assertEquals(future2Start, runBlocking { db.dao().appointment("a-f2")?.startsAtEpochMs })
        assertEquals(partialStart, runBlocking { db.dao().allTimeBlocks().first { it.id == "b-part" }.startsAtEpochMs })
    }

    @Test
    fun `changing timezone in Funcionamento shows singular confirmation text for one future confirmed appointment`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val apptStart = LocalDateTime.of(2031, 8, 15, 9, 0).atZone(saoPaulo).toInstant().toEpochMilli()
        val (partialStart, partialEnd) = scheduleBlockRange(LocalDate.of(2031, 8, 15), saoPaulo, allDay = false, start = 14 * 60, end = 15 * 60)

        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(timezone = saoPaulo.id))
            db.dao().saveClient(ClientEntity("c-sg", "Daniela", ""))
            db.dao().saveService(ServiceEntity("s-sg", "Corte", 30, 4_000L))
            db.dao().saveProfessional(ProfessionalEntity("p-sg", "Vinícius"))
            db.dao().insertAppointment(AppointmentEntity("a-sg", "c-sg", "p-sg", "s-sg", apptStart, apptStart + 1_800_000L, "CONFIRMED"))
            db.dao().saveTimeBlock(TimeBlockEntity("b-sg", "p-sg", partialStart, partialEnd, "Bloqueio manual"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Atual: Horário de Brasília", "Fernando de Noronha", "Salvar horário")
        activity.click("Fernando de Noronha")
        activity.click("Salvar horário")
        activity.shows(
            "Trocar o fuso?",
            "1 horário já marcado vai aparecer com outra hora no app. Confira com o cliente.",
            "Trocar",
            "Voltar",
        )
        activity.click("Trocar")
        activity.doesNotShow("Trocar o fuso?")
        activity.shows("Fuso horário salvo.", "Atual: Fernando de Noronha")
        assertEquals("America/Noronha", awaitDb({ db.dao().settingsValue()?.timezone }, { it == "America/Noronha" }))
        assertEquals(apptStart, runBlocking { db.dao().appointment("a-sg")?.startsAtEpochMs })
    }

    @Test
    fun `changing timezone in Funcionamento saves directly when local times do not change or only all-day and non-future records exist`() {
        val cuiaba = ZoneId.of("America/Cuiaba")
        val manaus = ZoneId.of("America/Manaus")
        val futureStart = LocalDateTime.of(2031, 9, 10, 10, 0).atZone(cuiaba).toInstant().toEpochMilli()
        val (partialStart, partialEnd) = scheduleBlockRange(LocalDate.of(2031, 9, 10), cuiaba, allDay = false, start = 14 * 60, end = 16 * 60)

        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(timezone = cuiaba.id))
            db.dao().saveClient(ClientEntity("c-dir", "Camila", ""))
            db.dao().saveService(ServiceEntity("s-dir", "Corte", 30, 4_000L))
            db.dao().saveProfessional(ProfessionalEntity("p-dir", "Igor"))
            db.dao().insertAppointment(AppointmentEntity("a-dir", "c-dir", "p-dir", "s-dir", futureStart, futureStart + 1_800_000L, "CONFIRMED"))
            db.dao().saveTimeBlock(TimeBlockEntity("b-dir", "p-dir", partialStart, partialEnd, "Bloqueio manual"))
        }

        // 1) Cuiabá -> Manaus (mesma hora local UTC-4): salva direto sem abrir diálogo.
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Atual: Mato Grosso e Mato Grosso do Sul", "Amazonas, Rondônia e Roraima", "Salvar horário")
        activity.click("Amazonas, Rondônia e Roraima")
        activity.click("Salvar horário")
        activity.shows("Fuso horário salvo.", "Atual: Amazonas, Rondônia e Roraima")
        assertEquals("America/Manaus", awaitDb({ db.dao().settingsValue()?.timezone }, { it == "America/Manaus" }))
        activity.doesNotShow("Trocar o fuso?")

        // 2) Manaus -> Brasília com apenas passado, cancelado e folga de dia inteiro: salva direto e reancora a folga.
        val pastStart = LocalDateTime.of(2020, 5, 1, 10, 0).atZone(manaus).toInstant().toEpochMilli()
        val (allDayStart, allDayEnd) = scheduleBlockRange(LocalDate.of(2031, 9, 20), manaus, allDay = true, start = 0, end = 0)
        runBlocking {
            db.dao().updateAppointment(AppointmentEntity("a-dir", "c-dir", "p-dir", "s-dir", futureStart, futureStart + 1_800_000L, "CANCELLED"))
            db.dao().insertAppointment(AppointmentEntity("a-past", "c-dir", "p-dir", "s-dir", pastStart, pastStart + 1_800_000L, "CONFIRMED"))
            db.dao().deleteTimeBlock("b-dir")
            db.dao().saveTimeBlock(TimeBlockEntity("b-all-day", "p-dir", allDayStart, allDayEnd, "Folga — dia inteiro"))
        }
        settle()
        activity.click("Horário de Brasília")
        activity.click("Salvar horário")
        activity.shows(
            "Fuso horário salvo. 1 folga de dia inteiro foi ajustada para o novo fuso.",
            "Atual: Horário de Brasília",
        )
        assertEquals("America/Sao_Paulo", awaitDb({ db.dao().settingsValue()?.timezone }, { it == "America/Sao_Paulo" }))
        activity.doesNotShow("Trocar o fuso?")
        val reanchored = runBlocking { db.dao().allTimeBlocks().first { it.id == "b-all-day" } }
        assertEquals(Instant.parse("2031-09-20T03:00:00Z").toEpochMilli(), reanchored.startsAtEpochMs)
        assertEquals(Instant.parse("2031-09-21T03:00:00Z").toEpochMilli(), reanchored.endsAtEpochMs)
    }

    @Test
    fun `rotating while acknowledging uncertain outbox in Funcionamento finishes clearing warnings and keeps notice`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        val settings = MessagingSettings(context)
        val session = GatedOutboxDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            runBlocking {
                dbLocal.dao().enqueue(
                    OutboxEntity(
                        id = "out-func-rot",
                        conversationId = "chat-func-rot",
                        body = "Horário confirmado para terça.",
                        deduplicationKey = "dedup-func-rot",
                        state = "UNCERTAIN",
                    ),
                )
            }
            settings.recordDismissedConfirmationWarning("Confirmação pode não ter chegado ao cliente.")

            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO))
            val activity = launch(dest)
            activity.shows("Último aviso do robô", "Já conferi")

            val rotated: ShellTestActivity
            val gate = session.armOutboxUpdate()
            try {
                activity.click("Já conferi")
                assertTrue(
                    "esperava a confirmação atualizar a outbox",
                    gate.entered.await(10, TimeUnit.SECONDS),
                )
                rotated = recreateActivity()
            } finally {
                session.release(gate)
            }

            assertEquals(
                "resposta incerta precisa ficar marcada como conferida apesar do giro",
                "FAILED",
                awaitDb({ dbLocal.dao().outboxMessage("out-func-rot")?.state }, { it == "FAILED" }),
            )
            rotated.shows(
                "Respostas incertas e avisos de confirmação marcados como conferidos. " +
                    "Nada foi reenviado.",
            )
            assertTrue(
                "avisos de confirmação descartados precisam ser limpos apesar do giro",
                settings.dismissedConfirmationWarnings.isEmpty(),
            )
        } finally {
            closeLocalDb(session)
            settings.clearDismissedConfirmationWarnings()
        }
    }

    @Test
    fun `rotating while acknowledging uncertain outbox in HealthPanel finishes clearing warnings and keeps notice`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        val settings = MessagingSettings(context)
        val session = GatedOutboxDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            runBlocking {
                dbLocal.dao().enqueue(
                    OutboxEntity(
                        id = "out-health-rot",
                        conversationId = "chat-health-rot",
                        body = "Horário confirmado para quarta.",
                        deduplicationKey = "dedup-health-rot",
                        state = "UNCERTAIN",
                    ),
                )
            }
            settings.recordDismissedConfirmationWarning("Confirmação pendente no suporte.")

            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO))
            val activity = launch(dest)
            activity.shows("Ferramentas de suporte")
            activity.click("Ferramentas de suporte")
            activity.shows(
                "Saúde do sistema",
                "Estado atualizado localmente.",
                "Confira as conversas com resultado incerto.",
            )

            val ackButtons = roots(activity).asReversed().flatMap { it.walk().toList() }
                .filter { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child ->
                            child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                                .any { it.text == "Já conferi" }
                        }
                }
            assertEquals(
                "esperava o botão Já conferi em Funcionamento e em Saúde do sistema",
                2,
                ackButtons.size,
            )
            val healthAckNode = ackButtons.last()

            val rotated: ShellTestActivity
            val gate = session.armOutboxUpdate()
            try {
                check(healthAckNode.config[SemanticsActions.OnClick].action!!.invoke()) {
                    "botão 'Já conferi' recusou o toque"
                }
                settle()
                assertTrue(
                    "esperava a confirmação atualizar a outbox",
                    gate.entered.await(10, TimeUnit.SECONDS),
                )
                rotated = recreateActivity()
            } finally {
                session.release(gate)
            }

            assertEquals(
                "resposta incerta precisa ficar marcada como conferida apesar do giro",
                "FAILED",
                awaitDb(
                    { dbLocal.dao().outboxMessage("out-health-rot")?.state },
                    { it == "FAILED" },
                ),
            )
            rotated.shows(
                "Respostas incertas e avisos de confirmação marcados como conferidos. " +
                    "Nada foi reenviado.",
            )
            assertTrue(
                "avisos de confirmação descartados precisam ser limpos apesar do giro",
                settings.dismissedConfirmationWarnings.isEmpty(),
            )
        } finally {
            closeLocalDb(session)
            settings.clearDismissedConfirmationWarnings()
        }
    }

    @Test(timeout = 30_000)
    fun `acknowledgeUncertainAndWarnings holds processingMutex while clearing warnings and skips clearing during maintenance`() {
        runBlocking {
            db.dao().enqueue(
                OutboxEntity(
                    id = "out-mutex-1",
                    conversationId = "chat-mutex-1",
                    body = "Horário confirmado.",
                    deduplicationKey = "dedup-mutex-1",
                    state = "UNCERTAIN",
                ),
            )
        }

        // 1) Sob manutenção: recusa com FeedbackNotice e não executa a limpeza de avisos.
        val clearCalledInMaintenance = AtomicBoolean(false)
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
            val refused = runCatching {
                runBlocking {
                    withTimeout(5_000L) {
                        acknowledgeUncertainAndWarnings(db) {
                            clearCalledInMaintenance.set(true)
                            1 to Unit
                        }
                    }
                }
            }.exceptionOrNull()
            assertTrue("esperava FeedbackNotice durante manutenção; veio $refused", refused is FeedbackNotice)
            assertEquals("Não foi possível marcar como conferido agora. Tente novamente.", refused?.message)
            assertFalse("não pode limpar avisos durante manutenção", clearCalledInMaintenance.get())
            assertEquals("UNCERTAIN", runBlocking { db.dao().outboxMessage("out-mutex-1")?.state })
        } finally {
            releaseMaintenance.complete(Unit)
            val joined = runCatching { runBlocking { withTimeout(5_000L) { maintenanceJob.join() } } }.isSuccess
            if (!joined && maintenanceJob.isActive) maintenanceJob.cancel()
        }

        // 2) Fora de manutenção: clearAndRead roda com processingMutex ainda travada.
        var mutexLockedDuringClear = false
        var tryLockSucceededDuringClear = true
        val (counts, _) = runBlocking {
            withTimeout(5_000L) {
                acknowledgeUncertainAndWarnings(db) {
                    mutexLockedDuringClear = DataMaintenanceLock.processingMutex.isLocked
                    tryLockSucceededDuringClear = DataMaintenanceLock.processingMutex.tryLock()
                    if (tryLockSucceededDuringClear) {
                        DataMaintenanceLock.processingMutex.unlock()
                    }
                    1 to Unit
                }
            }
        }
        assertTrue("limpeza de avisos precisa rodar sob processingMutex", mutexLockedDuringClear)
        assertFalse("outro lote não pode adquirir processingMutex antes da limpeza terminar", tryLockSucceededDuringClear)
        assertEquals(1 to 1, counts)
        assertEquals("FAILED", runBlocking { db.dao().outboxMessage("out-mutex-1")?.state })
    }

    @Test(timeout = 30_000)
    fun `writeDiagnosticJsonToUri builds payload before opening destination and finishes despite cancellation`() {
        val expected = runBlocking {
            DiagnosticReport.capture(db, DiagnosticSafetySnapshot(true, false, false, true, true, false, 34, 1))
        }

        // 1) Se a captura falhar, o destino "wt" nunca é aberto nem truncado.
        val openedOnFailure = AtomicBoolean(false)
        val failure = runCatching {
            runBlocking {
                writeDiagnosticJsonToUri(
                    captureReport = { throw IllegalStateException("falha simulada") },
                    openOutput = {
                        openedOnFailure.set(true)
                        ByteArrayOutputStream()
                    },
                )
            }
        }.exceptionOrNull()
        assertTrue("esperava propagar a falha da captura; veio $failure", failure is IllegalStateException)
        assertFalse("não pode abrir/truncar destino antes da captura concluir", openedOnFailure.get())

        // 2) Cancelar a corrotina chamadora durante captureReport() (com suspensão antes de openOutput())
        // não interrompe a captura nem a gravação completa.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val out = ByteArrayOutputStream()
        val job = CoroutineScope(Dispatchers.IO).launch {
            writeDiagnosticJsonToUri(
                captureReport = {
                    entered.complete(Unit)
                    release.await()
                    expected
                },
                openOutput = { out },
            )
        }
        try {
            runBlocking { withTimeout(5_000L) { entered.await() } }
            job.cancel()
        } finally {
            release.complete(Unit)
            val joined = runCatching { runBlocking { withTimeout(5_000L) { job.join() } } }.isSuccess
            if (!joined && job.isActive) job.cancel()
        }
        assertEquals(expected.toJson(), out.toString(Charsets.UTF_8.name()))
    }

    @Test(timeout = 30_000)
    fun `Funcionamento opens without blocking on operationalLock and loads diagnostic and dismissed warning on IO`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        val settings = MessagingSettings(context)
        val warning = "Confirmação gravada para Ana não foi enviada."
        val holdLock = CountDownLatch(1)
        val lockAcquired = CountDownLatch(1)
        var locker: Thread? = null
        try {
            settings.clearLocalData()
            settings.recordDismissedConfirmationWarning(warning, System.currentTimeMillis() - 60_000L)
            settings.recordOperationalResult(com.barberflow.app.messaging.SendResult.Sent)

            locker = thread(start = true) {
                settings.underOperationalLock {
                    lockAcquired.countDown()
                    holdLock.segura()
                }
            }
            assertTrue("thread de fundo deve segurar operationalLock", lockAcquired.await(10, TimeUnit.SECONDS))

            // Sem o fix, a composição inicial leria dismissedConfirmationWarnings na Main Thread e travaria até a trava vencer.
            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows("Como está o robô", "Último aviso do robô", "Conferindo avisos…")
            activity.doesNotShow(warning, "Nenhum aviso até agora.")
            confereTrava()

            holdLock.countDown()
            locker.join(10_000)
            locker = null

            activity.shows(warning, "O robô respondeu à última mensagem.")
            confereTrava()
        } finally {
            holdLock.countDown()
            locker?.join(10_000)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `Funcionamento hides generic unsent confirmation diagnostic while warning is visible and clears both on Ja conferi`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        val settings = MessagingSettings(context)
        val warning =
            "A resposta para Ana Paula já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        try {
            settings.clearLocalData()
            assertTrue(settings.recordUnsentConfirmationWarningIfNew("Ana Paula", listOf("reply:func-lgpd-1")))
            assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("Ana Paula"))

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows(
                "1 confirmação gravada na agenda não foi enviada — confira no WhatsApp",
                "Último aviso do robô",
                warning,
                "Já conferi",
            )
            activity.doesNotShow(
                MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC,
                "Nenhum aviso até agora.",
            )
            confereTrava()

            activity.click("Já conferi")
            activity.shows(
                "Avisos de confirmação marcados como conferidos. Nada foi reenviado.",
                "Nenhum aviso até agora.",
            )
            activity.doesNotShow(
                warning,
                MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC,
                "Já conferi",
            )
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            assertEquals(0L, settings.lastDiagnosticAt)
            confereTrava()
        } finally {
            settings.clearLocalData()
        }
    }

    @Test
    fun `rotating HealthPanel preserves battery error feedback until explicit refresh`() {
        val previousLauncher = settingsActivityLauncher
        val batteryError =
            "Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia."
        fun hasLiveRegion(activity: ShellTestActivity, text: String, expected: LiveRegionMode): Boolean =
            roots(activity).asReversed().flatMap { it.walk().toList() }.any { node ->
                node.config.getOrNull(SemanticsProperties.LiveRegion) == expected &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
                    }
            }
        try {
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows("Ferramentas de suporte")
            activity.click("Ferramentas de suporte")
            activity.shows("Saúde do sistema", "Banco v", "Estado atualizado localmente.")

            activity.click("Conferir configurações de bateria")
            activity.shows(batteryError)
            assertTrue(
                "erro ao abrir bateria deve anunciar como Assertive",
                hasLiveRegion(activity, batteryError, LiveRegionMode.Assertive),
            )

            val rotated = recreateActivity()
            // Espera snapshot ("Banco v") e o fim do LinearProgressIndicator (finally { loading = false }),
            // garantindo que dismissedWarnings, unrestrictedBattery, diaryLines e if (isNewTrigger) já concluíram.
            rotated.shows("Saúde do sistema", "Banco v", batteryError)
            fun hasLoadingBar(target: ShellTestActivity): Boolean =
                roots(target).asReversed().flatMap { it.walk().toList() }
                    .any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
            var tries = 0
            while (hasLoadingBar(rotated) && tries++ < 200) {
                Thread.sleep(25)
                settle()
            }
            assertFalse(
                "esperava o fim da recarga do HealthPanel após rotação (LinearProgressIndicator ainda visível)",
                hasLoadingBar(rotated),
            )
            settle()
            rotated.shows(batteryError)
            rotated.doesNotShow("Estado atualizado localmente.")
            assertTrue(
                "erro preservado após rotação deve continuar Assertive",
                hasLiveRegion(rotated, batteryError, LiveRegionMode.Assertive),
            )

            rotated.click("Atualizar diagnóstico")
            rotated.shows("Estado atualizado localmente.")
            rotated.doesNotShow(batteryError)
            assertTrue(
                "atualização manual deve voltar a anunciar como Polite",
                hasLiveRegion(rotated, "Estado atualizado localmente.", LiveRegionMode.Polite),
            )
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }
}
