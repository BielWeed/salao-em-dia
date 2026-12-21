package com.barberflow.app.ui.shell

import androidx.compose.runtime.saveable.Saver

/**
 * Onde o usuário está, de qual aba ele veio, que seção da aba Salão mostrar, se a orientação inicial está aberta e se a Hoje
 * pediu a aba Clientes já no filtro "Com você" ([clientesComVoce]).
 * Máquina de estados pura e imutável: não conhece Compose, Android nem banco. É o que sobrevive à rotação e à
 * morte do processo ([Saver], só tipos simples) e o que o teste exercita sem precisar de tela.
 *
 * Regra do voltar ([onBack], a única fonte dela): novo agendamento -> tela de origem; item da Instalação, Bateria ou
 * RoboGuia -> Instalação; Instalação -> aba de origem; aba que não é a Hoje -> Hoje; Hoje -> `null` (o Android fecha o app).
 * Diálogo ou folha aberta fecha antes, por conta do próprio componente.
 */
data class AppNavigationState(
    val destination: Destination = Destination.Tab(MainTab.HOJE),
    /** Aba de onde a Instalação ou o novo agendamento foi aberto. Só importa enquanto o destino não é uma aba. */
    val origin: MainTab = MainTab.HOJE,
    val barbeariaSection: BarbeariaSection = BarbeariaSection.SERVICOS,
    val showOnboarding: Boolean = false,
    /**
     * Pedido da Hoje: abrir Clientes no filtro "Com você". É um PEDIDO, não um filtro: a tela de Clientes o atende uma vez e o
     * aplicativo o apaga ([consumeClientesComVoce]), senão girar a tela devolveria o filtro que o dono já tinha trocado.
     */
    val clientesComVoce: Boolean = false,
) {
    /** Ir para [target]. Fecha a orientação inicial (como trocar de aba sempre fez) e volta a seção da aba Salão ao início. */
    fun navigate(target: Destination): AppNavigationState {
        val from = (destination as? Destination.Tab)?.tab ?: origin
        return when (target) {
            is Destination.Tab -> AppNavigationState(target, target.tab)
            else -> AppNavigationState(target, from)
        }
    }

    /** Abre a aba Clientes pedindo o filtro "Com você" (o cartão e o banner da Hoje). Fecha a orientação inicial, como toda navegação. */
    fun openClientesComVoce(): AppNavigationState =
        navigate(Destination.Tab(MainTab.CLIENTES)).copy(clientesComVoce = true)

    /** O pedido já foi atendido: quem estiver em Clientes fica onde o dono pôs o filtro. */
    fun consumeClientesComVoce(): AppNavigationState = if (clientesComVoce) copy(clientesComVoce = false) else this

    /** Abre a aba Salão já na seção pedida (os passos Serviços e Equipe da orientação inicial). */
    fun openBarbearia(section: BarbeariaSection): AppNavigationState =
        navigate(Destination.Tab(MainTab.BARBEARIA)).copy(barbeariaSection = section)

    /** O estado depois de apertar voltar, ou `null` quando não há para onde voltar dentro do app. */
    fun onBack(): AppNavigationState? = when (val current = destination) {
        is Destination.NovoAgendamento -> AppNavigationState(Destination.Tab(origin), origin)
        is Destination.InstalacaoItem -> AppNavigationState(Destination.Instalacao, origin)
        Destination.Bateria -> AppNavigationState(Destination.Instalacao, origin)
        Destination.RoboGuia -> AppNavigationState(Destination.Instalacao, origin)
        Destination.Instalacao -> AppNavigationState(Destination.Tab(origin), origin)
        is Destination.Tab -> if (current.tab == MainTab.HOJE) null else AppNavigationState()
    }

    /** Só tipos simples (texto e booleano): cabem no Bundle sem Parcelable. */
    fun encode(): ArrayList<Any> {
        val args = (destination as? Destination.NovoAgendamento)
        return arrayListOf(
            when (val current = destination) {
                is Destination.Tab -> "tab:${current.tab.name}"
                Destination.Instalacao -> "inst"
                Destination.Bateria -> "bateria"
                Destination.RoboGuia -> "robo-guia"
                is Destination.InstalacaoItem -> "item:${current.item.name}"
                is Destination.NovoAgendamento -> "novo"
            },
            args?.date.orEmpty(), args?.time.orEmpty(), args?.professionalId.orEmpty(),
            origin.name, barbeariaSection.name, showOnboarding, clientesComVoce,
        )
    }

    companion object {
        val Initial = AppNavigationState()

        /** Qualquer coisa que não seja reconhecida (versão antiga, lixo) volta ao início em vez de derrubar o app. */
        fun decode(raw: List<*>?): AppNavigationState {
            // 8 itens desde a T15 (o 8º é o pedido "Com você"). O estado salvo com 7 itens, de antes da atualização, volta ao início.
            if (raw == null || raw.size != 8) return Initial
            val code = raw[0] as? String ?: return Initial
            val date = raw[1] as? String ?: return Initial
            val time = raw[2] as? String ?: return Initial
            val professional = raw[3] as? String ?: return Initial
            val origin = MainTab.entries.firstOrNull { it.name == raw[4] } ?: return Initial
            val section = BarbeariaSection.entries.firstOrNull { it.name == raw[5] } ?: return Initial
            val onboarding = raw[6] as? Boolean ?: return Initial
            val comVoce = raw[7] as? Boolean ?: return Initial
            val destination = when {
                code == "inst" -> Destination.Instalacao
                code == "bateria" -> Destination.Bateria
                code == "robo-guia" -> Destination.RoboGuia
                code == "novo" -> Destination.NovoAgendamento(date.ifEmpty { null }, time.ifEmpty { null }, professional.ifEmpty { null })
                code.startsWith("tab:") -> MainTab.entries.firstOrNull { it.name == code.removePrefix("tab:") }?.let { Destination.Tab(it) }
                code.startsWith("item:") -> InstallItem.entries.firstOrNull { it.name == code.removePrefix("item:") }?.let { Destination.InstalacaoItem(it) }
                else -> null
            } ?: return Initial
            return AppNavigationState(destination, origin, section, onboarding, comVoce)
        }

        val Saver: Saver<AppNavigationState, List<Any>> = Saver(save = { it.encode() }, restore = { decode(it) })
    }
}
