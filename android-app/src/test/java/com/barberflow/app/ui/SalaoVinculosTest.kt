package com.barberflow.app.ui

import androidx.compose.ui.state.ToggleableState
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Quem faz cada serviço (só do Salão): a tela aberta antes de os vínculos chegarem do banco não pode apagá-los. */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
internal class SalaoVinculosTest : SalaoVinculosTestBase() {
    @Test(timeout = 30_000)
    fun `editing a service before the links load cannot save and keeps who does it`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        try {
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
        } finally {
            chegou.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `professional services cannot be saved before the links load`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        try {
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
        } finally {
            chegou.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `new service does not wait for the links`() {
        semear()
        val naoChegou = CompletableDeferred<Unit>()
        try {
            abrir(vinculosDepoisDe(naoChegou))
            clicarDescricao("Adicionar serviço")
            mostra("Novo serviço", "Quem faz este serviço")
            assertFalse(desligado("Adicionar serviço"))
            assertEquals(ToggleableState.On, caixa("Ana"))
        } finally {
            naoChegou.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `new service waits for professionals to load before allowing save`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        try {
            abrir(
                vinculos = { db.dao().professionalServices() },
                profissionais = {
                    flow {
                        chegou.await()
                        emitAll(db.dao().professionals())
                    }
                },
            )
            clicarDescricao("Adicionar serviço")
            mostra("Novo serviço", "Quem faz este serviço")
            assertTrue("sem a equipe carregada não pode salvar serviço novo com zero vínculos", desligado("Adicionar serviço"))

            chegou.complete(Unit)
            mostra("Ana")
            espera("a folha precisa liberar quando a equipe chega") { !desligado("Adicionar serviço") }
            espera("a equipe precisa vir marcada") { caixa("Ana") == ToggleableState.On }
            clicar("Cancelar")
        } finally {
            chegou.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `new professional waits for services to load before allowing save and fills all services when loaded`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        try {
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
            clicarDescricao("Adicionar profissional")
            mostra("Novo profissional", "Serviços que faz")
            assertTrue("sem os serviços carregados não pode salvar profissional novo com zero vínculos", desligado("Adicionar profissional"))
            assertFalse("não pode avisar que não faz serviços antes de carregar", textos().any { it == "Não faz nenhum serviço ainda" })

            chegou.complete(Unit)
            mostra("Manicure")
            espera("a folha precisa liberar quando os serviços chegam") { !desligado("Adicionar profissional") }
            espera("o serviço precisa vir marcado") { caixa("Manicure") == ToggleableState.On }
            clicar("Cancelar")
        } finally {
            chegou.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `professional linked only to inactive service shows warning in list detail and new professional sheet`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s-inativo", "Tintura antiga", 60, 9_000L, active = false))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s-inativo"))
        }
        val servicosChegou = CompletableDeferred<Unit>()
        try {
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
            clicarDescricao("Adicionar profissional")
            mostra("Novo profissional", "Tintura antiga", "Não faz nenhum serviço ainda")
        } finally {
            servicosChegou.complete(Unit)
        }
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

        clicarDescricao("Adicionar serviço")
        mostra("Novo serviço")
        clicar("Bia")
        clicar("Cancelar")
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        clicar("Bia")
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Novo serviço")

        clicarDescricao("Adicionar profissional")
        mostra("Novo profissional")
        clicar("Manicure")
        clicar("Cancelar")
        mostra("Sair sem salvar?")
        clicar("Continuar editando")
        clicar("Manicure")
        clicar("Cancelar")
        naoMostra("Sair sem salvar?", "Novo profissional")
    }

    @Test(timeout = 30_000)
    fun `unticking every box survives rotation and still asks before leaving while the links reload`() {
        semear()
        var vinculos: () -> Flow<List<ProfessionalServiceEntity>> = { db.dao().professionalServices() }
        abrir(vinculos = { vinculos() })

        clicar("Ana")
        espera("os vínculos precisam chegar") { !desligado("Manicure") }
        clicar("Manicure")
        // Ao girar, os vínculos demoram: "nenhuma caixa marcada" não pode ser confundido com "nada mudou".
        val chegou = CompletableDeferred<Unit>()
        try {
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
        } finally {
            chegou.complete(Unit)
        }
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

    @Test(timeout = 30_000)
    fun `new service opened before the team loads still starts with everyone`() {
        semear()
        val chegou = CompletableDeferred<Unit>()
        try {
            abrir(
                vinculos = { db.dao().professionalServices() },
                profissionais = {
                    flow {
                        chegou.await()
                        emitAll(db.dao().professionals())
                    }
                },
            )
            clicarDescricao("Adicionar serviço")
            mostra("Novo serviço", "Carregando…")
            chegou.complete(Unit)
            mostra("Bia")
            espera("a equipe precisa vir marcada") { caixa("Ana") == ToggleableState.On }
            assertEquals(ToggleableState.On, caixa("Bia"))
            clicar("Cancelar")
            naoMostra("Sair sem salvar?", "Novo serviço")
        } finally {
            chegou.complete(Unit)
        }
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
        clicarDescricao("Adicionar serviço")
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
        clicarDescricao("Adicionar profissional")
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
}
