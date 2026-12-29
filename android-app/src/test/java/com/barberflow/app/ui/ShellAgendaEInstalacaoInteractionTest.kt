package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.licensing.DeviceCode
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Toque, botão voltar do Android e rotação — parte 1 (Instalação inicial, Funcionamento, Saúde, voltar/abas, novo
 * agendamento/remarcar/cancelar, Hoje e passo a passo do robô/bateria). Cada teste roda num Robolectric novo
 * ([FreshSandboxRunner]): o Compose guarda o Looper do primeiro teste num estado estático e, nos testes seguintes,
 * a tela deixaria de recompor depois do primeiro toque.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class ShellAgendaEInstalacaoInteractionTest : ShellInteractionTestBase() {
    @Test(timeout = 30_000) fun `the pill opens Instalacao and a row opens its item`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.click("Instalação")
        activity.shows("Para o robô funcionar", "Cópia de segurança")
        activity.click("Cópia de segurança")
        activity.shows("Fazer cópia agora")
        activity.doesNotShow("Dados de exemplo", "Adicionar dados de demonstração")
        assertTrue(
            "Cópia de segurança não deve citar demonstração; tem: ${texts(activity)}",
            texts(activity).none { it.contains("demonstração", ignoreCase = true) },
        )
    }

    @Test(timeout = 30_000) fun `Restaurar copia document picker accepts json plain text and octet-stream backups`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)))
        activity.shows("Restaurar cópia")
        activity.click("Restaurar cópia")

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("Tocar em Restaurar cópia deve abrir o seletor de documentos", started)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.action)
        val mimeTypes = started.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList().orEmpty()
        assertTrue("seletor deve aceitar application/json; veio: $mimeTypes", "application/json" in mimeTypes)
        assertTrue("seletor deve aceitar text/plain; veio: $mimeTypes", "text/plain" in mimeTypes)
        assertTrue("seletor deve aceitar application/octet-stream; veio: $mimeTypes", "application/octet-stream" in mimeTypes)
    }

    @Test(timeout = 30_000) fun `Ajuda pill reopens the orientation`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.click("Ajuda")
        activity.shows(
            "Vamos preparar seu salão",
            "5 passos. Leva uns 10 minutos.",
            "Serviços",
            "Cadastrar serviço",
            "Ir para a agenda",
        )
        val descriptions = roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        assertTrue(
            "esperava botão com descrição 'Ver como o robô responde'; tem: $descriptions",
            "Ver como o robô responde" in descriptions,
        )
        activity.doesNotShow("4. Experimente sem WhatsApp", "Ver dados de demonstração")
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
            "Ajuda não deve citar teste técnico; tem: $allTexts",
            allTexts.none { it.contains("teste técnico", ignoreCase = true) },
        )
        assertTrue(
            "Ajuda não deve citar validação em aparelho físico; tem: $allTexts",
            allTexts.none { it.contains("validação em aparelho físico", ignoreCase = true) },
        )
    }

    @Test(timeout = 30_000) fun `Funcionamento shows simple status, saves chosen timezone, and keeps support tools collapsed`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Como está o robô", "Horário da agenda", "Horário de Brasília", "Salvar horário", "Ferramentas de suporte")
        assertFalse("as ferramentas de suporte começam recolhidas", texts(activity).any { it == "Saúde do sistema" })
        assertFalse("o teste de mensagens não pode estar aberto sem o dono pedir", texts(activity).any { it == "Teste de mensagens" })

        activity.click("Acre")
        activity.click("Salvar horário")
        activity.shows("Fuso horário salvo.")
        assertTrue(
            "mensagem de fuso salvo não deve trazer jargão técnico; tem: ${texts(activity)}",
            texts(activity).none { it.contains("Instantes dos agendamentos") },
        )
        val saved = awaitDb({ db.dao().settingsValue() }, { it?.timezone == "America/Rio_Branco" })
        assertEquals("America/Rio_Branco", saved?.timezone)

        activity.click("Ferramentas de suporte")
        activity.shows("Saúde do sistema")
        assertFalse(
            "o acesso ao teste técnico não deve mais aparecer nas ferramentas de suporte",
            texts(activity).any { it.contains("Teste técnico") },
        )
        activity.doesNotShow(
            "Teste técnico (pausa o atendimento real)",
            "Teste de mensagens",
            "Autorizo a resposta automática de teste.",
        )
    }

    @Test(timeout = 30_000) fun `HealthPanel Ja conferi clears uncertain alert by marking rows failed without resending`() {
        runBlocking {
            db.dao().enqueue(
                OutboxEntity(
                    id = "unc-1",
                    conversationId = "chat-uncertain",
                    body = "Horário confirmado",
                    deduplicationKey = "confirm:unc-1",
                    state = "UNCERTAIN",
                    attempts = 1,
                ),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("1 resposta precisa de conferência nas conversas", "Ferramentas de suporte")

        activity.click("Ferramentas de suporte")
        activity.shows(
            "Saúde do sistema",
            "Confira as conversas com resultado incerto. Elas não serão repetidas automaticamente.",
            "Já conferi",
        )

        activity.click("Já conferi")
        val updated = awaitDb({ db.dao().outboxMessage("unc-1") }, { it?.state == "FAILED" })
        assertEquals("FAILED", updated?.state)
        activity.shows("Respostas incertas marcadas como conferidas. Nada foi reenviado.")
        activity.doesNotShow("Já conferi")
    }

    @Test(timeout = 30_000) fun `Funcionamento shows dismissed confirmation warning after later Sent and clears on Ja conferi`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.barberflow.app.messaging.MessagingSettings(context)
        val warning =
            "A resposta para João já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        try {
            settings.clearLocalData()
            settings.recordDismissedConfirmationWarning(warning, System.currentTimeMillis() - 60_000L)
            settings.recordOperationalResult(com.barberflow.app.messaging.SendResult.Sent)

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows(
                "1 confirmação gravada na agenda não foi enviada — confira no WhatsApp",
                "Último aviso do robô",
                warning,
                "O robô respondeu à última mensagem.",
                "Já conferi",
            )

            activity.click("Já conferi")
            activity.shows("Avisos de confirmação marcados como conferidos. Nada foi reenviado.")
            activity.doesNotShow(warning, "Já conferi")
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            activity.shows("O robô respondeu à última mensagem.")
        } finally {
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000) fun `Funcionamento shows uncertain card without opening support tools, clears both alerts and refuses when maintenance lock is busy`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.barberflow.app.messaging.MessagingSettings(context)
        val warning =
            "A resposta para Marcos já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        try {
            settings.clearLocalData()

            // 1) Só resposta incerta: cartão e botão "Já conferi" aparecem sem abrir "Ferramentas de suporte".
            runBlocking {
                db.dao().enqueue(
                    OutboxEntity(
                        id = "unc-func-1",
                        conversationId = "chat-func-1",
                        body = "Horário confirmado para Marcos",
                        deduplicationKey = "confirm:unc-func-1",
                        state = "UNCERTAIN",
                        attempts = 1,
                    ),
                )
            }
            val single = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            single.shows(
                "1 resposta precisa de conferência nas conversas",
                "1 resposta com resultado incerto. Confira a conversa no WhatsApp.",
                "Já conferi",
            )
            single.doesNotShow("Saúde do sistema")

            single.click("Já conferi")
            val clearedSingle = awaitDb({ db.dao().outboxMessage("unc-func-1") }, { it?.state == "FAILED" })
            assertEquals("FAILED", clearedSingle?.state)
            single.shows("Respostas incertas marcadas como conferidas. Nada foi reenviado.")
            single.doesNotShow("Já conferi", "1 resposta com resultado incerto. Confira a conversa no WhatsApp.")

            // 2) Respostas incertas + aviso de confirmação juntos: recusa com trava ocupada sem limpar nada, e limpa ambos depois.
            runBlocking {
                db.dao().enqueue(
                    OutboxEntity(
                        id = "unc-func-2",
                        conversationId = "chat-func-2",
                        body = "Horário confirmado para Pedro",
                        deduplicationKey = "confirm:unc-func-2",
                        state = "UNCERTAIN",
                        attempts = 1,
                    ),
                )
                db.dao().enqueue(
                    OutboxEntity(
                        id = "unc-func-3",
                        conversationId = "chat-func-3",
                        body = "Horário confirmado para Lucas",
                        deduplicationKey = "confirm:unc-func-3",
                        state = "UNCERTAIN",
                        attempts = 1,
                    ),
                )
            }
            settings.recordDismissedConfirmationWarning(warning, System.currentTimeMillis() - 60_000L)

            val both = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            both.shows(
                "2 respostas com resultado incerto. Confira as conversas no WhatsApp.",
                warning,
                "Já conferi",
            )
            both.doesNotShow("Saúde do sistema")

            val enteredMaintenance = CompletableDeferred<Unit>()
            val releaseMaintenance = CompletableDeferred<Unit>()
            val maintenanceJob = CoroutineScope(Dispatchers.IO).launch {
                DataMaintenanceLock.withMaintenance {
                    enteredMaintenance.complete(Unit)
                    releaseMaintenance.await()
                }
            }
            try {
                runBlocking { enteredMaintenance.await() }
                assertTrue(DataMaintenanceLock.isMaintenanceActive)

                both.click("Já conferi")
                both.shows("Não foi possível marcar como conferido agora. Tente novamente.")
                assertTrue(
                    "com a trava ocupada não pode fingir que limpou; textos: ${texts(both)}",
                    texts(both).none { it.contains("marcados como conferidos") || it.contains("marcadas como conferidas") },
                )
                assertEquals("UNCERTAIN", runBlocking { db.dao().outboxMessage("unc-func-2")?.state })
                assertEquals("UNCERTAIN", runBlocking { db.dao().outboxMessage("unc-func-3")?.state })
                assertEquals(1, settings.dismissedConfirmationWarnings.size)
                both.shows("Já conferi", "2 respostas com resultado incerto. Confira as conversas no WhatsApp.", warning)
            } finally {
                releaseMaintenance.complete(Unit)
                runBlocking { maintenanceJob.join() }
            }
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            both.click("Já conferi")
            assertEquals("FAILED", awaitDb({ db.dao().outboxMessage("unc-func-2")?.state }, { it == "FAILED" }))
            assertEquals("FAILED", awaitDb({ db.dao().outboxMessage("unc-func-3")?.state }, { it == "FAILED" }))
            both.shows("Respostas incertas e avisos de confirmação marcados como conferidos. Nada foi reenviado.")
            both.doesNotShow("Já conferi", warning, "2 respostas com resultado incerto. Confira as conversas no WhatsApp.")
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        } finally {
            settings.clearLocalData()
        }
    }

    // --- o botão voltar do Android (Foco 4) ---

    @Test(timeout = 30_000) fun `back walks item to Instalacao to the origin tab to Hoje and then leaves the app`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)).navigate(Destination.InstalacaoItem(InstallItem.COPIA)))
        activity.shows("Fazer cópia agora")

        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Robô do WhatsApp".uppercase(), "Cópia de segurança")
        assertFalse(activity.isFinishing)

        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Novo agendamento", *barLabels.toTypedArray())
        assertFalse(activity.isFinishing)

        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("PREVISTO NO DIA")
        assertFalse(activity.isFinishing)

        activity.onBackPressedDispatcher.onBackPressed(); settle()
        assertTrue("de Hoje o voltar sai do app", activity.isFinishing)
    }

    @Test(timeout = 30_000) fun `bottom bar tap moves between tabs`() {
        val activity = launch(AppNavigationState())
        activity.click("Clientes")
        activity.shows("Nenhum cliente ainda", "Cadastrar à mão")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("PREVISTO NO DIA")
    }

    // --- novo agendamento e remarcar/cancelar (contrato para as Tasks 3-5) ---

    @Test(timeout = 30_000) fun `new appointment opens from Agenda and from Hoje, hides the bottom bar and goes back to where it came from`() {
        val fromAgenda = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        fromAgenda.click("Novo agendamento")
        fromAgenda.shows("Confirmar agendamento", "Cliente".uppercase(), "Quando".uppercase())
        // "Hoje" também é um dia da tela de novo agendamento: a barra inferior some se as outras abas somem
        fromAgenda.doesNotShow(*barLabels.filter { it != "Hoje" }.toTypedArray())
        fromAgenda.onBackPressedDispatcher.onBackPressed(); settle()
        fromAgenda.shows("Semana", *barLabels.toTypedArray())

        controller?.let { runCatching { it.pause().stop().destroy() } }
        val fromHoje = launch(AppNavigationState())
        fromHoje.click("Novo agendamento")
        fromHoje.shows("Confirmar agendamento")
        fromHoje.onBackPressedDispatcher.onBackPressed(); settle()
        fromHoje.shows("PREVISTO NO DIA")
    }

    // Mora aqui (e não no ShellScreensTest) porque lê dados do Room, e só o FreshSandboxRunner recompõe quando eles chegam.
    @Test(timeout = 30_000) fun `new appointment arrives with what the tap already knew`() {
        // 2031-02-03 é segunda-feira; serviço de 15 min na janela 09:00-18:00 tem um horário às 14:45.
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 15, 5_000L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 1, 9 * 60, 18 * 60))
        }
        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03", time = "14:45", professionalId = "p2")))
        // o profissional do toque vem escolhido (com 2 ativos nada o escolheria sozinho) e a data e a hora viram o resumo do rodapé
        activity.shows("Horários livres de Bruno", "14:45 às 15:00")
        activity.doesNotShow("Horários livres de Rafael")
        val summary = texts(activity).first { "14:45 às 15:00" in it }
        assertTrue("o resumo precisa trazer a data pedida (3 de fev de 2031); veio: $summary", "3 de fev" in summary && "2031" in summary)
    }

    @Test(timeout = 30_000) fun `a prefilled time survives when the working hours arrive after the screen opened`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 15, 5_000L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        }
        val releaseWorkingHours = CompletableDeferred<Unit>()
        val flows = OperationalDataFlows(
            services = { db.dao().services() },
            professionals = { db.dao().professionals() },
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = {
                flow {
                    releaseWorkingHours.await()
                    emitAll(db.dao().workingHours())
                }
            },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
            professionalServices = { db.dao().professionalServices() },
            conversations = { db.dao().conversations() },
        )
        val activity = launchWithFlows(
            AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03", time = "14:45", professionalId = "p1")),
            flows,
        )
        activity.shows("Horários livres de Rafael")
        Thread.sleep(300); settle() // tempo para o efeito de reconciliar rodar enquanto workingHoursLoaded ainda é false
        runBlocking { db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60)) }
        releaseWorkingHours.complete(Unit)
        // o expediente chegou de verdade: o horário trazido pelo toque (14:45) tem de continuar escolhido
        activity.shows("14:45", "14:45 às 15:00")
    }

    @Test(timeout = 30_000) fun `an appointment opens the cancel and reschedule actions from the host`() {
        // a Agenda abre no dia de hoje: o agendamento é de hoje (meio-dia no fuso padrão do app)
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        assumeNotNearMidnight(zone)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", ""))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.showsInDescription("Maria")
        activity.clickByDescriptionContaining("Maria") // o cartão inteiro é o botão
        // folha curta: o resumo, "Remarcar horário" já ligado e "Cancelar agendamento" à vista, sem grade de horários
        activity.shows("Confirmado", "Remarcar horário", "Cancelar agendamento")
        activity.doesNotShow("Confirmar novo horário", "Novo dia".uppercase(), "Novo horário".uppercase())
        assertFalse("Remarcar horário nasce desligado", activity.isDisabled("Remarcar horário"))
        activity.click("Cancelar agendamento")
        activity.shows("Cancelar este agendamento?", "O horário será liberado na agenda.")
    }

    @Test(timeout = 30_000) fun `Remarcar horario opens the second step with the grid and a confirm button that waits for a time`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        assumeNotNearMidnight(zone)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.showsInDescription("Maria")
        activity.clickByDescriptionContaining("Maria")
        // o telefone aparece com máscara, nunca cru
        activity.shows("(11) 90000-0001", "Remarcar horário")
        activity.doesNotShow("11900000001")
        activity.click("Remarcar horário")
        // passo 2: a grade de novo dia/horário e o botão de confirmar (desligado até escolher horário); sai a escolha de cancelar
        activity.shows("Remarcar", "Novo dia".uppercase(), "Novo horário".uppercase(), "Confirmar novo horário")
        activity.doesNotShow("Cancelar agendamento", "Remarcar horário")
        assertTrue("sem horário escolhido o botão de confirmar fica desligado", activity.isDisabled("Confirmar novo horário"))
    }

    @Test(timeout = 30_000) fun `reschedule sheet closes when its appointment is deleted from the database`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        assumeNotNearMidnight(zone)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.showsInDescription("Maria")
        activity.clickByDescriptionContaining("Maria")
        activity.shows("Confirmado", "Remarcar horário", "Cancelar agendamento")

        runBlocking {
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL("DELETE FROM appointments WHERE id = 'a1'")
            }
        }
        settle()
        activity.shows("Nenhum agendamento neste dia.")
        settle()
        activity.doesNotShow("Remarcar horário", "Cancelar agendamento")
    }

    // --- Hoje ---

    @Test(timeout = 30_000) fun `Hoje never says the robot is on without proof, Ativar goes to Ativacao without license, and Ligar goes to Clientes when licensed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.barberflow.app.messaging.MessagingSettings(context)
        var keysDir: File? = null
        try {
            val fresh = launch(AppNavigationState())
            // num aparelho novo (sem ativação) o robô não pode aparecer como ligado e o banner aponta para Ativação
            fresh.shows("Ative o aparelho para o robô responder", "Ativar")
            fresh.doesNotShow("Robô respondendo no WhatsApp")
            fresh.click("Ativar")
            fresh.shows("Ativação", "Código deste aparelho")
            fresh.doesNotShow(*barLabels.toTypedArray())

            // num aparelho ativado com robô desligado, o banner aponta para Clientes (filtro Com você)
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
            }
            ActivationRuntime.setForTest(activationController)
            settings.operationalEnabled = false
            settings.setListenerConnected(false)
            settings.paused = true

            // recém-ativado e sem os passos do robô, o banner aponta para o passo a passo (Resolver -> RoboGuia)
            val semPassos = relaunch(AppNavigationState())
            semPassos.shows("Termine o passo a passo “Ligar o robô”.", "Resolver")
            semPassos.doesNotShow("Robô respondendo no WhatsApp", "Robô desligado no WhatsApp", "Ligar")
            semPassos.click("Resolver")
            semPassos.shows("Ligar o robô do WhatsApp", "Passo 1 de 3", "Aceitar o termo do robô")
            semPassos.doesNotShow(*barLabels.toTypedArray())

            // com todos os pré-requisitos prontos e robô pausado, o banner aponta para Clientes (lista Todos)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            installFakeWhatsAppBusiness(context)
            settings.operationalEnabled = true
            settings.setListenerConnected(true)
            settings.paused = true

            val licensedOff = relaunch(AppNavigationState())
            licensedOff.shows("Robô desligado no WhatsApp", "Ligar")
            licensedOff.doesNotShow("Robô respondendo no WhatsApp")
            licensedOff.click("Ligar")
            licensedOff.shows("Nenhum cliente ainda", *barLabels.toTypedArray())
            licensedOff.doesNotShow("Robô desligado no WhatsApp")
            assertEquals("Clientes", licensedOff.selectedBarTab())

            // Com um cliente cadastrado e ninguém esperando, o "Ligar" abre a lista INTEIRA (Todos). Em "Com você" a pessoa veria
            // "O robô está cuidando de todas as conversas." logo abaixo do aviso de que o robô está desligado.
            runBlocking { db.dao().saveClient(ClientEntity("c-ligar", "André Souza", "(34) 99811-2020")) }
            val comCliente = relaunch(AppNavigationState())
            comCliente.shows("Robô desligado no WhatsApp", "Ligar")
            comCliente.click("Ligar")
            comCliente.showsUnmerged("André Souza")
            assertEquals("Clientes", comCliente.selectedBarTab())
            assertEquals("o banner abre Todos, não Com você", true, comCliente.filtroEscolhido("Todos"))
            comCliente.doesNotShow("Ninguém esperando você", "O robô está cuidando de todas as conversas.")
        } finally {
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            settings.clearLocalData()
            keysDir?.deleteRecursively()
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp") // tela alta: a lista de Hoje só compõe o que cabe na janela
    @Test(timeout = 30_000) fun `the next appointment of today shows up on Hoje and a tap on it opens cancel and reschedule`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        val now = java.time.ZonedDateTime.now(zone)
        val minutesToMidnight = java.time.Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMinutes()
        org.junit.Assume.assumeTrue("perto da meia-noite o 'hoje' do teste e o do app podem divergir", minutesToMidnight > 20)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", ""))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = now.plusMinutes(10).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
            // cancelado e de outro dia não podem entrar na conta de hoje
            db.dao().insertAppointment(AppointmentEntity("a2", "c1", "p1", "s1", start + 600_000L, start + 2_400_000L, "CANCELLED"))
        }
        val activity = launch(AppNavigationState())
        activity.shows("Maria", "Corte · Rafael", "R$ 50")
        activity.click("Maria")
        activity.shows("Confirmado", "Cancelar agendamento")
    }

    // --- Instalação: o robô nunca aparece ligado sem prova ---

    @Test(timeout = 30_000) fun `on a fresh device Instalacao asks for attention, never says all good, and the robot switch is off and locked`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = com.barberflow.app.messaging.MessagingSettings(context).let { it.paused to it.operationalEnabled }
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows("Atenção", "Ativar o aparelho", "Informe o código de ativação", "Robô ligado", "Ative o aparelho para poder ligar")
        activity.doesNotShow("Tudo certo", "Ative este aparelho para o robô poder responder.")
        val switches = roots(activity).flatMap { it.walk().toList() }.filter { it.config.contains(SemanticsProperties.ToggleableState) }
        assertEquals("a chave Robô ligado precisa existir (uma só)", 1, switches.size)
        assertEquals(androidx.compose.ui.state.ToggleableState.Off, switches.single().config[SemanticsProperties.ToggleableState])
        assertTrue("sem licença a chave fica travada", switches.single().config.contains(SemanticsProperties.Disabled))
        // olhar a tela não pode gravar nada nas preferências do robô: consentimento e pausa ficam como estavam
        val after = com.barberflow.app.messaging.MessagingSettings(context).let { it.paused to it.operationalEnabled }
        assertEquals(before, after)
        assertTrue("sem consentimento o robô segue pausado", after.first && !after.second)
        // o item do checklist continua visível e leva à tela de ativação
        activity.click("Ativar o aparelho")
        activity.shows("Ativação")
        activity.doesNotShow(*barLabels.toTypedArray())
    }

    @Test(timeout = 30_000) fun `turning on robot in Instalacao while listener is disconnected shows warning notice instead of Robo ligado`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.barberflow.app.messaging.MessagingSettings(context)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
            }
            ActivationRuntime.setForTest(activationController)

            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            installFakeWhatsAppBusiness(context)
            settings.operationalEnabled = true
            settings.paused = true
            settings.setListenerConnected(false)

            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.shows("Robô ligado", "Desligado · serviço desconectado · toque para ver o passo a passo")

            val switchBefore = roots(activity).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(androidx.compose.ui.state.ToggleableState.Off, switchBefore.config[SemanticsProperties.ToggleableState])
            assertFalse(switchBefore.config.contains(SemanticsProperties.Disabled))

            switchBefore.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!.invoke()
            settle()

            activity.shows(
                "Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”.",
                "Pausar robô agora",
            )
            activity.doesNotShow("Robô ligado.")

            val switchAfter = roots(activity).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(androidx.compose.ui.state.ToggleableState.Off, switchAfter.config[SemanticsProperties.ToggleableState])
            assertTrue(switchAfter.config.contains(SemanticsProperties.Disabled))
        } finally {
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000) fun `the locked robot row takes the owner to the item that fixes it`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows("Ative o aparelho para poder ligar")
        activity.click("Ative o aparelho para poder ligar")
        activity.shows("Ativação")
        activity.doesNotShow(*barLabels.toTypedArray())
    }

    @Test(timeout = 30_000) fun `the battery row opens the guide, only the current step has a button, nothing is marked alone, and back returns to Instalacao`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        // no Robolectric a bateria começa com restrição: a linha diz a ação ("Liberar a bateria"), não o fato
        activity.shows("Liberar a bateria")
        activity.click("Liberar a bateria")
        activity.shows("Deixar o robô", "Passo 1 de 3", "Liberar a bateria", "Liberar", "Seu celular:")
        activity.doesNotShow(*barLabels.toTypedArray())
        // no Robolectric o Android não libera a bateria: o passo 1 segue atual, os passos 2 e 3 não têm botão e nada vira "Feito"
        activity.doesNotShow("Abrir ajuste", "Já fiz", "Feito", "Tudo certo.")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Robô do WhatsApp".uppercase(), "Liberar a bateria")
        assertFalse(activity.isFinishing)
    }

    @Test(timeout = 30_000) fun `robot checklist row opens the robot guide, accepting the term updates its subtitle, and back returns to Instalacao`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows(
            "Ligar o robô",
            "Falta: aceitar o termo, liberar as notificações e conectar o serviço",
        )
        activity.doesNotShow(
            "Permitir ler notificações",
            "Conectar o serviço",
            "Aceitar o termo do robô",
            "Notificações liberadas",
            "Serviço conectado",
            "Termo aceito",
        )

        // A linha única "Ligar o robô" abre o passo a passo "Ligar o robô do WhatsApp".
        activity.click("Ligar o robô")
        activity.shows("Ligar o robô do WhatsApp", "Passo 1 de 3", "Aceitar o termo do robô", "Aceito")
        activity.doesNotShow(*barLabels.toTypedArray())
        activity.doesNotShow("Abrir acesso a notificações", "Conferindo a conexão…", "Feito")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Para o robô funcionar", "Ligar o robô")
        assertFalse(activity.isFinishing)

        // Aceitar o termo grava operationalEnabled = true (mantendo paused = true) e avança para o passo 2.
        activity.click("Ligar o robô")
        activity.click("Aceito")
        activity.shows(
            "Passo 2 de 3",
            "Feito",
            "Abrir acesso a notificações",
            "Apareceu “Acesso negado ao app”?",
            "Abrir informações do app",
        )
        val settings = com.barberflow.app.messaging.MessagingSettings(context)
        assertTrue("aceitar o termo deve gravar operationalEnabled = true", settings.operationalEnabled)
        assertTrue("aceitar o termo deve manter paused = true", settings.paused)
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows(
            "Para o robô funcionar",
            "Ligar o robô",
            "Falta: liberar as notificações e conectar o serviço",
        )
        activity.doesNotShow("Notificações liberadas", "Serviço conectado", "Termo aceito")
        assertFalse(activity.isFinishing)
    }
}
