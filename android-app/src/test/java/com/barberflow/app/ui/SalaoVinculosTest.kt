package com.barberflow.app.ui

import android.os.Looper
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Quem faz cada serviço (só do Salão): a tela aberta antes de os vínculos chegarem do banco não pode apagá-los. */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class SalaoVinculosTest : ShellHarness() {
    override val semAnimacao = true

    private var tela: ActivityController<BarbeariaDefectsFlowActivity>? = null

    @After
    fun fecharTela() {
        tela?.let { runCatching { it.pause().stop().destroy() } }
        tela = null
        BarbeariaDefectsFlowActivity.contentProvider = null
    }

    @Test
    fun `editing a service before the links load cannot save and keeps who does it`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        abrir(vinculosDepoisDe(chegou))

        clicar("Manicure")
        mostra("Editar serviço", "Quem faz este serviço")
        assertTrue("salvar antes de carregar apagaria os vínculos", desligado("Salvar serviço"))
        assertTrue(desligado("Ana"))
        assertFalse("não pode afirmar que ninguém faz", textos().any { it.startsWith("Ninguém faz este serviço") })

        chegou.complete(Unit)
        espera("a folha precisa liberar quando os vínculos chegam") { !desligado("Salvar serviço") }
        assertEquals(ToggleableState.On, caixa("Ana"))
        assertEquals(ToggleableState.Off, caixa("Bia"))
        clicar("Salvar serviço")
        mostra("Serviço salvo.")
        assertEquals(listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `professional services cannot be saved before the links load`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        abrir(vinculosDepoisDe(chegou))

        clicar("Ana")
        mostra("Serviços que faz", "Salvar serviços")
        assertTrue("salvar antes de carregar apagaria os vínculos", desligado("Salvar serviços"))
        assertTrue(desligado("Manicure"))
        assertFalse(textos().any { it == "Não faz nenhum serviço ainda" })

        chegou.complete(Unit)
        espera("a tela precisa liberar quando os vínculos chegam") { !desligado("Salvar serviços") }
        assertEquals(ToggleableState.On, caixa("Manicure"))
        clicar("Salvar serviços")
        mostra("Serviços do profissional salvos.")
        assertEquals(listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `new service does not wait for the links`() {
        semear()
        abrir(vinculosDepoisDe(CompletableDeferred()))
        clicar("+ Adicionar")
        mostra("Novo serviço", "Quem faz este serviço")
        assertFalse(desligado("Adicionar serviço"))
        assertEquals(ToggleableState.On, caixa("Ana"))
    }

    @Test
    fun `new service waits for professionals to load before allowing save`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        abrir(
            vinculos = { db.dao().professionalServices() },
            profissionais = {
                flow {
                    chegou.await()
                    emitAll(db.dao().professionals())
                }
            },
        )
        clicar("+ Adicionar")
        mostra("Novo serviço", "Quem faz este serviço")
        assertTrue("sem a equipe carregada não pode salvar serviço novo com zero vínculos", desligado("Adicionar serviço"))

        chegou.complete(Unit)
        mostra("Ana")
        espera("a folha precisa liberar quando a equipe chega") { !desligado("Adicionar serviço") }
        espera("a equipe precisa vir marcada") { caixa("Ana") == ToggleableState.On }
        clicar("Cancelar")
    }

    @Test
    fun `new professional waits for services to load before allowing save and fills all services when loaded`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        abrir(
            vinculos = { db.dao().professionalServices() },
            servicos = {
                flow {
                    chegou.await()
                    emitAll(db.dao().services())
                }
            },
            esperarManicure = false,
        )
        mostra("Ana")
        clicarUltimo("+ Adicionar")
        mostra("Novo profissional", "Serviços que faz")
        assertTrue("sem os serviços carregados não pode salvar profissional novo com zero vínculos", desligado("Adicionar profissional"))
        assertFalse("não pode avisar que não faz serviços antes de carregar", textos().any { it == "Não faz nenhum serviço ainda" })

        chegou.complete(Unit)
        mostra("Manicure")
        espera("a folha precisa liberar quando os serviços chegam") { !desligado("Adicionar profissional") }
        espera("o serviço precisa vir marcado") { caixa("Manicure") == ToggleableState.On }
        clicar("Cancelar")
    }

    @Test
    fun `professional linked only to inactive service shows warning in list detail and new professional sheet`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s-inativo", "Tintura antiga", 60, 9_000L, active = false))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s-inativo"))
        }
        val servicosChegou = CompletableDeferred<Unit>()
        abrir(
            vinculos = { db.dao().professionalServices() },
            servicos = {
                flow {
                    servicosChegou.await()
                    emitAll(db.dao().services())
                }
            },
            esperarManicure = false,
        )
        mostra("Ana")
        assertFalse(
            "enquanto serviços não chegam, não pode acusar falta de serviço ativo",
            textos().any { it == "Não faz nenhum serviço ainda" },
        )

        servicosChegou.complete(Unit)
        mostra("Tintura antiga", "Não faz nenhum serviço ainda")

        clicar("Ana")
        mostra("Serviços que faz", "Tintura antiga", "Não faz nenhum serviço ainda")

        voltar()
        clicarUltimo("+ Adicionar")
        mostra("Novo profissional", "Tintura antiga", "Não faz nenhum serviço ainda")
    }

    @Test
    fun `saving services of a deleted professional says so`() {
        semear()
        // A lista da tela ainda mostra a profissional que já saiu do banco.
        val velha = MutableStateFlow(listOf(ProfessionalEntity("p-foi", "Carla")))
        abrir(vinculos = { db.dao().professionalServices() }, profissionais = { velha })
        clicar("Carla")
        mostra("Serviços que faz", "Salvar serviços")
        clicar("Manicure")
        clicar("Salvar serviços")
        mostra("Este profissional foi apagado. Volte e confira a lista.")
        assertFalse(textos().any { it == "Serviços do profissional salvos." })
        assertEquals(listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `changing who does an existing service asks before leaving and going back to the saved choice does not`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        mostra("Editar serviço")
        espera("os vínculos precisam chegar") { !desligado("Bia") }

        clicar("Bia")
        clicar("Cancelar")
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        assertEquals("a escolha não pode sumir ao continuar", ToggleableState.On, caixa("Bia"))

        // Desmarcou de novo: ficou igual ao que está gravado, então fecha direto.
        clicar("Bia")
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Editar serviço")
        assertEquals(listOf("p1"), quemFaz("s1"))

        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        clicar("Cancelar")
        mostra("Sair sem salvar?")
        clicar("Sair sem salvar")
        naoMostra("Sair sem salvar?", "Editar serviço")
        assertEquals("sair sem salvar não grava", listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `switching a service off says the change of who does it is still unsaved`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        clicar("Serviço ativo")
        mostra("Serviço desativado. Falta salvar as outras mudanças.")
        assertEquals(listOf("p1"), quemFaz("s1"))
    }

    @Test
    fun `changing the services of a professional asks before leaving until they are saved`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Bia")
        mostra("Serviços que faz")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }

        clicar("Manicure")
        voltar()
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        assertEquals(ToggleableState.On, caixa("Manicure"))

        clicar("Manicure")
        voltar()
        naoMostra("Sair sem salvar?", "Serviços que faz")

        clicar("Bia")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        clicar("Salvar serviços")
        mostra("Serviços do profissional salvos.")
        voltar()
        naoMostra("Sair sem salvar?", "Serviços que faz")
        assertEquals(setOf("p1", "p2"), quemFaz("s1").toSet())

        clicar("Bia")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        voltar()
        mostra("Sair sem salvar?")
        clicar("Sair sem salvar")
        naoMostra("Sair sem salvar?", "Serviços que faz")
        assertEquals("sair sem salvar não grava", setOf("p1", "p2"), quemFaz("s1").toSet())
    }

    @Test
    fun `new service and new professional ask before leaving when only the boxes changed`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })

        clicar("+ Adicionar")
        mostra("Novo serviço")
        clicar("Bia")
        clicar("Cancelar")
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        clicar("Bia")
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Novo serviço")

        clicarUltimo("+ Adicionar")
        mostra("Novo profissional")
        clicar("Manicure")
        clicar("Cancelar")
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        clicar("Manicure")
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Novo profissional")
    }

    @Test
    fun `unticking every box survives rotation and still asks before leaving while the links reload`() {
        semear()
        var vinculos: () -> Flow<List<ProfessionalServiceEntity>> = { db.dao().professionalServices() }
        abrir(vinculos = { vinculos() })

        clicar("Ana")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        // Ao girar, os vínculos demoram: "nenhuma caixa marcada" não pode ser confundido com "nada mudou".
        val chegou = CompletableDeferred<Unit>()
        vinculos = vinculosDepoisDe(chegou)
        tela!!.recreate()
        assenta()
        mostra("Serviços que faz")
        assertTrue("os vínculos ainda não podem ter chegado", desligado("Manicure"))
        voltar()
        mostra("Sair sem salvar?")
        clicar("Continuar editando")

        chegou.complete(Unit)
        espera("a tela precisa liberar quando os vínculos chegam") { !desligado("Manicure") }
        assertEquals("a escolha não pode sumir ao girar", ToggleableState.Off, caixa("Manicure"))
        voltar()
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        clicar("Salvar serviços")
        mostra("Serviços do profissional salvos.")
        assertEquals(emptyList<String>(), quemFaz("s1"))
    }

    @Test
    fun `a service just saved stays ticked while the database list is still the old one`() {
        semear()
        val antiga = listOf(ProfessionalServiceEntity("p1", "s1"))
        val lista = MutableStateFlow(antiga)
        abrir(vinculos = { lista })
        clicar("Bia")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        clicar("Salvar serviços")
        mostra("Serviços do profissional salvos.")
        espera("a tela precisa liberar depois de salvar") { !desligado("Manicure") }
        assenta()
        assertEquals("a lista antiga não pode desmarcar o que acabou de ser salvo", ToggleableState.On, caixa("Manicure"))

        lista.value = antiga + ProfessionalServiceEntity("p2", "s1")
        assenta()
        assertEquals(ToggleableState.On, caixa("Manicure"))
        voltar()
        naoMostra("Sair sem salvar?", "Serviços que faz")
        assertEquals(setOf("p1", "p2"), quemFaz("s1").toSet())
    }

    @Test
    fun `ticking and unticking counts as nothing changed and the screen follows the database again`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        clicar("Bia")
        runBlocking { db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s1")) }
        espera("a folha precisa acompanhar o banco") { caixa("Bia") == ToggleableState.On }
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Editar serviço")
        assertEquals(setOf("p1", "p2"), quemFaz("s1").toSet())
    }

    @Test
    fun `new service opened before the team loads still starts with everyone`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        abrir(
            vinculos = { db.dao().professionalServices() },
            profissionais = {
                flow {
                    chegou.await()
                    emitAll(db.dao().professionals())
                }
            },
        )
        clicar("+ Adicionar")
        mostra("Novo serviço", "Nenhum profissional cadastrado ainda.")
        chegou.complete(Unit)
        mostra("Bia")
        espera("a equipe precisa vir marcada") { caixa("Ana") == ToggleableState.On }
        assertEquals(ToggleableState.On, caixa("Bia"))
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Novo serviço")
    }

    @Test
    fun `opening the team from the guide with unsaved boxes asks first and continuing keeps them`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Bia")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")

        irPeloPassoAPasso()
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        assertEquals("a escolha não pode sumir ao continuar", ToggleableState.On, caixa("Manicure"))

        irPeloPassoAPasso()
        mostra("Sair sem salvar?")
        clicar("Sair sem salvar")
        naoMostra("Sair sem salvar?", "Serviços que faz")
        assertEquals("sair sem salvar não grava", listOf("p1"), quemFaz("s1"))

        // Sem nada por salvar, o passo a passo volta para a lista sem perguntar.
        clicar("Bia")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        assertEquals("a escolha descartada não pode voltar", ToggleableState.Off, caixa("Manicure"))
        irPeloPassoAPasso()
        naoMostra("Sair sem salvar?", "Serviços que faz")
    }

    @Test
    fun `rotating while saving the services of a professional finishes saving and leaves without asking`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Bia")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        girarGravando("Salvar serviços")

        espera("a gravação tem de sobreviver ao giro") { quemFaz("s1").toSet() == setOf("p1", "p2") }
        mostra("Serviços que faz")
        espera("a tela precisa liberar") { !desligado("Manicure") }
        assertEquals(ToggleableState.On, caixa("Manicure"))
        assenta()
        voltar()
        naoMostra("Sair sem salvar?", "Serviços que faz")
    }

    @Test
    fun `rotating while adding a service keeps who does it and closes the sheet`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("+ Adicionar")
        mostra("Novo serviço")
        escrever("Nome do serviço", "Escova")
        escrever("Duração em minutos", "40")
        escrever("Preço em reais", "55,00")
        clicar("Bia")
        girarGravando("Adicionar serviço")

        espera("a gravação tem de sobreviver ao giro") { runBlocking { db.dao().allServices() }.any { it.name == "Escova" } }
        val novo = runBlocking { db.dao().allServices() }.single { it.name == "Escova" }
        assertEquals("só quem ficou marcada faz o serviço novo", listOf("p1"), quemFaz(novo.id))
        naoMostra("Novo serviço", "Sair sem salvar?")
    }

    @Test
    fun `rotating while adding a professional keeps the chosen services and closes the sheet`() {
        semear()
        runBlocking { db.dao().saveService(ServiceEntity("s2", "Pedicure", 45, 5_000L)) }
        abrir(vinculos = { db.dao().professionalServices() })
        mostra("Pedicure")
        clicarUltimo("+ Adicionar")
        mostra("Novo profissional")
        escrever("Nome do profissional", "Carla")
        clicar("Manicure")
        girarGravando("Adicionar profissional")

        espera("a gravação tem de sobreviver ao giro") { runBlocking { db.dao().allProfessionals() }.any { it.name == "Carla" } }
        val nova = runBlocking { db.dao().allProfessionals() }.single { it.name == "Carla" }
        assertEquals(listOf("s2"), runBlocking { db.dao().professionalServicesForProfessional(nova.id) }.map { it.serviceId })
        naoMostra("Novo profissional", "Sair sem salvar?")
    }

    @Test
    fun `rotating while saving only who does a service closes the sheet`() {
        semear()
        abrir(vinculos = { db.dao().professionalServices() })
        clicar("Manicure")
        espera("os vínculos precisam chegar") { !desligado("Bia") }
        clicar("Bia")
        girarGravando("Salvar serviço")

        espera("a gravação tem de sobreviver ao giro") { quemFaz("s1").toSet() == setOf("p1", "p2") }
        naoMostra("Editar serviço", "Sair sem salvar?")
    }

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
        clicar("Remover")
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
        clicar("Remover")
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

    private fun semearComJornada() {
        semear()
        runBlocking {
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 2, 9 * 60, 18 * 60))
        }
    }

    private fun irPeloPassoAPasso() {
        clicar("Hoje")
        clicar("Instalação")
        clicar("Ajuda")
        mostra("Cadastrar equipe")
        clicar("Cadastrar equipe")
    }

    /** Toca em gravar com o banco ocupado e gira a tela antes de a gravação conseguir terminar. */
    private fun girarGravando(rotulo: String, antesDeGravar: () -> Unit = {}) {
        val soltar = CountDownLatch(1)
        val ocupado = CountDownLatch(1)
        val dono = thread { db.runInTransaction { ocupado.countDown(); soltar.segura(); antesDeGravar() } }
        try {
            assertTrue(ocupado.await(10, TimeUnit.SECONDS))
            clicar(rotulo)
            Thread.sleep(100)
            tela!!.recreate()
            assenta()
        } finally {
            soltar.countDown()
            dono.join(10_000)
        }
    }

    private fun escrever(campo: String, valor: String) {
        val no = nos().first { it.config.contains(SemanticsActions.SetText) && it.temTexto(campo) }
        check(no.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(valor))) { "o campo '$campo' recusou o texto" }
        assenta()
    }

    private fun semear() = runBlocking {
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
    }

    private fun quemFaz(serviceId: String) =
        runBlocking { db.dao().professionalServicesForService(serviceId).map { it.professionalId } }

    private fun vinculosDepoisDe(chegou: CompletableDeferred<Unit>): () -> Flow<List<ProfessionalServiceEntity>> = {
        flow {
            chegou.await()
            emitAll(db.dao().professionalServices())
        }
    }

    private fun abrir(
        vinculos: () -> Flow<List<ProfessionalServiceEntity>>,
        profissionais: () -> Flow<List<ProfessionalEntity>> = { db.dao().professionals() },
        servicos: () -> Flow<List<ServiceEntity>> = { db.dao().services() },
        esperarManicure: Boolean = true,
    ) {
        val flows = OperationalDataFlows(
            services = servicos,
            professionals = profissionais,
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
            professionalServices = vinculos,
        )
        BarbeariaDefectsFlowActivity.contentProvider = {
            OperationalApp(
                db = db,
                initialState = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                dataFlows = flows,
            )
        }
        tela = Robolectric.buildActivity(BarbeariaDefectsFlowActivity::class.java).setup()
        assenta()
        if (esperarManicure) mostra("Manicure")
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun assenta() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            janelas().forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun janelas() = (
        listOf(tela!!.get().window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        ).filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }

    /** Da janela de cima para a de baixo. */
    @OptIn(InternalComposeUiApi::class)
    private fun nos(): List<SemanticsNode> =
        janelas().asReversed().flatMap { it.semanticsOwner.rootSemanticsNode.walk().toList() }

    private fun textos(): List<String> =
        nos().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { texto -> texto.text } }

    private fun espera(motivo: String, pronto: () -> Boolean) {
        var tentativas = 0
        while (!pronto() && tentativas++ < 40) {
            Thread.sleep(25)
            assenta()
        }
        assertTrue("$motivo; na tela: ${textos()}", pronto())
    }

    private fun mostra(vararg esperados: String) =
        espera("esperava ${esperados.toList()}") { textos().let { on -> esperados.all { e -> on.any { it.contains(e) } } } }

    /** A faixa de "salvo" some pelo relógio de verdade, não pelo simulado: adiantar o Looper não a fecharia. */
    private fun passaOTempoDoAviso() {
        Thread.sleep(FEEDBACK_SUCCESS_DURATION_MS + 500L)
        assenta()
    }

    private fun ficaNaTela(aviso: String) {
        mostra(aviso)
        passaOTempoDoAviso()
        mostra(aviso)
    }

    private fun naoMostra(vararg proibidos: String) =
        espera("não esperava ${proibidos.toList()}") { textos().none { it in proibidos } }

    private fun voltar() {
        tela!!.get().onBackPressedDispatcher.onBackPressed()
        assenta()
    }

    private fun clicarUltimo(rotulo: String) {
        val no = nos().last { it.config.contains(SemanticsActions.OnClick) && it.temTexto(rotulo) }
        check(no.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$rotulo' recusou o toque" }
        assenta()
    }

    private fun SemanticsNode.temTexto(rotulo: String) =
        walk().any { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }

    private fun SemanticsNode.temDescricao(descricao: String) =
        walk().any { no ->
            no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it == descricao || it.startsWith("$descricao, ") }
        }

    private fun botao(rotulo: String): SemanticsNode =
        nos().firstOrNull { it.config.contains(SemanticsActions.OnClick) && it.temTexto(rotulo) }
            ?: error("nenhum botão '$rotulo'; na tela: ${textos()}")

    private fun chipDia(descricao: String): SemanticsNode =
        nos().firstOrNull { it.config.contains(SemanticsActions.OnClick) && it.temDescricao(descricao) }
            ?: error("nenhum chip '$descricao'; na tela: ${textos()}")

    private fun desligado(rotulo: String) = botao(rotulo).config.contains(SemanticsProperties.Disabled)

    private fun caixa(rotulo: String): ToggleableState =
        nos().first { it.config.contains(SemanticsProperties.ToggleableState) && it.temTexto(rotulo) }
            .config[SemanticsProperties.ToggleableState]

    private fun clicar(rotulo: String) {
        check(botao(rotulo).config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$rotulo' recusou o toque" }
        assenta()
    }

    private fun clicarChipDia(descricao: String) {
        check(chipDia(descricao).config[SemanticsActions.OnClick].action!!.invoke()) { "o chip '$descricao' recusou o toque" }
        assenta()
    }
}

private const val SEM_NINGUEM = "Sem ninguém para fazer os serviços, o robô não consegue marcar horário."
private const val JORNADA_SALVA = "Jornada salva. Agendamentos existentes foram preservados."
private const val SEM_JORNADA = "Sem jornada de quem faz os serviços, o robô não consegue marcar horário."
