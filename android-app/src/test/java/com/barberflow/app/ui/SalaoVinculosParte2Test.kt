package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Duration

/** Quem faz cada serviço (só do Salão, parte 2): avisos ao pausar/reativar/alterar jornada, falhas e rotação. */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
internal class SalaoVinculosParte2Test : SalaoVinculosTestBase() {
    @Test
    fun `guide still asks when the links did not load and the screen keeps opening items after leaving`() {
        semear()
        var vinculos: () -> Flow<List<ProfessionalServiceEntity>> = { db.dao().professionalServices() }
        abrir(vinculos = { vinculos() })
        clicar("Ana")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        vinculos = vinculosDepoisDe(CompletableDeferred())
        tela!!.recreate()
        assenta()
        mostra("Serviços que faz")

        irPeloPassoAPasso()
        mostra("Sair sem salvar?")
        clicar("Sair sem salvar")
        naoMostra("Sair sem salvar?", "Serviços que faz")
        clicar("Bia")
        mostra("Serviços que faz")
    }

    @Test
    fun `pausing the only one who does the services warns the robot cannot book`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Ana")
        mostra("Aceita novas reservas")
        clicar("Aceita novas reservas")
        ficaNaTela("Profissional atualizado. Agendamentos existentes foram preservados. $SEM_NINGUEM")
    }

    @Test
    fun `reactivating a professional who does no service warns the robot cannot book`() {
        semearComJornada()
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = false))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", active = false))
        }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Bia")
        mostra("Aceita novas reservas")
        clicar("Aceita novas reservas")
        ficaNaTela("Profissional atualizado. Agendamentos existentes foram preservados. $SEM_NINGUEM")
    }

    @Test
    fun `reactivating a service nobody active does warns the robot cannot book`() {
        semearComJornada()
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = false))
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L, active = false))
        }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        mostra("Serviço ativo")
        clicar("Serviço ativo")
        mostra("Serviço atualizado. Agendamentos existentes foram preservados. $SEM_NINGUEM")
    }

    @Test
    fun `removing the only hours of who does the services warns the robot cannot book`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Ana")
        mostra("Segunda-feira")
        clicarPorDescricao("Remover horário de Segunda-feira, 09:00–18:00")
        mostra("Confirmar remoção")
        clicar("Remover")
        ficaNaTela("Horário removido. Sem jornada de quem faz os serviços, o robô não consegue marcar horário.")
    }

    @Test
    fun `unticking the last one who does the service warns once in both screens`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Ana")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        clicar("Salvar serviços")
        ficaNaTela("Serviços do profissional salvos. $SEM_NINGUEM")

        // Já estava assim: gravar de novo não repete o aviso.
        espera("a tela precisa liberar depois de salvar") { !desligado("Salvar serviços") }
        clicar("Salvar serviços")
        espera("a segunda gravação não repete o aviso") { textos().any { it == "Serviços do profissional salvos." } }
        passaOTempoDoAviso()
        naoMostra("Serviços do profissional salvos.")

        // Pela folha do serviço: Ana volta e sai de novo.
        voltar()
        runBlocking { db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) }
        clicar("Manicure")
        espera("a folha precisa mostrar o vínculo novo") { caixa("Ana") == ToggleableState.On }
        clicar("Ana")
        clicar("Salvar serviço")
        ficaNaTela("Serviço salvo. $SEM_NINGUEM")
    }

    @Test
    fun `pausing the only service someone does warns even with another service active`() {
        semearComJornada()
        runBlocking { db.dao().saveService(ServiceEntity("s2", "Escova", 30, 5_000L)) }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        mostra("Serviço ativo")
        clicar("Serviço ativo")
        mostra("Serviço atualizado. Agendamentos existentes foram preservados. $SEM_NINGUEM")
    }

    @Test
    fun `rotating while saving who does a service still warns the robot cannot book`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Ana") }
        clicar("Ana")
        girarGravando("Salvar serviço")
        ficaNaTela("Serviço salvo. $SEM_NINGUEM")
        assertEquals(emptyList<String>(), quemFaz("s1"))
        naoMostra("Editar serviço", "Sair sem salvar?")
    }

    @Test
    fun `rotating while saving the services of a professional still warns the robot cannot book`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Ana")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        girarGravando("Salvar serviços")
        ficaNaTela("Serviços do profissional salvos. $SEM_NINGUEM")
        assertEquals(emptyList<String>(), quemFaz("s1"))
    }

    @Test
    fun `rotating while pausing the only service someone does still warns the robot cannot book`() {
        semearComJornada()
        runBlocking { db.dao().saveService(ServiceEntity("s2", "Escova", 30, 5_000L)) }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        mostra("Serviço ativo")
        girarGravando("Serviço ativo")
        ficaNaTela("Serviço atualizado. Agendamentos existentes foram preservados. $SEM_NINGUEM")
        assertFalse(runBlocking { db.dao().service("s1")!!.active })
    }

    @Test
    fun `rotating while switching a service off still says it was updated inside the sheet`() {
        semearComJornada()
        runBlocking {
            db.dao().saveService(ServiceEntity("s2", "Escova", 30, 5_000L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s2"))
        }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        mostra("Serviço ativo")
        girarGravando("Serviço ativo")
        ficaNaTela("Serviço atualizado. Agendamentos existentes foram preservados.")
        mostra("Editar serviço")
        assertFalse(runBlocking { db.dao().service("s1")!!.active })
    }

    @Test
    fun `rotating while switching a service off still says the other changes are unsaved`() {
        semearComJornada()
        runBlocking {
            db.dao().saveService(ServiceEntity("s2", "Escova", 30, 5_000L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s2"))
        }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        girarGravando("Serviço ativo")
        ficaNaTela("Serviço desativado. Falta salvar as outras mudanças.")
        assertEquals(listOf("p1"), quemFaz("s1"))
        assertFalse(runBlocking { db.dao().service("s1")!!.active })
    }

    @Test
    fun `rotating while a change of who does a service fails says so inside the sheet`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER falha_vinculo BEFORE DELETE ON professional_services BEGIN SELECT RAISE(ABORT, 'disk full'); END",
        )
        girarGravando("Salvar serviço")
        val erro = "Não foi possível salvar. Seus dados anteriores foram preservados."
        ficaNaTela(erro)
        mostra("Editar serviço")
        val tras = janelas().first().semanticsOwner.rootSemanticsNode.walk()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }.toList()
        assertFalse("o erro não pode ficar atrás da folha: $tras", tras.any { it.contains(erro) })
        assertEquals(listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `rotating while saving a service whose chosen professional was just deleted closes the sheet`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        escrever("Nome do serviço", "Manicure completa")
        girarGravando("Salvar serviço") {
            db.openHelper.writableDatabase.execSQL("DELETE FROM professionals WHERE id = 'p2'")
        }
        naoMostra("Editar serviço", "Sair sem salvar?")
        assertEquals("Manicure completa", runBlocking { db.dao().service("s1") }!!.name)
        assertEquals(listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `rotating while removing the only hours of who does the services still warns the robot cannot book`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Ana")
        mostra("Segunda-feira")
        clicarPorDescricao("Remover horário de Segunda-feira, 09:00–18:00")
        mostra("Confirmar remoção")
        girarGravando("Remover")
        ficaNaTela("Horário removido. $SEM_JORNADA")
    }

    @Test
    fun `first hours for someone who does no service warn the robot cannot book, even when rotating`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Bia")
        mostra("Salvar jornada")
        clicarChipDia("Segunda-feira")
        clicar("Salvar jornada")
        ficaNaTela("$JORNADA_SALVA $SEM_JORNADA")

        // A falta já existia: outro dia para a mesma pessoa não repete o aviso.
        clicarChipDia("Terça-feira")
        clicar("Salvar jornada")
        espera("a segunda gravação não repete o aviso") { textos().any { it == JORNADA_SALVA } }

        runBlocking { db.dao().allWorkingHours().forEach { db.dao().deleteWorkingHours(it.id) } }
        espera("a lista precisa esvaziar") { textos().any { it == "Nenhum expediente cadastrado para este profissional." } }
        espera("a tela precisa liberar depois de salvar") { !chipDia("Quarta-feira").config.contains(SemanticsProperties.Disabled) }
        clicarChipDia("Quarta-feira")
        girarGravando("Salvar jornada")
        ficaNaTela("$JORNADA_SALVA $SEM_JORNADA")
        assertEquals(listOf(3), runBlocking { db.dao().allWorkingHours() }.map { it.dayOfWeek })
    }

    @Test
    fun `first hours of who does the services do not warn`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Ana")
        mostra("Salvar jornada")
        clicarChipDia("Segunda-feira")
        clicar("Salvar jornada")
        espera("a jornada precisa gravar sem aviso") { textos().any { it == JORNADA_SALVA } }
        assertFalse(textos().any { it.contains("o robô não consegue marcar horário") })
    }

    @Test
    fun `rotating while saving a day off still tells to check what is already booked`() {
        semearComJornada()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Bia")
        mostra("Folgas e bloqueios")
        clicar("Folgas e bloqueios")
        mostra("Salvar bloqueio")
        girarGravando("Salvar bloqueio")
        ficaNaTela("Bloqueio salvo. Confira os agendamentos já marcados.")
        assertEquals(1, runBlocking { db.dao().allTimeBlocks() }.size)
    }

    @Test
    fun `rotating while saving a new price still tells the booked hours keep the old one`() {
        semearComJornada()
        val inicio = System.currentTimeMillis() + Duration.ofDays(1).toMillis()
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Rita", "34999990000"))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", inicio, inicio + Duration.ofMinutes(45).toMillis(), "CONFIRMED", 4_500L),
            )
        }
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        escrever("Preço em reais", "60,00")
        girarGravando("Salvar serviço")
        ficaNaTela("Serviço salvo. 1 horário já marcado continua com o preço antigo.")
        assertEquals(6_000L, runBlocking { db.dao().service("s1") }!!.priceCents)
        naoMostra("Editar serviço", "Sair sem salvar?")
    }

    @OptIn(InternalComposeUiApi::class)
    private fun clicarPorDescricao(descricao: String) {
        val no = janelas().asReversed()
            .flatMap { it.semanticsOwner.rootSemanticsNode.walk().toList() }
            .firstOrNull {
                it.config.contains(SemanticsActions.OnClick) &&
                    it.walk().any { filho ->
                        filho.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                            .any { desc -> desc == descricao || desc.startsWith("$descricao, ") }
                    }
            }
            ?: error("nenhum botão '$descricao'; na tela: ${textos()}")
        check(no.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$descricao' recusou o toque" }
        assenta()
    }
}
