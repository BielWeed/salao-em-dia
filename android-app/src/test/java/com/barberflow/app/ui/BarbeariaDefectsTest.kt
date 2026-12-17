package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Testes de tela em Robolectric/Compose para os defeitos do cadastro da Barbearia:
 * - B1: preço acima de R$ 99.999,99 recusado dentro da folha e limite exato aceito.
 * - B2: nomes duplicados de serviços e profissionais recusados sem caixa/acento/espaços extras.
 * - B3: desativar serviço ou profissional com horários futuros confirmados pede confirmação.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BarbeariaDefectsTest : ShellHarness() {

    private fun SemanticsNode.allTexts(): List<String> =
        walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }.toList()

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

    private fun ShellTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.setText(label: String, value: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun ShellTestActivity.assertShownOnlyInsideOverlay(expectedText: String) {
        shows(expectedText)
        val allRoots = roots(this)
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        val mainTexts = allRoots.first().allTexts()
        val overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        assertTrue(
            "aviso '$expectedText' precisa aparecer dentro da folha/diálogo; overlay=$overlayTexts, main=$mainTexts",
            overlayTexts.any { it.contains(expectedText) },
        )
        assertFalse(
            "aviso '$expectedText' não pode aparecer atrás da folha/diálogo na janela principal; main=$mainTexts",
            mainTexts.any { it.contains(expectedText) },
        )
    }

    private fun ShellTestActivity.assertDoesNotContain(substring: String) {
        val on = texts(this)
        assertTrue(
            "não esperava trecho '$substring' na tela; tem: $on",
            on.none { it.contains(substring) },
        )
    }

    private fun ShellTestActivity.awaitEnabled(label: String) {
        var tries = 0
        while (tries++ < 40) {
            val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
                candidate.config.contains(SemanticsActions.OnClick) &&
                    candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            }
            if (node != null && !node.config.contains(SemanticsProperties.Disabled)) return
            Thread.sleep(25)
            settle()
        }
    }

    @Test
    fun `B1 service sheet rejects price above 99999_99 inside sheet and accepts exact ceiling`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "+ Adicionar")
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Nome do serviço", "Preço em reais", "Adicionar serviço")

        activity.setText("Nome do serviço", "Pacote VIP")
        activity.setText("Preço em reais", "100000,00")
        activity.click("Adicionar serviço")
        activity.assertShownOnlyInsideOverlay("O preço máximo é R$ 99.999,99.")
        Thread.sleep(100)
        settle()
        assertTrue("preço acima do teto não pode ser salvo", runBlocking { db.dao().services().first() }.isEmpty())

        activity.setText("Preço em reais", "99999,99")
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.", "Pacote VIP", "R$ 99.999,99")
        val saved = awaitDb({ db.dao().services().first() }, { it.size == 1 })
        assertEquals(9_999_999L, saved.single().priceCents)
    }

    @Test
    fun `B2 duplicate service and professional names are refused inside sheets and on rename`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte Clássico", 30, 3_500L))
            db.dao().saveService(ServiceEntity("s2", "Barba", 20, 2_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "João"))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte Clássico", "Barba", "João", "Lucas")

        // 1) Novo serviço com nome duplicado (sem caixa, sem acento, espaços extras)
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Adicionar serviço")
        activity.setText("Nome do serviço", "  corte   classico  ")
        activity.click("Adicionar serviço")
        activity.assertShownOnlyInsideOverlay("Já existe um serviço com esse nome.")
        Thread.sleep(100)
        settle()
        assertEquals(2, runBlocking { db.dao().services().first() }.size)
        activity.click("Cancelar")
        activity.doesNotShow("Novo serviço")

        // 2) Editar serviço: recusa nome de outro serviço, mas permite manter o próprio nome
        activity.click("Barba")
        activity.shows("Editar serviço", "Salvar serviço")
        activity.setText("Nome do serviço", "CORTE CLASSICO")
        activity.click("Salvar serviço")
        activity.assertShownOnlyInsideOverlay("Já existe um serviço com esse nome.")
        assertEquals("Barba", runBlocking { db.dao().service("s2") }?.name)

        activity.setText("Nome do serviço", "BARBA")
        activity.click("Salvar serviço")
        activity.shows("Serviço salvo.", "BARBA")
        assertEquals("BARBA", awaitDb({ db.dao().service("s2")?.name }, { it == "BARBA" }))
        settle()
        activity.doesNotShow("Editar serviço")

        // 3) Novo profissional com nome duplicado
        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional", "Adicionar profissional")
        activity.setText("Nome do profissional", "  joao  ")
        activity.click("Adicionar profissional")
        activity.assertShownOnlyInsideOverlay("Já existe um profissional com esse nome.")
        Thread.sleep(100)
        settle()
        assertEquals(2, runBlocking { db.dao().professionals().first() }.size)
        activity.click("Cancelar")
        activity.doesNotShow("Novo profissional")

        // 4) Renomear profissional: recusa nome de outro profissional, mas permite manter o próprio nome
        activity.click("Lucas")
        activity.shows("Salvar nome", "Aceita novas reservas")
        activity.setText("Nome do profissional", "JOAO")
        activity.click("Salvar nome")
        activity.shows("Já existe um profissional com esse nome.")
        Thread.sleep(100)
        settle()
        assertEquals("Lucas", runBlocking { db.dao().professional("p2") }?.name)

        activity.setText("Nome do profissional", "lucas")
        activity.click("Salvar nome")
        activity.shows("Profissional salvo.")
        assertEquals("lucas", awaitDb({ db.dao().professional("p2")?.name }, { it == "lucas" }))
    }

    @Test
    fun `B3 deactivating service or professional with future confirmed appointments asks confirmation and skips dialog otherwise`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        barbeariaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                db.dao().saveService(ServiceEntity("s2", "Barba", 20, 2_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p1", "João", active = true))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas", active = true))
                db.dao().saveProfessional(ProfessionalEntity("p3", "Carlos", active = true))

                val hourMs = 3_600_000L
                val halfHourMs = 1_800_000L
                // s1 ("Corte"): 2 futuros CONFIRMED (p1 e p3), 1 passado CONFIRMED, 1 futuro CANCELLED.
                // p1 ("João"): 1 futuro CONFIRMED (a1), 1 passado CONFIRMED (a3), 1 futuro CANCELLED (a4).
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", fakeNow + hourMs, fakeNow + hourMs + halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c1", "p3", "s1", fakeNow + 2 * hourMs, fakeNow + 2 * hourMs + halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a3", "c1", "p1", "s1", fakeNow - hourMs, fakeNow - halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a4", "c1", "p1", "s1", fakeNow + 3 * hourMs, fakeNow + 3 * hourMs + halfHourMs, "CANCELLED"))
                // s2 ("Barba") e p2 ("Lucas"): apenas 1 começando exatamente agora (== fakeNow) e 1 futuro CANCELLED -> 0 futuros CONFIRMED.
                db.dao().insertAppointment(AppointmentEntity("a5", "c1", "p2", "s2", fakeNow, fakeNow + halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a6", "c1", "p2", "s2", fakeNow + 4 * hourMs, fakeNow + 4 * hourMs + halfHourMs, "CANCELLED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Corte", "Barba", "João", "Lucas", "Carlos")

            // 1) Serviço com 2 horários futuros: pede confirmação; cancelar mantém ativo; confirmar desativa; religar não abre diálogo.
            val expectedServiceMessage =
                "Corte tem 2 horários marcados. Eles continuam valendo, mas não poderão ser remarcados enquanto estiver desativado. Desativar mesmo assim?"
            activity.click("Corte")
            activity.shows("Editar serviço", "Serviço ativo", "Aparece para novos agendamentos.")
            activity.click("Serviço ativo")
            activity.shows("Desativar serviço?", expectedServiceMessage, "Desativar", "Cancelar")
            assertEquals(true, runBlocking { db.dao().service("s1")?.active })

            activity.click("Cancelar")
            activity.doesNotShow("Desativar serviço?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, runBlocking { db.dao().service("s1")?.active })

            activity.click("Serviço ativo")
            activity.shows("Desativar serviço?", expectedServiceMessage, "Desativar")
            activity.click("Desativar")
            activity.doesNotShow("Desativar serviço?")
            assertEquals(false, awaitDb({ db.dao().service("s1")?.active }, { it == false }))
            activity.shows("Desativado para novos agendamentos.", "Serviço atualizado. Agendamentos existentes foram preservados.")
            activity.awaitEnabled("Serviço ativo")

            activity.click("Serviço ativo")
            activity.doesNotShow("Desativar serviço?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, awaitDb({ db.dao().service("s1")?.active }, { it == true }))
            activity.shows("Aparece para novos agendamentos.")
            activity.awaitEnabled("Cancelar")
            activity.click("Cancelar")
            activity.doesNotShow("Editar serviço")

            // 2) Serviço sem horários futuros confirmados: desativa direto sem diálogo.
            activity.click("Barba")
            activity.shows("Editar serviço", "Serviço ativo", "Aparece para novos agendamentos.")
            activity.click("Serviço ativo")
            activity.doesNotShow("Desativar serviço?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(false, awaitDb({ db.dao().service("s2")?.active }, { it == false }))
            activity.shows("Desativado para novos agendamentos.")
            activity.awaitEnabled("Cancelar")
            activity.click("Cancelar")
            activity.doesNotShow("Editar serviço")

            // 3) Profissional com 1 horário futuro: pede confirmação; cancelar mantém ativo; confirmar pausa; religar não abre diálogo.
            val expectedProMessage =
                "João tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?"
            activity.click("João")
            activity.shows("Aceita novas reservas", "Disponível para novos agendamentos.")
            activity.click("Aceita novas reservas")
            activity.shows("Desativar profissional?", expectedProMessage, "Desativar", "Cancelar")
            assertEquals(true, runBlocking { db.dao().professional("p1")?.active })

            activity.click("Cancelar")
            activity.doesNotShow("Desativar profissional?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, runBlocking { db.dao().professional("p1")?.active })

            activity.click("Aceita novas reservas")
            activity.shows("Desativar profissional?", expectedProMessage, "Desativar")
            activity.click("Desativar")
            activity.doesNotShow("Desativar profissional?")
            assertEquals(false, awaitDb({ db.dao().professional("p1")?.active }, { it == false }))
            activity.shows("Pausado para novos agendamentos.", "Profissional atualizado. Agendamentos existentes foram preservados.")
            activity.awaitEnabled("Aceita novas reservas")

            activity.click("Aceita novas reservas")
            activity.doesNotShow("Desativar profissional?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, awaitDb({ db.dao().professional("p1")?.active }, { it == true }))
            activity.shows("Disponível para novos agendamentos.")
            activity.awaitEnabled("Aceita novas reservas")

            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Serviços", "Equipe", "Lucas")

            // 4) Profissional sem horários futuros confirmados: pausa direto sem diálogo.
            activity.click("Lucas")
            activity.shows("Aceita novas reservas", "Disponível para novos agendamentos.")
            activity.click("Aceita novas reservas")
            activity.doesNotShow("Desativar profissional?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(false, awaitDb({ db.dao().professional("p2")?.active }, { it == false }))
            activity.shows("Pausado para novos agendamentos.")
        } finally {
            barbeariaNowEpochMs = System::currentTimeMillis
        }
    }
}
