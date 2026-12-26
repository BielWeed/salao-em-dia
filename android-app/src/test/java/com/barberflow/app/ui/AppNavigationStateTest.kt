package com.barberflow.app.ui

import com.barberflow.app.isBackBlocked
import com.barberflow.app.novoAgendamentoBackTarget
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Todas as transições e a regra do botão voltar, sem precisar de tela. */
class AppNavigationStateTest {
    private fun tab(tab: MainTab) = Destination.Tab(tab)
    private fun state() = AppNavigationState()

    @Test fun `starts on Hoje`() {
        assertEquals(tab(MainTab.HOJE), state().destination)
    }

    @Test fun `back from Hoje has nowhere to go so the system closes the app`() {
        assertNull(state().onBack())
    }

    @Test fun `back from any other tab goes to Hoje`() {
        for (other in MainTab.entries.filter { it != MainTab.HOJE }) {
            val current = state().navigate(tab(other))
            assertEquals(tab(other), current.destination)
            assertEquals(AppNavigationState(), current.onBack())
        }
    }

    @Test fun `back from an install item goes to Instalacao and then to the tab it was opened from`() {
        for (origin in MainTab.entries) {
            for (item in InstallItem.entries) {
                val inItem = state().navigate(tab(origin)).navigate(Destination.Instalacao).navigate(Destination.InstalacaoItem(item))
                assertEquals(Destination.InstalacaoItem(item), inItem.destination)
                val inInstalacao = inItem.onBack()!!
                assertEquals(Destination.Instalacao, inInstalacao.destination)
                assertEquals(tab(origin), inInstalacao.onBack()!!.destination)
            }
        }
    }

