package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsProperties

/**
 * Base comum de [ClientesScreenListaEFiltrosTest] e [ClientesScreenComVoceERebindTest], que dividem a antiga
 * ClientesScreenTest em duas classes de 22 testes para ficar abaixo do teto do [FreshSandboxRunner] (44).
 */
abstract class ClientesScreenTestBase : ClientesTelaHarness() {
    protected fun bloquearBruno() {
        clicarLinha("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("o bloqueio foi gravado") { binding(conversaBruno.conversationId)?.blocked == true }
        esperar("a faixa apareceu") { texts().contains("Desfazer") }
    }

    protected fun desfazerEstaDesligado(): Boolean =
        clickableWithText("Desfazer").config.contains(SemanticsProperties.Disabled)

    protected fun valorDoCampoNome(): String = valorDoCampo("Nome")
}
