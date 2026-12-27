package com.barberflow.app.mensagens

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.businessNameOf
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.ShellHarness
import com.barberflow.app.ui.ShellTestActivity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class BusinessNameScreenTest : ShellHarness() {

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

    @Test
    fun `save business name in screen persists to db preserves other preferences shows on reopen and appears in example`() {
        runBlocking {
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(
                    timeoutMinutes = 45,
                    stylePresetId = ConversationStyles.FORMAL,
                    styleEmojis = false,
                    styleFormal = true,
                    paymentMode = "PIX",
                    pixKey = "barbearia@exemplo.com",
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows(
            "Seu salão",
            "O nome aparece no começo da mensagem de boas-vindas do robô. Deixe vazio para não mostrar.",
            "Nome do salão",
            "Exemplo: Salão da Ana",
            "Salvar nome",
        )
        assertEquals("", activity.editableText("Nome do salão"))

        activity.setText("Nome do salão", "Salão da Ana")
        activity.shows("Alteração não salva")
        activity.click("Salvar nome")
        activity.shows("Nome do salão salvo. Já vale para as próximas mensagens.")
        activity.doesNotShow("Alteração não salva")

        val saved = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { businessNameOf(it?.frameTitle ?: "") == "Salão da Ana" },
        )
        assertEquals("Salão da Ana", businessNameOf(saved?.frameTitle ?: ""))
        assertEquals(45, saved?.timeoutMinutes)
        assertEquals(ConversationStyles.FORMAL, saved?.stylePresetId)
        assertEquals("PIX", saved?.paymentMode)
        assertEquals("barbearia@exemplo.com", saved?.pixKey)

        val reopened = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        reopened.shows("Seu salão", "Nome do salão", "Salvar nome")
        assertEquals("Salão da Ana", reopened.editableText("Nome do salão"))

        reopened.click("Ver exemplo")
        reopened.shows("Exemplo de conversa")
        if (texts(reopened).any { it == "Mostrar tudo" }) {
            reopened.click("Mostrar tudo")
        }
        val dialogTexts = roots(reopened).last().walk()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            .joinToString("\n")
        assertTrue(
            "Exemplo deve mostrar o nome do salão no começo das boas-vindas:\n$dialogTexts",
            dialogTexts.contains("Salão da Ana\nOlá! Que bom ter você no nosso salão."),
        )
        reopened.click("Fechar")
    }

    @Test
    fun `typing caps at 59 unsaved business name triggers exit dialog and clearing saves empty`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Seu salão", "Nome do salão", "Salvar nome")

        activity.setText("Nome do salão", "a".repeat(65))
        assertEquals("a".repeat(59), activity.editableText("Nome do salão"))
        activity.shows("Alteração não salva")

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")

        activity.setText("Nome do salão", "*Zé*  Barber  ")
        activity.click("Salvar nome")
        activity.shows("Nome do salão salvo. Já vale para as próximas mensagens.")
        assertEquals("Zé Barber", activity.editableText("Nome do salão"))
        val savedNormalized = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { businessNameOf(it?.frameTitle ?: "") == "Zé Barber" },
        )
        assertEquals("Zé Barber", businessNameOf(savedNormalized?.frameTitle ?: ""))

        activity.setText("Nome do salão", "")
        activity.shows("Alteração não salva")
        activity.click("Salvar nome")
        activity.shows("Nome do salão removido. Não aparece mais nas boas-vindas.")
        activity.doesNotShow("Alteração não salva")
        val cleared = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { businessNameOf(it?.frameTitle ?: "") == "" },
        )
        assertEquals("", businessNameOf(cleared?.frameTitle ?: ""))

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Para o robô funcionar", "Mensagens do robô")
        activity.doesNotShow("Sair sem salvar?")
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `typing at 59 char limit drops trailing emoji instead of leaving broken surrogate half`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Seu salão", "Nome do salão")

        val barberPole = "\uD83D\uDC88"
        activity.setText("Nome do salão", "a".repeat(58) + barberPole)
        val cut = activity.editableText("Nome do salão")
        assertEquals("a".repeat(58), cut)
        assertFalse("não pode sobrar metade de par substituto no campo", cut.any { it.isSurrogate() })

        activity.setText("Nome do salão", "a".repeat(57) + barberPole)
        assertEquals("a".repeat(57) + barberPole, activity.editableText("Nome do salão"))
    }

    @Test
    fun `typing at 59 char limit preserves zwj flag skin tone combining mark and variation selector`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Seu salão", "Nome do salão")

        // 1) ZWJ: 👨 + ZWJ + 💈 (5 UTF-16) em 56 + 5 = 61 -> volta para 56
        activity.setText("Nome do salão", "a".repeat(56) + "👨\u200D💈")
        assertEquals("a".repeat(56), activity.editableText("Nome do salão"))

        // 2) Bandeira (Regional Indicator pair): 🇧🇷 (4 UTF-16) em 57 + 4 = 61 -> volta para 57
        activity.setText("Nome do salão", "a".repeat(57) + "🇧🇷")
        assertEquals("a".repeat(57), activity.editableText("Nome do salão"))

        // 3) Tom de pele: 👩🏽 (4 UTF-16) em 57 + 4 = 61 -> volta para 57
        activity.setText("Nome do salão", "a".repeat(57) + "👩🏽")
        assertEquals("a".repeat(57), activity.editableText("Nome do salão"))

        // 4) Marca combinante NFD: e + U+0301 (2 UTF-16) em 58 + 2 = 60 -> volta para 58
        activity.setText("Nome do salão", "a".repeat(58) + "e\u0301")
        assertEquals("a".repeat(58), activity.editableText("Nome do salão"))

        // 5) Seletor de variação: ✂️ (2 UTF-16) em 58 + 2 = 60 -> volta para 58
        activity.setText("Nome do salão", "a".repeat(58) + "✂️")
        assertEquals("a".repeat(58), activity.editableText("Nome do salão"))

        // Cabe inteiro dentro do limite de 59 UTF-16
        val inteiro = "Salão 👨\u200D💈 🇧🇷 👩🏽 e\u0301 ✂️"
        activity.setText("Nome do salão", inteiro)
        assertEquals(inteiro, activity.editableText("Nome do salão"))

        val exato59 = "a".repeat(54) + "👨\u200D💈"
        activity.setText("Nome do salão", exato59)
        assertEquals(exato59, activity.editableText("Nome do salão"))

        // ZWJ repetido com letras não pode apagar o nome anterior
        activity.setText("Nome do salão", "Salão" + "\u200Da".repeat(30))
        assertEquals("Salão" + "\u200Da".repeat(26) + "\u200D", activity.editableText("Nome do salão"))

        // ZWJ antes de bandeira não pode partir a bandeira ao meio
        activity.setText("Nome do salão", "\u200D🇧🇷")
        assertEquals("\u200D🇧🇷", activity.editableText("Nome do salão"))
        activity.setText("Nome do salão", "a".repeat(56) + "\u200D🇧🇷")
        assertEquals("a".repeat(56) + "\u200D", activity.editableText("Nome do salão"))

        // ZWNJ (U+200C) acompanha o cluster anterior e cai inteiro se passar de 59
        activity.setText("Nome do salão", "a".repeat(58) + "e\u200C")
        assertEquals("a".repeat(58), activity.editableText("Nome do salão"))

        // High surrogate isolado exatamente em 59 UTF-16 não pode sobrar no campo
        activity.setText("Nome do salão", "a".repeat(58) + "\uD83D")
        assertEquals("a".repeat(58), activity.editableText("Nome do salão"))
    }
}
