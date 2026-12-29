package com.barberflow.app.mensagens

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.ConversationMetricsEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.MessageTemplateEntity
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
class MensagensScreenTest : ShellHarness() {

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

    private fun bubbleDescriptions(activity: ShellTestActivity): List<String> =
        roots(activity).last().walk()
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            .toList()

    private fun ShellTestActivity.showsInBubbles(vararg expected: String) {
        var on = bubbleDescriptions(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 200) {
            Thread.sleep(25)
            settle()
            on = bubbleDescriptions(this)
        }
        for (text in expected) assertTrue("esperava '$text' nos balões; tem: $on", on.any { it.contains(text) })
    }

    private fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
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

    private fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    @Test
    fun `mensagens screen shows only the four presets ver exemplo and salvar and saves preset with menusOnly true`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows(
            "Mensagens do robô",
            "Escolha como o robô fala com seus clientes.",
            "Jeito de falar",
            "Tom das respostas",
            "Padrão",
            "Formal",
            "Descontraído",
            "Curto e direto",
            "Ver exemplo",
            "Salvar",
            "Mais opções",
        )

        val initialTexts = texts(activity).joinToString("\n")
        assertFalse("Personalizar detalhes não deve aparecer", initialTexts.contains("Personalizar detalhes"))
        assertFalse("Como o cliente responde não deve aparecer", initialTexts.contains("Como o cliente responde"))
        assertFalse("Números ou texto livre não deve aparecer", initialTexts.contains("Números ou texto livre"))
        assertFalse("Somente números não deve aparecer como opção", initialTexts.contains("Somente números"))
        assertFalse("Como fica no WhatsApp não deve aparecer", initialTexts.contains("Como fica no WhatsApp"))
        assertFalse("Mensagens do atendimento não deve aparecer", initialTexts.contains("Mensagens do atendimento"))
        assertFalse("Lista editável Boas-vindas não deve aparecer", initialTexts.contains("Boas-vindas"))
        assertFalse("Lista editável Quando não entende não deve aparecer", initialTexts.contains("Quando não entende"))
        assertFalse("Mais opções deve começar recolhido", initialTexts.contains("Tempo de espera da conversa"))
        assertFalse("Contagens devem começar recolhidas", initialTexts.contains("Contagens neste aparelho"))
        assertFalse("Não deve vazar chave técnica greeting", initialTexts.contains("greeting"))
        assertFalse("Não deve exibir jargão antigo Preset de atendimento", initialTexts.contains("Preset de atendimento"))

        activity.click("Formal")
        activity.click("Salvar")
        activity.shows("Jeito de falar salvo. Já vale para as próximas mensagens.")

