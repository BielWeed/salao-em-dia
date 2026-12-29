package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/**
 * Sobe o app de verdade (Robolectric) em cada destino e confere o que aparece: abrir sem quebrar e mostrar a tela
 * certa. Sem interação (a primeira composição basta); toque, voltar e rotação estão em
 * [ShellAgendaEInstalacaoInteractionTest] e [ShellFluxosERotacaoInteractionTest].
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class ShellScreensTest : ShellHarness() {
    private fun ShellTestActivity.showsContentDescription(description: String) {
        fun descriptions() = roots(this).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        var on = descriptions()
        var tries = 0
        while (description !in on && tries++ < 200) {
            Thread.sleep(25)
            settle()
            on = descriptions()
        }
        assertTrue("esperava descrição '$description' na tela; tem: $on", description in on)
    }

    @Test fun `each tab opens its own screen with the bottom bar and the Instalacao pill`() {
        val expected = mapOf(
            MainTab.HOJE to "PREVISTO NO DIA",
            MainTab.AGENDA to "Novo agendamento",
            MainTab.CLIENTES to "NENHUM CADASTRADO",
            MainTab.BARBEARIA to "Serviços",
        )
        for ((tab, marker) in expected) {
            controller?.let { runCatching { it.pause().stop().destroy() } }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(tab)))
            activity.shows(marker, "Instalação", *barLabels.toTypedArray())
            if (tab == MainTab.BARBEARIA) {
                activity.showsContentDescription("Adicionar serviço")
                activity.showsContentDescription("Adicionar profissional")
            }
            assertFalse("a aba ${tab.name} não pode estar vazia", activity.isFinishing)
        }
    }

    @Test fun `Barbearia carries both services and team`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Equipe")
        activity.showsContentDescription("Adicionar serviço")
        activity.showsContentDescription("Adicionar profissional")
    }

    // --- cada item da Instalação abre, sem barra inferior ---

    @Test fun `each install item opens its existing panel under a header that goes back`() {
        val marker = mapOf(
            InstallItem.ATIVACAO to "Ativação",
            InstallItem.MENSAGENS to "Escolha como o robô fala com seus clientes.",
            InstallItem.FUNCIONAMENTO to "Como está o robô",
            InstallItem.ATUALIZACOES to "Versão do app",
            InstallItem.COPIA to "Fazer cópia agora",
            InstallItem.HISTORICO to "Lembretes e histórico",
            InstallItem.AJUDA to "Vamos preparar seu salão",
        )
        assertEquals("todo item precisa de um teste", InstallItem.entries.toSet(), marker.keys)
        for ((item, text) in marker) {
            controller?.let { runCatching { it.pause().stop().destroy() } }
            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(item)))
            activity.shows(item.label, text)
            activity.doesNotShow(*barLabels.toTypedArray())
        }
    }

    @Test fun `Copia keeps the three data actions and hides demo data`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)))
        activity.shows("Fazer cópia agora", "Restaurar cópia", "Apagar todos os dados")
        activity.doesNotShow("Dados de exemplo", "Adicionar dados de demonstração")
        val allTexts = texts(activity)
        assertTrue(
            "Cópia de segurança não deve citar demonstração; tem: $allTexts",
            allTexts.none { it.contains("demonstração", ignoreCase = true) },
        )
        assertTrue(
            "Cópia de segurança não deve citar dados de exemplo; tem: $allTexts",
            allTexts.none { it.contains("dados de exemplo", ignoreCase = true) },
        )
        assertTrue(
            "Cópia de segurança não deve citar Experimente sem WhatsApp; tem: $allTexts",
            allTexts.none { it.contains("Experimente sem WhatsApp", ignoreCase = true) },
        )
    }

    @Test fun `Ajuda shows 5 steps and hides demo texts`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.AJUDA)))
        activity.shows(
            "Vamos preparar seu salão",
            "5 passos. Leva uns 10 minutos.",
            "0 de 5 prontos",
            "Serviços",
            "Cadastrar serviço",
            "Ir para a agenda",
            "Dá para rever isto em Instalação › Ajuda.",
        )
        val descriptions = roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        for (expected in listOf(
            "Equipe e horários, pendente",
            "Primeiro cliente, pendente",
            "Ativar o aparelho, pendente",
            "Ligar o robô no WhatsApp, pendente",
            "Ver como o robô responde",
        )) {
            assertTrue("esperava descrição '$expected' na tela; tem: $descriptions", expected in descriptions)
        }
        activity.doesNotShow(
            "4. Experimente sem WhatsApp",
            "Opcional: dados de exemplo e prévia",
            "Ver dados de demonstração",
            "Adicionar dados de demonstração",
            "Usar agenda local",
            "Concluir orientação",
            "Atualizar estados locais",
            "Consultando seus cadastros locais…",
        )
        val allTexts = texts(activity)
        assertTrue(
            "Ajuda não deve citar demonstração; tem: $allTexts",
            allTexts.none { it.contains("demonstração", ignoreCase = true) },
        )
        assertTrue(
            "Ajuda não deve citar Experimente sem WhatsApp; tem: $allTexts",
            allTexts.none { it.contains("Experimente sem WhatsApp", ignoreCase = true) },
        )
        assertTrue(
            "Ajuda não deve mandar vincular manualmente; tem: $allTexts",
            allTexts.none { it.contains("vincule manualmente", ignoreCase = true) },
        )
        assertTrue(
            "Ajuda não deve citar somente as conversas escolhidas; tem: $allTexts",
            allTexts.none { it.contains("somente as conversas escolhidas", ignoreCase = true) },
        )
        assertTrue(
            "Ajuda não deve citar teste técnico; tem: $allTexts",
            allTexts.none { it.contains("teste técnico", ignoreCase = true) },
        )
        assertTrue(
            "Ajuda não deve citar validação em aparelho físico; tem: $allTexts",
            allTexts.none { it.contains("validação em aparelho físico", ignoreCase = true) },
        )
    }

    @Test fun `Instalacao lists every item and Ajuda`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows(*InstallItem.entries.filter { it != InstallItem.ATIVACAO }.map { it.label }.toTypedArray())
        activity.shows("Diagnóstico e fuso horário")
        activity.doesNotShow(
            "Testar o robô (sem WhatsApp)",
            "Simule um atendimento sem enviar mensagens reais",
            "Diagnóstico, fuso horário e teste técnico",
        )
        assertTrue(
            "Testar o robô não deve aparecer na Instalação; tem: ${texts(activity)}",
            texts(activity).none { it.contains("Testar o robô", ignoreCase = true) },
        )
        // a ativação aparece como linha do checklist, que muda de título com o estado (conferindo, a ação, o fato): uma delas tem de estar lá
        val ativacao = listOf("Ativação do aparelho", "Ativar o aparelho", InstallItem.ATIVACAO.label)
        assertTrue("a linha da ativação sumiu da Instalação; tem: ${texts(activity)}", texts(activity).any { it in ativacao })
        activity.doesNotShow(*barLabels.toTypedArray())
    }
}