    @Test fun `an item opened straight from a tab, like the orientation does, still returns through Instalacao to that tab`() {
        val current = state().navigate(tab(MainTab.CLIENTES)).navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO))
        assertEquals(Destination.Instalacao, current.onBack()!!.destination)
        assertEquals(tab(MainTab.CLIENTES), current.onBack()!!.onBack()!!.destination)
    }

    @Test fun `moving between items inside Instalacao keeps the original tab`() {
        val current = state().navigate(tab(MainTab.AGENDA)).navigate(Destination.Instalacao)
            .navigate(Destination.InstalacaoItem(InstallItem.COPIA)).navigate(Destination.InstalacaoItem(InstallItem.AJUDA))
        assertEquals(MainTab.AGENDA, current.origin)
        assertEquals(tab(MainTab.AGENDA), current.onBack()!!.onBack()!!.destination)
    }

    @Test fun `back from the battery guide goes to Instalacao and then to the tab it came from`() {
        val open = state().navigate(tab(MainTab.CLIENTES)).navigate(Destination.Instalacao).navigate(Destination.Bateria)
        assertEquals(Destination.Bateria, open.destination)
        val inInstalacao = open.onBack()!!
        assertEquals(Destination.Instalacao, inInstalacao.destination)
        assertEquals(tab(MainTab.CLIENTES), inInstalacao.onBack()!!.destination)
        // dado salvo com o destino novo volta como ele mesmo (e lixo continua caindo no início)
        assertEquals(open, AppNavigationState.decode(open.encode()))
    }

    @Test fun `back from the robot guide goes to Instalacao and then to the tab it came from`() {
        val open = state().navigate(tab(MainTab.AGENDA)).navigate(Destination.Instalacao).navigate(Destination.RoboGuia)
        assertEquals(Destination.RoboGuia, open.destination)
        val inInstalacao = open.onBack()!!
        assertEquals(Destination.Instalacao, inInstalacao.destination)
        assertEquals(tab(MainTab.AGENDA), inInstalacao.onBack()!!.destination)
        assertEquals(open, AppNavigationState.decode(open.encode()))
    }

    @Test fun `new appointment goes back to the screen it was opened from`() {
        for (origin in listOf(MainTab.HOJE, MainTab.AGENDA)) {
            val current = state().navigate(tab(origin)).navigate(Destination.NovoAgendamento())
            assertEquals(Destination.NovoAgendamento(), current.destination)
            assertEquals(tab(origin), current.onBack()!!.destination)
        }
    }

    @Test fun `new appointment keeps what the tap already knew`() {
        val target = Destination.NovoAgendamento(date = "2026-12-16", time = "11:00", professionalId = "p1")
        assertEquals(target, state().navigate(tab(MainTab.AGENDA)).navigate(target).destination)
    }

    @Test fun `going back all the way ends at Hoje and then leaves the app`() {
        var current: AppNavigationState? = state().navigate(tab(MainTab.BARBEARIA)).navigate(Destination.Instalacao).navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS))
        val seen = mutableListOf<Destination>()
        while (current != null) { seen += current.destination; current = current.onBack() }
        assertEquals(listOf(Destination.InstalacaoItem(InstallItem.MENSAGENS), Destination.Instalacao, tab(MainTab.BARBEARIA), tab(MainTab.HOJE)), seen)
    }

    @Test fun `navigating closes the orientation, as changing tab always did`() {
        val first = AppNavigationState(showOnboarding = true)
        assertTrue(first.showOnboarding)
        assertFalse(first.navigate(tab(MainTab.AGENDA)).showOnboarding)
        assertFalse(first.navigate(Destination.Instalacao).showOnboarding)
        assertFalse(first.openBarbearia(BarbeariaSection.EQUIPE).showOnboarding)
    }

    @Test fun `the orientation steps open Barbearia on the right section and a normal visit starts at the top`() {
        val equipe = state().openBarbearia(BarbeariaSection.EQUIPE)
        assertEquals(tab(MainTab.BARBEARIA), equipe.destination)
        assertEquals(BarbeariaSection.EQUIPE, equipe.barbeariaSection)
        assertEquals(BarbeariaSection.SERVICOS, equipe.navigate(tab(MainTab.CLIENTES)).navigate(tab(MainTab.BARBEARIA)).barbeariaSection)
    }

    @Test fun `every reachable state survives the save and restore used for rotation`() {
        val all = mutableListOf<AppNavigationState>()
        for (origin in MainTab.entries) {
            val base = state().navigate(tab(origin))
            all += base
            all += base.navigate(Destination.Instalacao)
            all += base.navigate(Destination.Instalacao).navigate(Destination.Bateria)
            all += base.navigate(Destination.Instalacao).navigate(Destination.RoboGuia)
            all += base.navigate(Destination.NovoAgendamento())
            all += base.navigate(Destination.NovoAgendamento("2026-12-16", "09:30", "p-1"))
            InstallItem.entries.forEach { all += base.navigate(Destination.InstalacaoItem(it)) }
        }
        BarbeariaSection.entries.forEach { all += state().openBarbearia(it) }
        all += state().openClientesComVoce()
        all += AppNavigationState(showOnboarding = true)
        all += AppNavigationState(Destination.InstalacaoItem(InstallItem.AJUDA), MainTab.CLIENTES, BarbeariaSection.EQUIPE, true)
        for (current in all) assertEquals(current, AppNavigationState.decode(current.encode()))
    }

    @Test fun `the saved form holds only simple values`() {
        for (value in AppNavigationState(Destination.NovoAgendamento("2026-12-16", null, "p"), MainTab.AGENDA, BarbeariaSection.EQUIPE, true).encode()) {
            assertTrue(value is String || value is Boolean)
        }
    }

    @Test fun `legacy seven item nav state decodes to initial`() {
        // O estado salvo antes da T15 tinha 7 itens (sem clientesComVoce). Depois da atualizacao ele nao quebra o app:
        // volta ao inicio uma vez, e o Compose ja grava o de 8 itens na primeira troca de tela.
        val legacy = listOf<Any>("tab:CLIENTES", "", "", "", "CLIENTES", "SERVICOS", false)
        assertEquals(7, legacy.size)
        assertEquals(AppNavigationState.Initial, AppNavigationState.decode(legacy))
        val legacyItem = listOf<Any>("item:CONVERSAS", "", "", "", "HOJE", "SERVICOS", false)
        assertEquals(AppNavigationState.Initial, AppNavigationState.decode(legacyItem))
    }

    @Test fun `encode has eight items and the Com voce request is the last one`() {
        val plain = state().navigate(tab(MainTab.CLIENTES))
        assertEquals(8, plain.encode().size)
        assertEquals(false, plain.encode()[7])
        val comVoce = state().openClientesComVoce()
        assertEquals(8, comVoce.encode().size)
        assertEquals(true, comVoce.encode()[7])
        assertEquals(comVoce, AppNavigationState.decode(comVoce.encode()))
        assertTrue(AppNavigationState.decode(comVoce.encode()).clientesComVoce)
    }

    @Test fun `openClientesComVoce lands on the Clientes tab and any other move forgets the request`() {
        val open = state().openClientesComVoce()
        assertEquals(tab(MainTab.CLIENTES), open.destination)
        assertEquals(MainTab.CLIENTES, open.origin)
        assertTrue(open.clientesComVoce)
        assertFalse(open.showOnboarding)
        // Quem pede de dentro da orientacao inicial tambem fecha a orientacao, como toda navegacao.
        assertFalse(AppNavigationState(showOnboarding = true).openClientesComVoce().showOnboarding)
        // Trocar de aba, abrir a Instalacao ou voltar nunca deixa o pedido para tras (senao ele reabriria Com voce depois).
        assertFalse(open.navigate(tab(MainTab.AGENDA)).clientesComVoce)
        assertFalse(open.navigate(tab(MainTab.CLIENTES)).clientesComVoce)
        assertFalse(open.navigate(Destination.Instalacao).clientesComVoce)
        assertFalse(open.openBarbearia(BarbeariaSection.EQUIPE).clientesComVoce)
        assertFalse(open.navigate(Destination.Instalacao).onBack()!!.clientesComVoce)
        // E o pedido nunca nasce sozinho.
        assertFalse(AppNavigationState.Initial.clientesComVoce)
        assertFalse(state().navigate(tab(MainTab.CLIENTES)).clientesComVoce)
    }

    @Test fun `unknown or damaged saved data falls back to the start instead of crashing`() {
        val good = AppNavigationState().encode()
        val bad = listOf<List<Any?>?>(
            null, emptyList(), listOf("x"), good.dropLast(1), good + "extra",
            good.toMutableList<Any?>().also { it[0] = "tab:NADA" }, good.toMutableList<Any?>().also { it[0] = "item:ANTIGA" },
            good.toMutableList<Any?>().also { it[0] = "item:SIMULADOR" },
            good.toMutableList<Any?>().also { it[0] = 3 }, good.toMutableList<Any?>().also { it[4] = "NADA" },
            good.toMutableList<Any?>().also { it[5] = "NADA" }, good.toMutableList<Any?>().also { it[6] = "sim" },
            good.toMutableList<Any?>().also { it[1] = null },
            good.toMutableList<Any?>().also { it[7] = "sim" },
            // a linha Conversas da Instalacao saiu: o estado que ainda apontasse para ela volta ao inicio
            good.toMutableList<Any?>().also { it[0] = "item:CONVERSAS" },
        )
        for (raw in bad) assertEquals("para $raw", AppNavigationState.Initial, AppNavigationState.decode(raw))
    }

    @Test fun `isBackBlocked blocks back on NovoAgendamento, Instalacao, Clientes and busy Instalacao items only while busy`() {
        val blockedDestinations = listOf(
            Destination.NovoAgendamento(),
            Destination.NovoAgendamento("2031-02-12", "10:00", "p1"),
            Destination.Instalacao,
            Destination.InstalacaoItem(InstallItem.COPIA),
            Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO),
            tab(MainTab.CLIENTES),
        )
        for (destination in blockedDestinations) {
            assertTrue("expected blocked while busy: $destination", isBackBlocked(busy = true, destination = destination))
            assertFalse("expected unblocked while idle: $destination", isBackBlocked(busy = false, destination = destination))
        }
        val unblockedDestinations = listOf(
            tab(MainTab.HOJE),
            tab(MainTab.AGENDA),
            tab(MainTab.BARBEARIA),
            Destination.InstalacaoItem(InstallItem.ATIVACAO),
            Destination.InstalacaoItem(InstallItem.MENSAGENS),
            Destination.InstalacaoItem(InstallItem.HISTORICO),
            Destination.InstalacaoItem(InstallItem.ATUALIZACOES),
            Destination.InstalacaoItem(InstallItem.AJUDA),
            Destination.Bateria,
            Destination.RoboGuia,
        )
        for (destination in unblockedDestinations) {
            assertFalse("expected unblocked while busy: $destination", isBackBlocked(busy = true, destination = destination))
            assertFalse("expected unblocked while idle: $destination", isBackBlocked(busy = false, destination = destination))
        }
    }

    @Test fun `novoAgendamentoBackTarget only navigates while destination is still NovoAgendamento`() {
        val inBooking = state().navigate(tab(MainTab.AGENDA)).navigate(Destination.NovoAgendamento())
        val first = novoAgendamentoBackTarget(inBooking)
        assertEquals(AppNavigationState(tab(MainTab.AGENDA), MainTab.AGENDA), first)
        // Segunda chamada já na aba Agenda não pode avançar para Hoje.
        assertNull(novoAgendamentoBackTarget(first!!))
        assertNull(novoAgendamentoBackTarget(state()))
        assertNull(novoAgendamentoBackTarget(state().navigate(tab(MainTab.CLIENTES))))
        assertNull(novoAgendamentoBackTarget(state().navigate(Destination.Instalacao)))
    }
}
