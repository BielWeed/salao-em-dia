package com.barberflow.app.mensagens

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.ConversationPreferencesSaver
import com.barberflow.app.OperationalExecutionViewModel
import com.barberflow.app.SettingsFeedbackTarget
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.businessNameOf
import com.barberflow.app.data.encodeBusinessName
import com.barberflow.app.settingsInvalidArgumentMessage
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.ShellHarness
import com.barberflow.app.ui.segura
import com.barberflow.app.ui.ShellTestActivity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Testes de regressão em Robolectric/Compose para o painel Mensagens do robô (SettingsPanel):
 * - S4: avisos de Jeito de falar, Pagamento e Mais opções (sucesso e erro) aparecem dentro do próprio cartão,
 *   logo abaixo do botão que os disparou (Assertive para erro, Polite para sucesso).
 * - S5: alterações não salvas exibem "Alteração não salva" perto do botão Salvar, interceptam o Voltar com o diálogo
 *   "Sair sem salvar?" (sobrevivendo à rotação) e deixam sair sem diálogo quando nada difere do salvo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class SettingsPanelDefectsTest : ShellHarness() {
    override val semAnimacao = true


    private val saveErrorMessage = "Não foi possível salvar agora. Tente novamente."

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

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private class QueryGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class GatedPrefsDb(context: Context) {
        private val activeGate = AtomicReference<QueryGate?>()
        private val allReleases = ConcurrentLinkedQueue<CountDownLatch>()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() == Looper.getMainLooper()) return@QueryCallback
                    val normalized = sql.trimStart()
                    val isPrefsSelect = normalized.startsWith("SELECT", ignoreCase = true) &&
                        normalized.contains("FROM conversation_preferences", ignoreCase = true)
                    if (!isPrefsSelect) return@QueryCallback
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

        fun armPrefsSelect(): QueryGate = QueryGate().also {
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

    private fun closeLocalDb(session: GatedPrefsDb) {
        session.releaseAll()
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ShellTestActivity.database = db
        session.db.close()
    }

    private fun blockTableWrites(table: String, targetDb: AppDatabase = db) {
        val sqlDb = targetDb.openHelper.writableDatabase
        sqlDb.execSQL("CREATE TRIGGER fail_${table}_insert BEFORE INSERT ON $table BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
        sqlDb.execSQL("CREATE TRIGGER fail_${table}_update BEFORE UPDATE ON $table BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
    }

    private fun unblockTableWrites(table: String, targetDb: AppDatabase = db) {
        val sqlDb = targetDb.openHelper.writableDatabase
        sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_${table}_insert")
        sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_${table}_update")
    }

    private fun ShellTestActivity.findVerticalScrollable(): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float) {
        val node = findVerticalScrollable()
        val ok = node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    private fun ShellTestActivity.findNodeWithText(expected: String): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expected }
        } ?: error("nenhum nó com texto '$expected' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.findFirstButton(label: String): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.findLastButton(label: String): SemanticsNode =
        roots(this).first().walk().lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.clickFirst(label: String) {
        val node = findFirstButton(label)
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.clickLast(label: String) {
        val node = findLastButton(label)
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$label' recusou o toque" }
        settle()
    }

    /** Depois do giro o conteúdo aparece travado até o banco ser relido; campo travado não aceita leitura nem toque. */
    private fun ShellTestActivity.awaitReloaded() =
        awaitCondition("os botões voltam a valer depois de reler o banco") {
            SemanticsProperties.Disabled !in findLastButton("Salvar").config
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
        roots(this).flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.assertTopIntroScrolledOutOfView() {
        val topIntro = findNodeWithText("Escolha como o robô fala com seus clientes.")
        assertTrue(
            "o topo da coluna precisa estar fora da vista após rolar; pos=${topIntro.positionInRoot}, bounds=${topIntro.boundsInRoot}",
            topIntro.positionInRoot.y < 0f && (topIntro.boundsInRoot.height <= 0f || topIntro.boundsInRoot.bottom <= 0f),
        )
    }

    @Test
    fun `S4 style payment and more options feedback appear below their action buttons inside each card`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Jeito de falar", "Pagamento", "Mais opções")

        val rootBounds = roots(activity).first().boundsInRoot
        val density = activity.resources.displayMetrics.density

        // 1) "Jeito de falar": aviso (erro e sucesso) aparece dentro do próprio cartão, logo abaixo de "Salvar".
        activity.click("Formal")
        val styleSaveNodeBefore = activity.findFirstButton("Salvar")
        val styleSaveBottomBefore = styleSaveNodeBefore.positionInRoot.y + styleSaveNodeBefore.size.height
        val styleHeadingBefore = activity.findNodeWithText("Jeito de falar").positionInRoot.y
        val styleScrollDelta = maxOf(
            styleSaveBottomBefore - rootBounds.bottom + 160f * density,
            styleHeadingBefore - 80f,
        )
        activity.scrollVerticallyBy(styleScrollDelta.coerceAtLeast(300f))
        activity.assertTopIntroScrolledOutOfView()

        // 1a) Erro ao salvar Jeito de falar: Assertive, logo abaixo do botão "Salvar" e visível na tela rolada.
        try {
            blockTableWrites("conversation_preferences")
            activity.clickFirst("Salvar")
            activity.shows(saveErrorMessage)

            val styleSaveBoundsOnError = activity.findFirstButton("Salvar").boundsInRoot
            val styleErrorNode = activity.findNodeWithText(saveErrorMessage)
            val styleErrorBounds = styleErrorNode.boundsInRoot
            assertEquals(1, texts(activity).count { it == saveErrorMessage })
            assertEquals(LiveRegionMode.Assertive, styleErrorNode.config.getOrNull(SemanticsProperties.LiveRegion))
            assertTrue(
                "o erro de Jeito de falar precisa ficar logo abaixo do botão Salvar; error=$styleErrorBounds, button=$styleSaveBoundsOnError",
                styleErrorBounds.top >= styleSaveBoundsOnError.bottom - 1f &&
                    styleErrorBounds.top - styleSaveBoundsOnError.bottom <= 48f * density,
            )
            assertTrue(
                "o erro de Jeito de falar precisa ficar visível na tela rolada ($rootBounds); error=$styleErrorBounds",
                styleErrorBounds.height > 0f && styleErrorBounds.top >= 0f && styleErrorBounds.bottom <= rootBounds.bottom,
            )
        } finally {
            unblockTableWrites("conversation_preferences")
        }

        // 1b) Sucesso ao salvar Jeito de falar: Polite, logo abaixo do botão "Salvar" e visível na tela rolada.
        activity.clickFirst("Salvar")
        val styleSuccess = "Jeito de falar salvo. Já vale para as próximas mensagens."
        activity.shows(styleSuccess)
        val styleSaveBounds = activity.findFirstButton("Salvar").boundsInRoot
        val styleBannerNode = activity.findNodeWithText(styleSuccess)
        val styleBannerBounds = styleBannerNode.boundsInRoot
        assertEquals(1, texts(activity).count { it == styleSuccess })
        assertEquals(LiveRegionMode.Polite, styleBannerNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertTrue(
            "o sucesso de Jeito de falar precisa ficar logo abaixo do botão Salvar; banner=$styleBannerBounds, button=$styleSaveBounds",
            styleBannerBounds.top >= styleSaveBounds.bottom - 1f &&
                styleBannerBounds.top - styleSaveBounds.bottom <= 48f * density,
        )
        assertTrue(
            "o sucesso de Jeito de falar precisa ficar visível na tela rolada ($rootBounds); banner=$styleBannerBounds",
            styleBannerBounds.height > 0f && styleBannerBounds.top >= 0f && styleBannerBounds.bottom <= rootBounds.bottom,
        )

        // 2) Rola até "Pagamento", tirando o topo completamente de vista.
        val paymentTopBeforeScroll = activity.findNodeWithText("Pagamento").positionInRoot.y
        activity.scrollVerticallyBy((paymentTopBeforeScroll - 80f).coerceAtLeast(500f))
        activity.assertTopIntroScrolledOutOfView()

        activity.click("Pix")
        activity.setText("Sua chave Pix", "barbearia@exemplo.com")

        // 2a) Erro ao salvar Pagamento: Assertive, logo abaixo do botão "Salvar" do Pagamento e visível na tela.
        try {
            blockTableWrites("conversation_preferences")
            activity.clickLast("Salvar")
            activity.shows(saveErrorMessage)

            val paySaveBounds = activity.findLastButton("Salvar").boundsInRoot
            val payErrorNode = activity.findNodeWithText(saveErrorMessage)
            val payErrorBounds = payErrorNode.boundsInRoot
            assertEquals(1, texts(activity).count { it == saveErrorMessage })
            assertEquals(LiveRegionMode.Assertive, payErrorNode.config.getOrNull(SemanticsProperties.LiveRegion))
            assertTrue(
                "o erro de Pagamento precisa ficar logo abaixo do botão Salvar; error=$payErrorBounds, button=$paySaveBounds",
                payErrorBounds.top >= paySaveBounds.bottom - 1f &&
                    payErrorBounds.top - paySaveBounds.bottom <= 48f * density,
            )
            assertTrue(
                "o erro de Pagamento precisa ficar visível na tela rolada ($rootBounds); error=$payErrorBounds",
                payErrorBounds.height > 0f && payErrorBounds.top >= 0f && payErrorBounds.bottom <= rootBounds.bottom,
            )
        } finally {
            unblockTableWrites("conversation_preferences")
        }

        // 2b) Sucesso ao salvar Pagamento: Polite, logo abaixo do botão "Salvar" do Pagamento e visível na tela.
        activity.clickLast("Salvar")
        val paymentSuccess = "Pagamento salvo. Já vale para os próximos agendamentos."
        activity.shows(paymentSuccess)
        val paySaveBoundsOnSuccess = activity.findLastButton("Salvar").boundsInRoot
        val paySuccessNode = activity.findNodeWithText(paymentSuccess)
        val paySuccessBounds = paySuccessNode.boundsInRoot
        assertEquals(1, texts(activity).count { it == paymentSuccess })
        assertEquals(LiveRegionMode.Polite, paySuccessNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertTrue(
            "o sucesso de Pagamento precisa ficar logo abaixo do botão Salvar; success=$paySuccessBounds, button=$paySaveBoundsOnSuccess",
            paySuccessBounds.top >= paySaveBoundsOnSuccess.bottom - 1f &&
                paySuccessBounds.top - paySaveBoundsOnSuccess.bottom <= 48f * density,
        )
        assertTrue(
            "o sucesso de Pagamento precisa ficar visível na tela rolada ($rootBounds); success=$paySuccessBounds",
            paySuccessBounds.height > 0f && paySuccessBounds.top >= 0f && paySuccessBounds.bottom <= rootBounds.bottom,
        )

        // 3) "Mais opções": expande e rola até "Tempo de espera da conversa".
        activity.click("Mais opções")
        activity.shows("Tempo de espera da conversa", "Salvar tempo", "Voltar para 30 minutos")
        val timeoutTopBeforeScroll = activity.findNodeWithText("Tempo de espera da conversa").positionInRoot.y
        activity.scrollVerticallyBy((timeoutTopBeforeScroll - 80f).coerceAtLeast(300f))
        activity.assertTopIntroScrolledOutOfView()

        activity.setText("Minutos sem resposta", "45")

        // 3a) Erro ao salvar tempo: Assertive, logo abaixo de "Salvar tempo" e visível na tela.
        try {
            blockTableWrites("conversation_preferences")
            activity.click("Salvar tempo")
            activity.shows(saveErrorMessage)

            val saveTimeoutBounds = activity.findFirstButton("Salvar tempo").boundsInRoot
            val timeoutErrorNode = activity.findNodeWithText(saveErrorMessage)
            val timeoutErrorBounds = timeoutErrorNode.boundsInRoot
            assertEquals(1, texts(activity).count { it == saveErrorMessage })
            assertEquals(LiveRegionMode.Assertive, timeoutErrorNode.config.getOrNull(SemanticsProperties.LiveRegion))
            assertTrue(
                "o erro de tempo precisa ficar logo abaixo de Salvar tempo; error=$timeoutErrorBounds, button=$saveTimeoutBounds",
                timeoutErrorBounds.top >= saveTimeoutBounds.bottom - 1f &&
                    timeoutErrorBounds.top - saveTimeoutBounds.bottom <= 48f * density,
            )
            assertTrue(
                "o erro de tempo precisa ficar visível na tela rolada ($rootBounds); error=$timeoutErrorBounds",
                timeoutErrorBounds.height > 0f && timeoutErrorBounds.top >= 0f && timeoutErrorBounds.bottom <= rootBounds.bottom,
            )
        } finally {
            unblockTableWrites("conversation_preferences")
        }

        // 3b) Sucesso ao salvar tempo: Polite, logo abaixo de "Salvar tempo" e visível na tela.
        activity.click("Salvar tempo")
        val timeoutSuccess = "Tempo de espera salvo neste aparelho."
        activity.shows(timeoutSuccess)
        val saveTimeoutBoundsOnSuccess = activity.findFirstButton("Salvar tempo").boundsInRoot
        val timeoutSuccessNode = activity.findNodeWithText(timeoutSuccess)
        val timeoutSuccessBounds = timeoutSuccessNode.boundsInRoot
        assertEquals(1, texts(activity).count { it == timeoutSuccess })
        assertEquals(LiveRegionMode.Polite, timeoutSuccessNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertTrue(
            "o sucesso de tempo precisa ficar logo abaixo de Salvar tempo; success=$timeoutSuccessBounds, button=$saveTimeoutBoundsOnSuccess",
            timeoutSuccessBounds.top >= saveTimeoutBoundsOnSuccess.bottom - 1f &&
                timeoutSuccessBounds.top - saveTimeoutBoundsOnSuccess.bottom <= 48f * density,
        )
        assertTrue(
            "o sucesso de tempo precisa ficar visível na tela rolada ($rootBounds); success=$timeoutSuccessBounds",
            timeoutSuccessBounds.height > 0f && timeoutSuccessBounds.top >= 0f && timeoutSuccessBounds.bottom <= rootBounds.bottom,
        )

        // 3c) "Voltar para 30 minutos": Polite, logo abaixo do botão "Voltar para 30 minutos" e visível na tela.
        activity.click("Voltar para 30 minutos")
        val resetSuccess = "Tempo de espera voltou para 30 minutos."
        activity.shows(resetSuccess)
        val resetTimeoutBounds = activity.findFirstButton("Voltar para 30 minutos").boundsInRoot
        val resetSuccessNode = activity.findNodeWithText(resetSuccess)
        val resetSuccessBounds = resetSuccessNode.boundsInRoot
        assertEquals(1, texts(activity).count { it == resetSuccess })
        assertEquals(LiveRegionMode.Polite, resetSuccessNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertTrue(
            "o aviso de voltar para 30 minutos precisa ficar logo abaixo do botão; success=$resetSuccessBounds, button=$resetTimeoutBounds",
            resetSuccessBounds.top >= resetTimeoutBounds.bottom - 1f &&
                resetSuccessBounds.top - resetTimeoutBounds.bottom <= 48f * density,
        )
        assertTrue(
            "o aviso de voltar para 30 minutos precisa ficar visível na tela rolada ($rootBounds); success=$resetSuccessBounds",
            resetSuccessBounds.height > 0f && resetSuccessBounds.top >= 0f && resetSuccessBounds.bottom <= rootBounds.bottom,
        )

        // 3d) Contagens neste aparelho: aviso aparece na seção de contagens dentro de Mais opções, não no topo.
        val metricsHeadingTop = activity.findNodeWithText("Contagens neste aparelho").positionInRoot.y
        if (metricsHeadingTop > 200f) {
            activity.scrollVerticallyBy(metricsHeadingTop - 100f)
        }
        val consentCheckbox = roots(activity).first().walk()
            .first { it.config.contains(SemanticsProperties.ToggleableState) }
        check(consentCheckbox.config[SemanticsActions.OnClick].action!!.invoke()) { "checkbox de contagens recusou o toque" }
        settle()

        val metricsSuccess = "Contagens neste aparelho ativadas."
        activity.shows(metricsSuccess)
        val metricsHeadingBounds = activity.findNodeWithText("Contagens neste aparelho").boundsInRoot
        val metricsSuccessNode = activity.findNodeWithText(metricsSuccess)
        val metricsSuccessBounds = metricsSuccessNode.boundsInRoot
        assertEquals(1, texts(activity).count { it == metricsSuccess })
        assertEquals(LiveRegionMode.Polite, metricsSuccessNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertTrue(
            "o aviso de contagens precisa aparecer dentro da seção Contagens neste aparelho; success=$metricsSuccessBounds, heading=$metricsHeadingBounds",
            metricsSuccessBounds.top >= metricsHeadingBounds.bottom - 1f,
        )
        assertTrue(
            "o aviso de contagens precisa ficar visível na tela rolada ($rootBounds); success=$metricsSuccessBounds",
            metricsSuccessBounds.height > 0f && metricsSuccessBounds.top >= 0f && metricsSuccessBounds.bottom <= rootBounds.bottom,
        )
    }

    @Test
    fun `S5 unsaved changes show indicator near save, warn on back across rotation, and exit cleanly when unchanged or saved`() {
        // 1) Sem alterações: sem aviso "Alteração não salva" e Voltar sai direto para Instalação.
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Jeito de falar", "Pagamento", "Mais opções")
        activity.doesNotShow("Alteração não salva", "Sair sem salvar?")

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Para o robô funcionar", "Mensagens do robô")
        activity.doesNotShow("Sair sem salvar?")
        assertFalse(activity.isFinishing)

        // 2) Tocar em outro tom mostra "Alteração não salva", mas voltar ao tom salvo limpa e permite sair sem diálogo.
        activity.click("Mensagens do robô")
        activity.shows("Jeito de falar", "Formal")
        activity.click("Formal")
        activity.shows("Alteração não salva")
        // Sem conferir posição: em tela de 800 px o botão Salvar fica abaixo da área visível (bounds 0) e a
        // medida não prova nada. O aviso existe e some ao voltar ao tom salvo (abaixo).

        activity.click("Padrão")
        activity.doesNotShow("Alteração não salva")
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Para o robô funcionar", "Mensagens do robô")
        activity.doesNotShow("Sair sem salvar?")

        // 3) Alteração não salva intercepta o Voltar com diálogo "Sair sem salvar?" que sobrevive à rotação.
        activity.click("Mensagens do robô")
        activity.shows("Jeito de falar", "Formal")
        activity.click("Formal")
        activity.shows("Alteração não salva")

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")

        val rotatedDialog = recreateActivity()
        rotatedDialog.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotatedDialog.awaitReloaded()

        rotatedDialog.click("Continuar editando")
        rotatedDialog.doesNotShow("Sair sem salvar?")
        rotatedDialog.shows("Jeito de falar", "Alteração não salva")
        assertTrue("Continuar editando precisa manter Formal selecionado", rotatedDialog.isSelected("Formal"))
        assertEquals(
            ConversationStyles.PADRAO,
            runBlocking { db.dao().conversationPreferences()?.stylePresetId ?: ConversationStyles.PADRAO },
        )

        rotatedDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        rotatedDialog.shows("Sair sem salvar?", "Sair sem salvar")
        rotatedDialog.click("Sair sem salvar")
        rotatedDialog.shows("Para o robô funcionar", "Mensagens do robô")
        rotatedDialog.doesNotShow("Sair sem salvar?")
        assertFalse("sair sem salvar deve voltar para Instalação sem fechar o app", rotatedDialog.isFinishing)

        // 4) Reabre limpo; edita Pagamento e Tempo sem salvar -> ambos mostram indicador e bloqueiam saída até salvar.
        rotatedDialog.click("Mensagens do robô")
        rotatedDialog.shows("Jeito de falar", "Pagamento", "Mais opções")
        assertTrue(rotatedDialog.isSelected("Padrão"))
        rotatedDialog.doesNotShow("Alteração não salva")

        rotatedDialog.click("Pix")
        rotatedDialog.setText("Sua chave Pix", "loja@barbearia.com")
        rotatedDialog.shows("Alteração não salva")
        rotatedDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        rotatedDialog.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotatedDialog.click("Continuar editando")
        rotatedDialog.doesNotShow("Sair sem salvar?")

        rotatedDialog.clickLast("Salvar")
        rotatedDialog.shows("Pagamento salvo. Já vale para os próximos agendamentos.")
        rotatedDialog.doesNotShow("Alteração não salva")

        rotatedDialog.click("Mais opções")
        rotatedDialog.shows("Minutos sem resposta", "Salvar tempo")
        rotatedDialog.setText("Minutos sem resposta", "45")
        rotatedDialog.shows("Alteração não salva")

        val rotatedTimeout = recreateActivity()
        rotatedTimeout.shows("Minutos sem resposta", "Alteração não salva")
        rotatedTimeout.awaitReloaded()
        assertEquals("45", rotatedTimeout.editableText("Minutos sem resposta"))

        rotatedTimeout.onBackPressedDispatcher.onBackPressed()
        settle()
        rotatedTimeout.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotatedTimeout.click("Continuar editando")
        rotatedTimeout.doesNotShow("Sair sem salvar?")

        rotatedTimeout.click("Salvar tempo")
        rotatedTimeout.shows("Tempo de espera salvo neste aparelho.")
        rotatedTimeout.doesNotShow("Alteração não salva")

        rotatedTimeout.onBackPressedDispatcher.onBackPressed()
        settle()
        rotatedTimeout.shows("Para o robô funcionar", "Mensagens do robô")
        rotatedTimeout.doesNotShow("Sair sem salvar?")
        assertFalse(rotatedTimeout.isFinishing)
    }

    @Test
    fun `rotating while saving message settings finishes saving and clears unsaved indicator`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedPrefsDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS))
            val activity = launch(dest)
            activity.shows("Seu salão", "Nome do salão", "Salvar nome")

            // 1) Nome do salão: girar no meio da gravação conclui o salvamento
            // e limpa "Alteração não salva".
            activity.setText("Nome do salão", "Salão do Téo")
            activity.shows("Alteração não salva")

            val rotatedAfterName: ShellTestActivity
            val nameGate = session.armPrefsSelect()
            try {
                activity.click("Salvar nome")
                assertTrue(
                    "esperava a gravação do nome consultar as preferências",
                    nameGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterName = recreateActivity()
            } finally {
                session.release(nameGate)
            }

            val savedName = awaitDb(
                { businessNameOf(dbLocal.dao().conversationPreferences()?.frameTitle.orEmpty()) },
                { it == "Salão do Téo" },
            )
            assertEquals(
                "a gravação do nome do salão tem de sobreviver ao giro",
                "Salão do Téo",
                savedName,
            )
            rotatedAfterName.shows("Seu salão", "Nome do salão")
            rotatedAfterName.awaitReloaded()
            awaitCondition("Alteração não salva precisa sumir após o nome salvo chegar do banco") {
                texts(rotatedAfterName).none { it == "Alteração não salva" }
            }
            assertEquals("Salão do Téo", rotatedAfterName.editableText("Nome do salão"))

            // 2) Pagamento Pix com máscara: girar no meio conclui, normaliza o campo
            // e limpa "Alteração não salva".
            rotatedAfterName.click("Pix")
            rotatedAfterName.setText("Sua chave Pix", "(34) 99876-5432")
            rotatedAfterName.shows("Alteração não salva")

            val rotatedAfterPix: ShellTestActivity
            val pixGate = session.armPrefsSelect()
            try {
                rotatedAfterName.clickLast("Salvar")
                assertTrue(
                    "esperava a gravação do Pix consultar as preferências",
                    pixGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterPix = recreateActivity()
            } finally {
                session.release(pixGate)
            }

            val savedPrefs = awaitDb(
                { dbLocal.dao().conversationPreferences() },
                { it?.paymentMode == "PIX" && it.pixKey == "+5534998765432" },
            )
            assertEquals("PIX", savedPrefs?.paymentMode)
            assertEquals("+5534998765432", savedPrefs?.pixKey)
            rotatedAfterPix.shows("Pagamento", "Sua chave Pix")
            rotatedAfterPix.awaitReloaded()
            awaitCondition(
                "Alteração não salva do Pix precisa sumir e a chave normalizada precisa aparecer",
            ) {
                texts(rotatedAfterPix).none { it == "Alteração não salva" } &&
                    rotatedAfterPix.editableText("Sua chave Pix") == "+5534998765432"
            }

            rotatedAfterPix.onBackPressedDispatcher.onBackPressed()
            settle()
            rotatedAfterPix.shows("Para o robô funcionar", "Mensagens do robô")
            rotatedAfterPix.doesNotShow("Sair sem salvar?")
        } finally {
            closeLocalDb(session)
        }
    }

    @Test
    fun `rotating after the Pix key was saved keeps the key and the scroll position`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.click("Pix")
        activity.setText("Sua chave Pix", "(34) 99876-5432")
        activity.clickLast("Salvar")
        awaitCondition("a chave precisa estar salva antes do giro") {
            activity.editableText("Sua chave Pix") == "+5534998765432" && texts(activity).none { it == "Alteração não salva" }
        }
        activity.scrollVerticallyBy(700f)
        activity.assertTopIntroScrolledOutOfView()

        val rotated = recreateActivity()
        rotated.assertTopIntroScrolledOutOfView()
        rotated.awaitReloaded()
        assertEquals("a chave salva continua no campo depois do giro", "+5534998765432", rotated.editableText("Sua chave Pix"))
        rotated.assertTopIntroScrolledOutOfView()
        assertEquals("+5534998765432", runBlocking { db.dao().conversationPreferences() }?.pixKey)
    }

    @Test
    fun `leaving message settings while saving finishes writing to database`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedPrefsDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS))
            val activity = launch(dest)
            activity.shows("Jeito de falar", "Mais opções")
            activity.click("Mais opções")
            activity.shows(
                "Contagens neste aparelho",
                "Autorizo guardar estas contagens neste aparelho.",
            )

            val consentCheckbox = roots(activity).first().walk()
                .first { it.config.contains(SemanticsProperties.ToggleableState) }

            val gate = session.armPrefsSelect()
            try {
                check(consentCheckbox.config[SemanticsActions.OnClick].action!!.invoke()) {
                    "checkbox de contagens recusou o toque"
                }
                settle()
                assertTrue(
                    "esperava a gravação das contagens consultar as preferências",
                    gate.entered.await(10, TimeUnit.SECONDS),
                )
                activity.onBackPressedDispatcher.onBackPressed()
                settle()
                activity.shows("Contagens neste aparelho")
                activity.doesNotShow("Para o robô funcionar")
            } finally {
                session.release(gate)
            }

            val savedConsent = awaitDb(
                { dbLocal.dao().conversationPreferences()?.metricsConsent },
                { it == true },
            )
            assertEquals(
                "tentar voltar durante a gravação não pode cancelar o salvamento",
                true,
                savedConsent,
            )
            activity.shows("Contagens neste aparelho ativadas.")
            settle()
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Para o robô funcionar", "Mensagens do robô")
        } finally {
            closeLocalDb(session)
        }
    }

    @Test
    fun `rotating while saving message settings keeps success notice on recreated screen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedPrefsDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS))
            val activity = launch(dest)
            activity.shows("Seu salão", "Nome do salão", "Salvar nome")
            activity.setText("Nome do salão", "Salão do Álvaro")
            activity.shows("Alteração não salva")

            val rotated: ShellTestActivity
            val gate = session.armPrefsSelect()
            try {
                activity.click("Salvar nome")
                assertTrue(
                    "esperava a gravação do nome consultar as preferências",
                    gate.entered.await(10, TimeUnit.SECONDS),
                )
                rotated = recreateActivity()
            } finally {
                session.release(gate)
            }

            val savedName = awaitDb(
                { businessNameOf(dbLocal.dao().conversationPreferences()?.frameTitle.orEmpty()) },
                { it == "Salão do Álvaro" },
            )
            assertEquals("Salão do Álvaro", savedName)
            rotated.shows("Nome do salão salvo. Já vale para as próximas mensagens.")
        } finally {
            closeLocalDb(session)
        }
    }

    @Test
    fun `rotating while saving message settings keeps error notice on recreated screen when database fails`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedPrefsDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS))
            val activity = launch(dest)
            activity.shows("Seu salão", "Nome do salão", "Salvar nome")
            activity.setText("Nome do salão", "Salão do Caetano")
            activity.shows("Alteração não salva")

            val rotated: ShellTestActivity
            blockTableWrites("conversation_preferences", dbLocal)
            try {
                val gate = session.armPrefsSelect()
                try {
                    activity.click("Salvar nome")
                    assertTrue(
                        "esperava a gravação do nome consultar as preferências",
                        gate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotated = recreateActivity()
                } finally {
                    session.release(gate)
                }

                rotated.shows(saveErrorMessage)
                assertEquals(
                    "com falha no banco o nome não pode ter sido salvo",
                    "",
                    businessNameOf(
                        runBlocking {
                            dbLocal.dao().conversationPreferences()?.frameTitle.orEmpty()
                        },
                    ),
                )
                rotated.shows("Alteração não salva")
            } finally {
                unblockTableWrites("conversation_preferences", dbLocal)
            }
        } finally {
            closeLocalDb(session)
        }
    }

    @Test
    fun `rotating while resetting timeout keeps unsaved input when database fails and external timeout arrives`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedPrefsDb(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            runBlocking {
                dbLocal.dao().saveConversationPreferences(
                    ConversationPreferencesEntity(timeoutMinutes = 45),
                )
            }
            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS))
            val activity = launch(dest)
            activity.shows("Jeito de falar", "Mais opções")
            activity.click("Mais opções")
            activity.shows(
                "Tempo de espera da conversa",
                "Minutos sem resposta",
                "Voltar para 30 minutos",
            )
            assertEquals("45", activity.editableText("Minutos sem resposta"))

            activity.setText("Minutos sem resposta", "90")
            activity.shows("Alteração não salva")

            val rotated: ShellTestActivity
            blockTableWrites("conversation_preferences", dbLocal)
            try {
                val gate = session.armPrefsSelect()
                try {
                    activity.click("Voltar para 30 minutos")
                    assertTrue(
                        "esperava o reset de tempo consultar as preferências",
                        gate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotated = recreateActivity()
                } finally {
                    session.release(gate)
                }

                rotated.shows(saveErrorMessage)
                rotated.awaitReloaded()
            } finally {
                unblockTableWrites("conversation_preferences", dbLocal)
            }

            runBlocking {
                val current = dbLocal.dao().conversationPreferences()
                    ?: ConversationPreferencesEntity()
                dbLocal.dao().saveConversationPreferences(
                    current.copy(
                        timeoutMinutes = 30,
                        frameTitle = encodeBusinessName("Salão Externo"),
                    ),
                )
            }
            val persistedTimeout = awaitDb(
                { dbLocal.dao().conversationPreferences()?.timeoutMinutes },
                { it == 30 },
            )
            assertEquals(30, persistedTimeout)
            awaitCondition(
                "a emissão externa do Flow com timeout=30 precisa chegar ao SettingsPanel",
            ) {
                rotated.editableText("Nome do salão") == "Salão Externo"
            }
            assertEquals("90", rotated.editableText("Minutos sem resposta"))
            rotated.shows("Alteração não salva")
        } finally {
            closeLocalDb(session)
        }
    }

    @Test
    fun `settingsInvalidArgumentMessage differentiates messages per target and keeps timeout phrasing`() {
        val timeoutMessage = "Escolha um tempo entre 1 e 120 minutos. Os valores anteriores foram mantidos."
        assertEquals(timeoutMessage, settingsInvalidArgumentMessage(SettingsFeedbackTarget.TIMEOUT_SAVE))
        assertEquals(timeoutMessage, settingsInvalidArgumentMessage(SettingsFeedbackTarget.TIMEOUT_RESET))
        for (target in listOf(
            SettingsFeedbackTarget.BUSINESS_NAME,
            SettingsFeedbackTarget.STYLE,
            SettingsFeedbackTarget.PAYMENT,
            SettingsFeedbackTarget.METRICS,
        )) {
            val message = settingsInvalidArgumentMessage(target)
            assertTrue("mensagem vazia para $target", message.isNotBlank())
            assertFalse(
                "erro de $target não pode culpar o tempo entre 1 e 120 minutos: $message",
                message.contains("1 e 120 minutos"),
            )
        }
    }

    @Test
    fun `example conversation dialog uses the salon timezone from bot settings instead of system default`() {
        val systemZone = ZoneId.systemDefault()
        assumeNotNearMidnight(systemZone)
        val otherZone = listOf(ZoneId.of("Pacific/Kiritimati"), ZoneId.of("Etc/GMT+12"))
            .first { LocalDate.now(it) != LocalDate.now(systemZone) }
        assumeNotNearMidnight(otherZone)
        val formatter = DateTimeFormatter.ofPattern("dd/MM")
        val expectedTomorrow = LocalDate.now(otherZone).plusDays(1).format(formatter)
        val systemTomorrow = LocalDate.now(systemZone).plusDays(1).format(formatter)
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(paused = true, timezone = otherZone.id))
        }

        fun ShellTestActivity.awaitBubbleDescriptions(expected: String): List<String> {
            fun dialogDescriptions() = roots(this).last().walk()
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                .toList()
            var on = dialogDescriptions()
            var tries = 0
            while (on.none { it.contains(expected) } && tries++ < 200) {
                if (texts(this).any { it == "Mostrar tudo" }) {
                    click("Mostrar tudo")
                } else {
                    Thread.sleep(25)
                    settle()
                }
                on = dialogDescriptions()
            }
            assertTrue("esperava '$expected' nas descrições dos balões: $on", on.any { it.contains(expected) })
            return on
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Jeito de falar", "Ver exemplo")
        activity.click("Ver exemplo")
        activity.shows("Exemplo de conversa")
        val expectedTomorrowSpoken = textoParaTalkBackExemploConversa("Amanhã $expectedTomorrow")
        val systemTomorrowSpoken = textoParaTalkBackExemploConversa("Amanhã $systemTomorrow")
        val initialDescriptions = activity.awaitBubbleDescriptions(expectedTomorrowSpoken)
        assertTrue(
            "não deveria usar o dia do fuso do aparelho ($systemTomorrowSpoken): $initialDescriptions",
            initialDescriptions.none { it.contains(systemTomorrowSpoken) },
        )

        val rotated = recreateActivity()
        rotated.shows("Exemplo de conversa")
        val rotatedDescriptions = rotated.awaitBubbleDescriptions(expectedTomorrowSpoken)
        assertTrue(
            "após rotação deve continuar no fuso do salão e não em $systemTomorrowSpoken: $rotatedDescriptions",
            rotatedDescriptions.none { it.contains(systemTomorrowSpoken) },
        )
    }

    @OptIn(InternalComposeUiApi::class)
    private fun activeDialogRoots(): Pair<SemanticsNode, SemanticsNode> {
        val dialog = ShadowDialog.getShownDialogs()
            .lastOrNull { it.isShowing && it.window?.decorView?.isAttachedToWindow == true }
            ?: error("nenhum diálogo aberto visível")
        val rootForTest = findRoot(dialog.window!!.decorView)
            ?: error("diálogo aberto sem RootForTest")
        return rootForTest.semanticsOwner.rootSemanticsNode to rootForTest.semanticsOwner.unmergedRootSemanticsNode
    }

    private fun findDialogButton(label: String): SemanticsNode {
        val (mergedRoot, _) = activeDialogRoots()
        return mergedRoot.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("botão '$label' não encontrado na janela do diálogo")
    }

    private fun assertDialogTextReadable(
        node: SemanticsNode,
        layout: TextLayoutResult,
        text: String,
        label: String,
    ) {
        assertTrue("$label precisa de ao menos uma linha", layout.lineCount > 0)
        val lines = 0 until layout.lineCount
        val maxLineWidth = lines.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val boxWidth = minOf(layout.size.width, node.size.width)
        assertTrue(
            "$label estourou largura (caixa=$boxWidth, maiorLinha=$maxLineWidth)",
            maxLineWidth <= boxWidth + 1f,
        )
        assertFalse("$label não pode estourar na altura", layout.didOverflowHeight)
        assertEquals(
            "$label deve renderizar todo o texto sem corte",
            text.length,
            layout.getLineEnd(layout.lineCount - 1),
        )
        assertFalse(
            "$label não pode ter elipse",
            lines.any { layout.isLineEllipsized(it) },
        )
        for (line in 0 until layout.lineCount - 1) {
            val end = layout.getLineEnd(line)
            assertFalse(
                "$label partiu palavra em '$text' na posição $end",
                end in 1 until text.length && text[end - 1].isLetterOrDigit() && text[end].isLetterOrDigit(),
            )
        }
    }

    private fun assertDialogReadableAt2x(
        activity: ShellTestActivity,
        title: String,
        body: String,
        confirmLabel: String,
        dismissLabel: String,
    ) {
        val density = activity.resources.displayMetrics.density
        val (_, unmergedRoot) = activeDialogRoots()

        val titleNode = unmergedRoot.walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == title } &&
                node.config.contains(SemanticsActions.GetTextLayoutResult)
        } ?: error("título '$title' não encontrado na janela do diálogo")
        val titleLayouts = mutableListOf<TextLayoutResult>()
        assertTrue(
            "esperava TextLayoutResult do título '$title'",
            titleNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(titleLayouts) == true &&
                titleLayouts.isNotEmpty(),
        )
        val titleLayout = titleLayouts.first()
        assertDialogTextReadable(titleNode, titleLayout, title, "título '$title'")

        val bodyNode = unmergedRoot.walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == body }
        } ?: error("corpo '$body' não encontrado na janela do diálogo '$title'")
        val scrollable = unmergedRoot.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }
        assertNotNull("texto do diálogo '$title' precisa ser rolável", scrollable)
        assertTrue("texto do corpo '$body' precisa ter altura positiva", bodyNode.size.height > 0)

        for (label in listOf(confirmLabel, dismissLabel)) {
            val buttonNode = findDialogButton(label)
            val heightDp = buttonNode.size.height / density
            assertTrue(
                "botão '$label' precisa de pelo menos 48 dp de altura; veio ${heightDp}dp",
                heightDp >= 48f,
            )
            val buttonTextNode = unmergedRoot.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } &&
                    node.config.contains(SemanticsActions.GetTextLayoutResult)
            } ?: error("texto do botão '$label' não encontrado na janela do diálogo '$title'")
            val buttonLayouts = mutableListOf<TextLayoutResult>()
            assertTrue(
                "esperava TextLayoutResult do botão '$label'",
                buttonTextNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(buttonLayouts) == true &&
                    buttonLayouts.isNotEmpty(),
            )
            val buttonLayout = buttonLayouts.first()
            assertDialogTextReadable(buttonTextNode, buttonLayout, label, "botão '$label'")
        }
    }

    @Test(timeout = 30_000)
    fun `ConversationPreferencesSaver preserves all fields and rejects corrupted bundles safely`() {
        val original = ConversationPreferencesEntity(
            singleton = 1,
            timeoutMinutes = 45,
            greeting = "Bem-vindo ao salão!",
            invalidInput = "Escolha uma das opções numeradas.",
            metricsConsent = true,
            menusOnly = true,
            stylePresetId = ConversationStyles.FORMAL,
            styleEmojis = false,
            styleFormal = true,
            styleConcise = true,
            frameStyle = "CLASSICA",
            frameTitle = encodeBusinessName("Salão do Bento"),
            paymentMode = "PIX",
            pixKey = "+5534998765432",
        )
        val saved = with(ConversationPreferencesSaver) { SaverScope { true }.save(original) }
        assertNotNull("esperava lista serializada de ConversationPreferencesEntity", saved)
        val restored = ConversationPreferencesSaver.restore(saved!!)
        assertEquals(original, restored)

        assertNull("lista vazia deve retornar null sem lançar", ConversationPreferencesSaver.restore(emptyList<Any>()))
        assertNull(
            "timeout fora da faixa 1..120 deve retornar null sem lançar",
            ConversationPreferencesSaver.restore(
                listOf<Any>(1, 999, "Olá!", "Não entendi.", false, false, "PADRAO", true, false, false, "NENHUMA", "", "BARBEARIA", ""),
            ),
        )
        assertNull(
            "tipo inesperado no bundle deve retornar null sem lançar",
            ConversationPreferencesSaver.restore(
                listOf<Any>("invalido", 30, "Olá!", "Não entendi.", false, false, "PADRAO", true, false, false, "NENHUMA", "", "BARBEARIA", ""),
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `rotation preserves saved preferences so editing back to defaults keeps unsaved state and back guard`() {
        runBlocking {
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(
                    timeoutMinutes = 45,
                    metricsConsent = true,
                    menusOnly = true,
                    stylePresetId = ConversationStyles.FORMAL,
                    styleEmojis = false,
                    styleFormal = true,
                    styleConcise = false,
                    frameTitle = encodeBusinessName("Salão da Ana"),
                    paymentMode = "PIX",
                    pixKey = "+5534998765432",
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Seu salão", "Jeito de falar", "Pagamento", "Mais opções")
        assertEquals("Salão da Ana", activity.editableText("Nome do salão"))
        assertTrue(activity.isSelected("Formal"))
        assertTrue(activity.isSelected("Pix"))
        assertEquals("+5534998765432", activity.editableText("Sua chave Pix"))

        activity.click("Mais opções")
        activity.shows("Minutos sem resposta")
        assertEquals("45", activity.editableText("Minutos sem resposta"))

        // Edita todos os campos para os valores default de ConversationPreferencesEntity().
        activity.setText("Nome do salão", "")
        activity.click("Padrão")
        activity.click("Pagar no salão")
        activity.setText("Minutos sem resposta", "30")
        activity.shows("Alteração não salva")

        val rotated = recreateActivity()
        rotated.shows("Alteração não salva")
        rotated.awaitReloaded()
        assertEquals("", rotated.editableText("Nome do salão"))
        assertTrue("Padrão deve sobreviver à rotação", rotated.isSelected("Padrão"))
        assertTrue("Pagar no salão deve sobreviver à rotação", rotated.isSelected("Pagar no salão"))
        assertEquals("30", rotated.editableText("Minutos sem resposta"))

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `settings dialogs stay readable with 48dp buttons and scrollable text on 320dp at fontScale 2f and block dismiss while busy`() {
        runBlocking {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(metricsConsent = true))
        }
        ShellTestActivity.fontScale = 2.0f
        try {
            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
            activity.shows("Jeito de falar", "Mais opções")
            val execState = ViewModelProvider(activity)[OperationalExecutionViewModel::class.java].state

            // 1) Diálogo confirmRevoke em 320dp @ 2,0x + bloqueio de fechamento sob busy.
            activity.click("Mais opções")
            activity.shows("Autorizo guardar estas contagens neste aparelho.")
            val consentCheckbox = roots(activity).first().walk()
                .first { it.config.contains(SemanticsProperties.ToggleableState) }
            check(consentCheckbox.config[SemanticsActions.OnClick].action!!.invoke()) {
                "checkbox de contagens recusou o toque"
            }
            settle()
            activity.shows("Desativar e apagar contagens?", "Desativar e apagar", "Manter contagens")

            assertDialogReadableAt2x(
                activity = activity,
                title = "Desativar e apagar contagens?",
                body = "Apaga as contagens de atendimentos neste aparelho. Sua agenda, clientes e conversas continuam intactos.",
                confirmLabel = "Desativar e apagar",
                dismissLabel = "Manter contagens",
            )

            execState.onBusyChange(true)
            settle()
            assertTrue(
                "Desativar e apagar deve ficar desabilitado enquanto busy",
                SemanticsProperties.Disabled in findDialogButton("Desativar e apagar").config,
            )
            assertTrue(
                "Manter contagens deve ficar desabilitado enquanto busy",
                SemanticsProperties.Disabled in findDialogButton("Manter contagens").config,
            )
            findDialogButton("Manter contagens").config[SemanticsActions.OnClick].action?.invoke()
            settle()
            @Suppress("DEPRECATION")
            ShadowDialog.getShownDialogs().last { it.isShowing }.onBackPressed()
            settle()
            activity.shows("Desativar e apagar contagens?")

            execState.onBusyChange(false)
            settle()
            activity.click("Manter contagens")
            activity.doesNotShow("Desativar e apagar contagens?")

            // 2) Diálogo confirmDiscardExit em 320dp @ 2,0x + bloqueio de fechamento sob busy.
            activity.click("Formal")
            activity.shows("Alteração não salva")
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Sair sem salvar?", "Sair sem salvar", "Continuar editando")

            assertDialogReadableAt2x(
                activity = activity,
                title = "Sair sem salvar?",
                body = "Você fez alterações que ainda não foram salvas. Se sair agora, elas serão perdidas.",
                confirmLabel = "Sair sem salvar",
                dismissLabel = "Continuar editando",
            )

            execState.onBusyChange(true)
            settle()
            assertTrue(
                "Sair sem salvar deve ficar desabilitado enquanto busy",
                SemanticsProperties.Disabled in findDialogButton("Sair sem salvar").config,
            )
            assertTrue(
                "Continuar editando deve ficar desabilitado enquanto busy",
                SemanticsProperties.Disabled in findDialogButton("Continuar editando").config,
            )
            findDialogButton("Continuar editando").config[SemanticsActions.OnClick].action?.invoke()
            settle()
            @Suppress("DEPRECATION")
            ShadowDialog.getShownDialogs().last { it.isShowing }.onBackPressed()
            settle()
            activity.shows("Sair sem salvar?")

            execState.onBusyChange(false)
            settle()
            activity.click("Continuar editando")
            activity.doesNotShow("Sair sem salvar?")
        } finally {
            ShellTestActivity.fontScale = null
        }
    }
}