        val savedPrefs = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { it?.stylePresetId == ConversationStyles.FORMAL && it.menusOnly },
        )
        assertEquals(ConversationStyles.FORMAL, savedPrefs?.stylePresetId)
        assertEquals(true, savedPrefs?.menusOnly)
        assertEquals(true, savedPrefs?.styleFormal)
        assertEquals(false, savedPrefs?.styleEmojis)
        assertEquals(false, savedPrefs?.styleConcise)

        activity.click("Mais opções")
        activity.shows("Tempo de espera da conversa", "Contagens neste aparelho", "Salvar tempo")
    }

    @Test
    fun `legacy personalizado preference selects padrao ignores edited templates in example and saves padrao with menusOnly true`() {
        runBlocking {
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(
                    menusOnly = false,
                    stylePresetId = ConversationStyles.PERSONALIZADO,
                    styleEmojis = false,
                    styleFormal = true,
                    styleConcise = true,
                    greeting = "Saudação antiga da v6",
                ),
            )
            db.templates().save(MessageTemplateEntity("greeting", "Texto editado antigo que não deve aparecer"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Jeito de falar", "Padrão", "Formal", "Descontraído", "Curto e direto", "Ver exemplo", "Salvar")
        assertTrue("PERSONALIZADO gravado deve selecionar Padrão", activity.isSelected("Padrão"))
        assertFalse("Formal não deve estar selecionado", activity.isSelected("Formal"))
        activity.doesNotShow("Personalizar detalhes", "Personalizado")

        activity.click("Ver exemplo")
        activity.shows("Seu cliente", "online", "Exemplo de conversa", "Usar este estilo", "Fechar")
        if (texts(activity).any { it == "Mostrar tudo" }) {
            activity.click("Mostrar tudo")
        }
        activity.doesNotShow("Personalizado")
        val dialogTexts = bubbleDescriptions(activity).joinToString("\n")
        assertTrue("Exemplo deve usar saudação do Padrão", dialogTexts.contains("Que bom ter você por aqui"))
        assertTrue("Exemplo deve usar confirmação do Padrão", dialogTexts.contains("✅ Horário confirmado"))
        assertFalse("Exemplo não deve usar texto do Formal", dialogTexts.contains("Que bom ter você no nosso salão"))
        assertFalse("Exemplo não deve usar texto do Curto e direto", dialogTexts.contains("Confirmado! Até lá."))
        assertTrue("Exemplo deve mostrar modo somente números", dialogTexts.contains("0️⃣ Menu principal"))
        assertFalse("Exemplo não deve usar texto editado salvo", dialogTexts.contains("Texto editado antigo que não deve aparecer"))
        assertFalse("Exemplo não deve usar texto legado", dialogTexts.contains("Saudação antiga da v6"))
        assertFalse("Exemplo não deve pedir texto livre confirmar", dialogTexts.contains("Digite confirmar para concluir"))

        activity.click("Fechar")
        activity.doesNotShow("Exemplo de conversa")

        activity.click("Salvar")
        activity.shows("Jeito de falar salvo. Já vale para as próximas mensagens.")

        val savedPrefs = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { it?.stylePresetId == ConversationStyles.PADRAO && it.menusOnly },
        )
        assertEquals(ConversationStyles.PADRAO, savedPrefs?.stylePresetId)
        assertEquals(true, savedPrefs?.menusOnly)
        assertEquals(true, savedPrefs?.styleEmojis)
        assertEquals(false, savedPrefs?.styleFormal)
        assertEquals(false, savedPrefs?.styleConcise)
        assertEquals(
            "Texto editado antigo que não deve aparecer",
            runBlocking { db.templates().get("greeting")?.body },
        )
    }

    @Test
    fun `ver exemplo opens whatsapp conversation switches style and usar este estilo saves it with menusOnly true`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Jeito de falar", "Ver exemplo")

        activity.click("Ver exemplo")
        activity.shows("Seu cliente", "online", "Exemplo de conversa", "Usar este estilo", "Fechar")
        activity.showsInBubbles("Oi")
        if (texts(activity).any { it == "Mostrar tudo" }) {
            activity.click("Mostrar tudo")
        }
        activity.showsInBubbles("Carla", "Agendar horário", "Escova", "Manicure", "Coloração", "Manhã", "Tarde", "Horário confirmado", "Juliana", "0️⃣ Menu principal")

        activity.click("Descontraído")
        activity.showsInBubbles("Fechou, Carla! Horário reservado, te esperamos!")

        activity.click("Formal")
        activity.showsInBubbles("Agradecemos a preferência e aguardamos sua visita.")

        activity.click("Usar este estilo")
        activity.shows("Jeito de falar salvo. Já vale para as próximas mensagens.")
        activity.doesNotShow("Exemplo de conversa", "Usar este estilo")

        val savedPrefs = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { it?.stylePresetId == ConversationStyles.FORMAL && it.menusOnly },
        )
        assertEquals(ConversationStyles.FORMAL, savedPrefs?.stylePresetId)
        assertEquals(true, savedPrefs?.menusOnly)
        assertEquals(true, savedPrefs?.styleFormal)
        assertEquals(false, savedPrefs?.styleEmojis)

        // Abrir de novo, trocar para outro estilo e fechar não grava alteração no banco.
        activity.click("Ver exemplo")
        activity.shows("Seu cliente", "online", "Usar este estilo", "Fechar")
        if (texts(activity).any { it == "Mostrar tudo" }) {
            activity.click("Mostrar tudo")
        }
        activity.showsInBubbles("Agradecemos a preferência e aguardamos sua visita.")
        activity.click("Descontraído")
        activity.showsInBubbles("Fechou, Carla! Horário reservado, te esperamos!")
        activity.click("Fechar")
        activity.doesNotShow("Exemplo de conversa", "Usar este estilo")

        val stillFormal = runBlocking { db.dao().conversationPreferences() }
        assertEquals(ConversationStyles.FORMAL, stillFormal?.stylePresetId)
    }

    @Test
    fun `more options shows only whatsapp operational metrics card and hides simulator card`() {
        runBlocking {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(metricsConsent = true))
            db.dao().saveConversationMetrics(ConversationMetricsEntity("operational", started = 5L, completed = 3L, failed = 1L, human = 2L))
            db.dao().saveConversationMetrics(ConversationMetricsEntity("simulator", started = 9L, completed = 4L, failed = 2L, human = 1L))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.click("Mais opções")
        activity.shows(
            "Contagens neste aparelho",
            "Atendimentos no WhatsApp",
            "Agendamentos iniciados: 5",
            "Agendamentos confirmados: 3",
            "Tentativas recusadas: 1",
            "Pedidos de atendente: 2",
        )
        activity.doesNotShow("Testes no simulador")
        val allTexts = texts(activity).joinToString("\n")
        assertFalse("Simulator card must not appear", allTexts.contains("Testes no simulador"))
        assertFalse("Simulator counts must not appear", allTexts.contains("Agendamentos iniciados: 9"))
    }

    @Test
    fun `timeout minutes accepts surrounding spaces and saves trimmed integer`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Mais opções")
        activity.click("Mais opções")
        activity.shows("Minutos sem resposta", "Salvar tempo")

        activity.setText("Minutos sem resposta", "30 ")
        assertFalse(
            "espaço no fim de '30 ' não pode marcar o campo como erro",
            activity.findTextField("Minutos sem resposta").config.contains(SemanticsProperties.Error),
        )
        assertFalse(
            "espaço no fim de '30 ' não pode desabilitar Salvar tempo",
            activity.isDisabled("Salvar tempo"),
        )

        activity.setText("Minutos sem resposta", " 45 ")
        assertFalse(activity.isDisabled("Salvar tempo"))
        activity.click("Salvar tempo")
        activity.shows("Tempo de espera salvo neste aparelho.")
        val saved = awaitDb(
            read = { db.dao().conversationPreferences() },
            ok = { it?.timeoutMinutes == 45 },
        )
        assertEquals(45, saved?.timeoutMinutes)

        activity.setText("Minutos sem resposta", " 121 ")
        assertTrue(
            "valor acima de 120 deve continuar desabilitando Salvar tempo",
            activity.isDisabled("Salvar tempo"),
        )
    }

    @Test
    fun `ver exemplo reflects current pix selection normalized key invalid key and barbearia mode`() {
        fun ShellTestActivity.openExampleAndReadTexts(): String {
            click("Ver exemplo")
            shows("Exemplo de conversa")
            if (texts(this).any { it == "Mostrar tudo" }) {
                click("Mostrar tudo")
            }
            return bubbleDescriptions(this).joinToString("\n")
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Jeito de falar", "Pagamento", "Ver exemplo")

        // 1) Pix selecionado na tela (ainda sem salvar) com celular válido: prévia mostra a chave como seria salva.
        activity.click("Pix")
        activity.setText("Sua chave Pix", "(11) 98765-4321")
        val withNormalizedPix = activity.openExampleAndReadTexts()
        assertTrue(
            "Prévia deve mostrar a chave Pix normalizada na confirmação:\n$withNormalizedPix",
            withNormalizedPix.contains("💸 Pagamento por Pix: +5511987654321"),
        )
        assertEquals(
            "Linha do Pix deve aparecer só uma vez na conversa de exemplo",
            1,
            Regex("Pagamento por Pix:").findAll(withNormalizedPix).count(),
        )
        activity.click("Formal")
        val formalWithPix = bubbleDescriptions(activity).joinToString("\n")
        assertTrue(
            "Estilo Formal na prévia deve mostrar a chave Pix sem emoji:\n$formalWithPix",
            formalWithPix.contains("Pagamento por Pix: +5511987654321"),
        )
        assertFalse("Estilo Formal na prévia não deve mostrar 💸:\n$formalWithPix", formalWithPix.contains("💸"))
        activity.click("Fechar")

        // 2) Chave inválida na tela: prévia omite a linha do Pix.
        activity.setText("Sua chave Pix", "chave-invalida")
        val withInvalidPix = activity.openExampleAndReadTexts()
        assertFalse("Chave inválida não pode aparecer na prévia:\n$withInvalidPix", withInvalidPix.contains("Pagamento por Pix"))
        assertFalse("Chave inválida não pode vazar na prévia:\n$withInvalidPix", withInvalidPix.contains("chave-invalida"))
        activity.click("Fechar")

        // 3) Pagar na barbearia escolhido (mesmo com chave válida digitada antes): prévia omite a linha do Pix.
        activity.setText("Sua chave Pix", "(11) 98765-4321")
        activity.click("Pagar no salão")
        val withBarbeariaMode = activity.openExampleAndReadTexts()
        assertFalse("Modo barbearia não pode mostrar linha do Pix:\n$withBarbeariaMode", withBarbeariaMode.contains("Pagamento por Pix"))
        assertFalse("Modo barbearia não pode mostrar chave na prévia:\n$withBarbeariaMode", withBarbeariaMode.contains("+5511987654321"))
        activity.click("Fechar")

        // 4) Chave já salva sem máscara (CPF que seria ambíguo se digitado do zero) continua aparecendo na prévia.
        runBlocking {
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(paymentMode = "PIX", pixKey = "34999990059"),
            )
        }
        val reopened = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        reopened.shows("Vai como CPF: 34999990059")
        val withSavedCpf = reopened.openExampleAndReadTexts()
        assertTrue(
            "Prévia deve mostrar a chave CPF já salva sem máscara:\n$withSavedCpf",
            withSavedCpf.contains("💸 Pagamento por Pix: 34999990059"),
        )
        reopened.click("Fechar")
    }

    @Test
    fun `the key is read back to the owner while typing, before saving`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.click("Pix")

        // CPF 349.999.900-59 só com números e o último trocado: seria salvo como o celular de outra pessoa.
        activity.setText("Sua chave Pix", "34999990058")
        activity.shows("Vai como Celular: +5534999990058")

        activity.setText("Sua chave Pix", "349.999.900-59")
        activity.shows("Vai como CPF: 34999990059")

        activity.setText("Sua chave Pix", "99234-56780")
        activity.shows("CPF, CNPJ, celular, e-mail ou chave aleatória.")
        assertFalse("chave recusada não tem leitura", texts(activity).any { "Vai como" in it })
        assertEquals("nada foi salvo só por digitar", "", runBlocking { db.dao().conversationPreferences() }?.pixKey.orEmpty())
    }
}
