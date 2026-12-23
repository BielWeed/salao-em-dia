package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.manualReserveFailureMessage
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
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.instalacao.KEY_PASSO2_FEITO
import com.barberflow.app.instalacao.KEY_PASSO3_FEITO
import com.barberflow.app.instalacao.PREFS_BATERIA
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.licensing.DeviceCode
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.time.Duration

/**
 * Toque, botão voltar do Android e rotação, com o app inteiro. Cada teste roda num Robolectric novo
 * ([FreshSandboxRunner]): o Compose guarda o Looper do primeiro teste num estado estático e, nos testes
 * seguintes, a tela deixaria de recompor depois do primeiro toque.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class ShellInteractionTest : ShellHarness() {
    private fun installFakeWhatsAppBusiness(context: Context) {
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    @Test fun `the pill opens Instalacao and a row opens its item`() {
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

    @Test fun `Restaurar copia document picker accepts json plain text and octet-stream backups`() {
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

    @Test fun `Ajuda pill reopens the orientation`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.click("Ajuda")
        activity.shows(
            "Vamos preparar seu salão",
            "5 passos. Leva uns 10 minutos.",
            "Serviços",
            "Cadastrar serviço",
            "Ver como o robô responde ›",
            "Ir para a agenda",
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

    @Test fun `Funcionamento shows simple status, saves chosen timezone, and keeps support tools collapsed`() {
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

    @Test fun `HealthPanel Ja conferi clears uncertain alert by marking rows failed without resending`() {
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

    @Test fun `Funcionamento shows dismissed confirmation warning after later Sent and clears on Ja conferi`() {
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
                "O robô respondeu a última mensagem.",
                "Já conferi",
            )

            activity.click("Já conferi")
            activity.shows("Avisos de confirmação marcados como conferidos. Nada foi reenviado.")
            activity.doesNotShow(warning, "Já conferi")
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            activity.shows("O robô respondeu a última mensagem.")
        } finally {
            settings.clearLocalData()
        }
    }

    @Test fun `Funcionamento shows uncertain card without opening support tools, clears both alerts and refuses when maintenance lock is busy`() {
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

    @Test fun `back walks item to Instalacao to the origin tab to Hoje and then leaves the app`() {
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

    @Test fun `bottom bar tap moves between tabs`() {
        val activity = launch(AppNavigationState())
        activity.click("Clientes")
        activity.shows("Nenhum cliente ainda", "Cadastrar à mão")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("PREVISTO NO DIA")
    }

    // --- novo agendamento e remarcar/cancelar (contrato para as Tasks 3-5) ---

    @Test fun `new appointment opens from Agenda and from Hoje, hides the bottom bar and goes back to where it came from`() {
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
    @Test fun `new appointment arrives with what the tap already knew`() {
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

    @Test fun `a prefilled time survives when the working hours arrive after the screen opened`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 15, 5_000L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03", time = "14:45", professionalId = "p1")))
        activity.shows("Horários livres de Rafael")
        Thread.sleep(300); settle() // tempo para o efeito de reconciliar rodar, ainda sem expediente
        runBlocking { db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60)) }
        // o expediente chegou: o horário trazido pelo toque (14:45) tem de continuar escolhido
        activity.shows("14:45 às 15:00")
    }

    @Test fun `an appointment opens the cancel and reschedule actions from the host`() {
        // a Agenda abre no dia de hoje: o agendamento é de hoje (meio-dia no fuso padrão do app)
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", ""))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Maria")
        activity.click("Maria") // o cartão inteiro é o botão
        // folha curta: o resumo, "Remarcar horário" já ligado e "Cancelar agendamento" à vista, sem grade de horários
        activity.shows("Confirmado", "Remarcar horário", "Cancelar agendamento")
        activity.doesNotShow("Confirmar novo horário", "Novo dia".uppercase(), "Novo horário".uppercase())
        assertFalse("Remarcar horário nasce desligado", activity.isDisabled("Remarcar horário"))
        activity.click("Cancelar agendamento")
        activity.shows("Cancelar este agendamento?", "O horário será liberado na agenda.")
    }

    @Test fun `Remarcar horario opens the second step with the grid and a confirm button that waits for a time`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Maria")
        activity.click("Maria")
        // o telefone aparece com máscara, nunca cru
        activity.shows("(11) 90000-0001", "Remarcar horário")
        activity.doesNotShow("11900000001")
        activity.click("Remarcar horário")
        // passo 2: a grade de novo dia/horário e o botão de confirmar (desligado até escolher horário); sai a escolha de cancelar
        activity.shows("Remarcar", "Novo dia".uppercase(), "Novo horário".uppercase(), "Confirmar novo horário")
        activity.doesNotShow("Cancelar agendamento", "Remarcar horário")
        assertTrue("sem horário escolhido o botão de confirmar fica desligado", activity.isDisabled("Confirmar novo horário"))
    }

    @Test fun `reschedule sheet closes when its appointment is deleted from the database`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Maria")
        activity.click("Maria")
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

    /** O botão com este texto está desligado (a semântica do Compose marca `disabled`)? */
    private fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    /** O chip do filtro (descrição "Todos", "Com você, 1"…) está escolhido? `null`: não há chip com esse nome na tela. */
    private fun ShellTestActivity.filtroEscolhido(nome: String): Boolean? =
        roots(this).flatMap { it.walk().toList() }
            .filter { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(nome) } }
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Selected) }

    // --- Hoje ---

    @Test fun `Hoje never says the robot is on without proof, Ativar goes to Ativacao without license, and Ligar goes to Clientes when licensed`() {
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
            comCliente.shows("André Souza")
            assertEquals("Clientes", comCliente.selectedBarTab())
            assertEquals("o banner abre Todos, não Com você", true, comCliente.filtroEscolhido("Todos"))
            comCliente.doesNotShow("Ninguém esperando você", "O robô está cuidando de todas as conversas.")
        } finally {
            ActivationRuntime.resetForTest()
            settings.clearLocalData()
            keysDir?.deleteRecursively()
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp") // tela alta: a lista de Hoje só compõe o que cabe na janela
    @Test fun `the next appointment of today shows up on Hoje and a tap on it opens cancel and reschedule`() {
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

    @Test fun `on a fresh device Instalacao asks for attention, never says all good, and the robot switch is off and locked`() {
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

    @Test fun `turning on robot in Instalacao while listener is disconnected shows warning notice instead of Robo ligado`() {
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

    @Test fun `the locked robot row takes the owner to the item that fixes it`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows("Ative o aparelho para poder ligar")
        activity.click("Ative o aparelho para poder ligar")
        activity.shows("Ativação")
        activity.doesNotShow(*barLabels.toTypedArray())
    }

    @Test fun `the battery row opens the guide, only the current step has a button, nothing is marked alone, and back returns to Instalacao`() {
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

    @Test fun `robot checklist row opens the robot guide, accepting the term updates its subtitle, and back returns to Instalacao`() {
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

    @Test fun `Configurar tudo opens the first pending step, shows remaining count, links next steps, and hides when ready`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var keysDir: File? = null
        try {
            // 1) Aparelho novo (ativação, robô e bateria pendentes): "Configurar tudo" abre a Ativação.
            val fresh = launch(AppNavigationState().navigate(Destination.Instalacao))
            fresh.shows("Configurar tudo", "3 passos simples: ativar, ligar o robô e liberar a bateria.")
            fresh.click("Configurar tudo")
            fresh.shows("Ativação", "Código deste aparelho")
            fresh.doesNotShow(*barLabels.toTypedArray())

            // 2) Ativação e robô prontos, só bateria pendente: "Continuar configuração · falta 1" abre a Bateria.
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
            val messagingSettings = com.barberflow.app.messaging.MessagingSettings(context)
            messagingSettings.operationalEnabled = true
            messagingSettings.setListenerConnected(true)
            // Android 13+: "Ligar o robô agora" pergunta sobre notificações antes de ligar (AvisosDoRoboScreenTest cobre a pergunta);
            // aqui a permissão já está dada, para esta cena seguir testando só o fluxo de ligar.
            shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

            val onlyBattery = relaunch(AppNavigationState().navigate(Destination.Instalacao))
            onlyBattery.shows(
                "Aparelho ativado",
                "Robô pronto para ligar",
                "Notificações liberadas, serviço conectado e termo aceito",
                "Liberar a bateria",
                "Continuar configuração · falta 1",
            )
            onlyBattery.doesNotShow(
                "Configurar tudo",
                "Continuar configuração · faltam 1",
                "Notificações liberadas",
                "Serviço conectado",
                "Termo aceito",
            )
            onlyBattery.click("Continuar configuração · falta 1")
            onlyBattery.shows("Deixar o robô", "Passo 1 de 3", "Liberar a bateria")
            onlyBattery.doesNotShow(*barLabels.toTypedArray())

            // Fim da Ativação e do RoboGuia oferecem "Próximo passo: liberar a bateria" quando só a bateria falta.
            val fromActivation = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)))
            fromActivation.shows("Ativado neste aparelho ✓", "Próximo passo: liberar a bateria")
            fromActivation.click("Próximo passo: liberar a bateria")
            fromActivation.shows("Deixar o robô", "Passo 1 de 3")

            // Com os 3 passos prontos mas robô pausado (paused == true), o guia pede para ligar antes de dizer pronto.
            val fromRobot = relaunch(AppNavigationState().navigate(Destination.RoboGuia))
            fromRobot.shows("Falta só ligar o robô.", "Ligar o robô agora")
            fromRobot.doesNotShow("Pronto! O robô está respondendo seus clientes.")
            fromRobot.click("Ligar o robô agora")
            fromRobot.shows("Pronto! O robô está respondendo seus clientes.", "Próximo passo: liberar a bateria")
            assertFalse("tocar em Ligar o robô agora deve gravar paused = false", messagingSettings.paused)
            fromRobot.click("Próximo passo: liberar a bateria")
            fromRobot.shows("Deixar o robô", "Passo 1 de 3")

            // 3) Tudo pronto (bateria livre também): o botão desaparece e o fim da Bateria volta para a Instalação.
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)

            val allReady = relaunch(AppNavigationState().navigate(Destination.Instalacao))
            allReady.shows(
                "Aparelho ativado",
                "Robô ligado",
                "Notificações liberadas, serviço conectado e termo aceito",
                "Bateria sem restrição",
            )
            allReady.doesNotShow(
                "Configurar tudo",
                "Continuar configuração · falta 1",
                "Continuar configuração · faltam 1",
                "Continuar configuração · faltam 2",
                "3 passos simples: ativar, ligar o robô e liberar a bateria.",
                "Notificações liberadas",
                "Serviço conectado",
                "Termo aceito",
            )

            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PASSO2_FEITO, true)
                .putBoolean(KEY_PASSO3_FEITO, true)
                .commit()
            val doneBattery = relaunch(AppNavigationState().navigate(Destination.Bateria))
            doneBattery.shows("Tudo certo.", "Voltar para a Instalação")
            doneBattery.click("Voltar para a Instalação")
            doneBattery.shows("Para o robô funcionar")
        } finally {
            ActivationRuntime.resetForTest()
            com.barberflow.app.messaging.MessagingSettings(context).setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test fun `RoboGuia asks to activate device first when 3 steps are done without license`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            val messagingSettings = com.barberflow.app.messaging.MessagingSettings(context)
            messagingSettings.operationalEnabled = true
            messagingSettings.setListenerConnected(true)

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Ative o aparelho primeiro", "Ativar o aparelho")
            activity.doesNotShow("Pronto! O robô está respondendo seus clientes.", "Ligar o robô agora")
            activity.click("Ativar o aparelho")
            activity.shows("Ativação", "Código deste aparelho")
        } finally {
            com.barberflow.app.messaging.MessagingSettings(context).setListenerConnected(false)
        }
    }

    @Test fun `Instalacao shows Politica de privacidade link that opens ACTION_VIEW and handles missing browser`() {
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows("Política de privacidade")
        activity.click("Política de privacidade")

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("Tocar em Política de privacidade deve abrir o navegador", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("https://bielweed.github.io/privacidade/", started.dataString)

        val previousLauncher = settingsActivityLauncher
        try {
            settingsActivityLauncher = { _, _ -> throw ActivityNotFoundException("sem navegador") }
            activity.click("Política de privacidade")
            assertFalse(activity.isFinishing)
            assertEquals(
                "Abra no navegador: bielweed.github.io/privacidade",
                ShadowToast.getTextOfLatestToast(),
            )
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test fun `OperationsHistoryPanel explains no alarm and Outro chip opens custom minutes input`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes e histórico", "Não toca alarme: o lembrete aparece aqui nesta tela.", "Outro")
        activity.doesNotShow("Quantos minutos antes?")
        activity.click("Outro")
        activity.shows("Quantos minutos antes?")
    }

    // --- Clientes e Barbearia ---

    /** Espera o Room (outra thread) gravar: devolve o primeiro valor que satisfaz [ok], ou o último lido. */
    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) { Thread.sleep(25); settle(); value = runBlocking { read() } }
        return value
    }

    @Test fun `tapping a client edits that same client and does not create another`() {
        runBlocking { db.dao().saveClient(ClientEntity("c1", "Maria", "34999990000")) }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Maria", "1 CADASTRADO")
        activity.click("Maria")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        val all = awaitDb({ db.dao().clients().first() }, { it.isNotEmpty() })
        assertEquals("editar não pode duplicar o cliente", listOf("c1"), all.map { it.id })
        assertEquals("o telefone não pode se perder ao salvar", "34999990000", all.single().phone)
    }

    @Test fun `a new client without a name is refused and nothing is saved`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        // Catálogo vazio: sem botão flutuante, o caminho é "Cadastrar à mão".
        activity.click("Cadastrar à mão")
        activity.shows("Adicionar cliente")
        activity.click("Adicionar cliente")
        activity.shows("Informe o nome do cliente.")
        Thread.sleep(200); settle()
        assertTrue("nenhum cliente pode ser gravado sem nome", runBlocking { db.dao().clients().first() }.isEmpty())
    }

    @Test fun `clients list shows masked phone and today time, and feedback banner announces politely and dismisses on tap`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Maria", "(34) 99123-4567", "Hoje, 12:00")
        activity.click("Maria")
        activity.click("Editar")
        activity.shows("Editar cliente", "Salvar cliente")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        val politeBanner = roots(activity).flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Cliente salvo." } }
        }
        assertTrue("a faixa de confirmação precisa usar liveRegion Polite", politeBanner != null)
        activity.click("Cliente salvo.")
        activity.doesNotShow("Cliente salvo.")
    }

    @Test fun `warning feedback banner stays visible after the success timeout and dismisses on tap`() {
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael")) }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Rafael")
        activity.click("Rafael")
        activity.shows("Folgas e bloqueios")
        activity.click("Folgas e bloqueios")
        activity.shows("Salvar bloqueio")
        activity.click("Salvar bloqueio")
        val expected = "Bloqueio salvo. Confira os agendamentos já marcados."
        activity.shows(expected)
        val politeWarning = roots(activity).flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expected } }
        }
        assertTrue("o aviso precisa anunciar com liveRegion Polite", politeWarning != null)
        // O delay do LaunchedEffect roda no DefaultExecutor (tempo REAL): o relógio do Robolectric não o
        // move, então a espera é real e passa dos 4 s em que um SUCESSO já teria sumido.
        Thread.sleep(4_500)
        settle()
        activity.shows(expected)
        activity.click(expected)
        activity.doesNotShow(expected)
    }

    @Test fun `success feedback disappears by itself after about four seconds`() {
        // Controle do teste acima: o mesmo mecanismo de espera fecha a mensagem de sucesso sozinho.
        runBlocking { db.dao().saveClient(ClientEntity("c1", "Maria", "34999990000")) }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.click("Maria")
        activity.click("Editar")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        Thread.sleep(4_500)
        settle()
        activity.doesNotShow("Cliente salvo.")
    }

    @Test fun `a general notice stacks above the undo strip instead of covering it and the strip stays tappable`() {
        val conversa = "wa:" + "5".repeat(64)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34999990000"))
            db.dao().saveMessagingBinding(com.barberflow.app.data.MessagingBindingEntity(conversa, "Maria", "c1", paused = false, lastSeenAt = 1L))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Maria")
        activity.click("Maria")
        activity.click("Bloquear")
        activity.click("Bloquear")
        activity.shows("Maria bloqueado.", "Desfazer")
        // Outro aviso geral enquanto a faixa está no ar (aqui, salvar o cliente).
        activity.click("Maria")
        activity.click("Editar")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.", "Desfazer")
        val main = roots(activity).first().walk().toList()
        fun noComTexto(texto: String) = main.first { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto } }
        val aviso = noComTexto("Cliente salvo.").boundsInRoot
        val faixa = noComTexto("Desfazer").boundsInRoot
        assertTrue("o aviso geral (${aviso}) tem de ficar acima da faixa Desfazer (${faixa}), sem cobri-la", aviso.bottom <= faixa.top)
        activity.click("Desfazer")
        val desfeito = awaitDb({ db.dao().messagingBinding(conversa) }, { it?.blocked == false })
        assertFalse("o Desfazer coberto antes agora toca e desbloqueia", desfeito?.blocked ?: true)
    }

    @Test fun `editing a deactivated service keeps it deactivated`() {
        runBlocking { db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = false)) }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte", "Inativo")
        activity.click("Corte")
        activity.shows("Serviço ativo", "Desativado para novos agendamentos", "Salvar serviço")
        activity.click("Salvar serviço")
        activity.shows("Serviço salvo.")
        val saved = awaitDb({ db.dao().service("s1") }, { it != null })
        assertEquals("salvar uma edição não pode reativar o serviço", false, saved?.active)
        assertEquals(3_500L, saved?.priceCents)
    }

    @Test fun `a professional opens its own detail with the schedule and back returns to Barbearia`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno", active = false))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Rafael", "Bruno", "Pausado")
        activity.click("Bruno")
        // quem está pausado também abre: o dono precisa conseguir religar as novas reservas
        activity.shows("Aceita novas reservas", "Pausado para novos agendamentos", "Horários de atendimento", "Salvar nome")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Serviços", "Equipe", "Rafael")
        assertFalse("o voltar do detalhe não pode sair do app", activity.isFinishing)
    }

    // --- rotação ---

    @Test fun `the orientation does not come back after rotation once the user left it`() {
        finishOnboarding(false)
        val started = Robolectric.buildActivity(ShellTestActivity::class.java).also { controller = it }
        ShellTestActivity.initial = null
        started.setup(); settle()
        started.get().shows("Vamos preparar seu salão")
        started.get().click("Clientes")
        started.get().shows("Nenhum cliente ainda", "Cadastrar à mão")
        started.recreate(); settle()
        started.get().shows("Nenhum cliente ainda", "Cadastrar à mão")
        started.get().doesNotShow("Vamos preparar seu salão")
    }

    @Test fun `the orientation itself survives rotation while it is open`() {
        finishOnboarding(false)
        val started = Robolectric.buildActivity(ShellTestActivity::class.java).also { controller = it }
        ShellTestActivity.initial = null
        started.setup(); settle()
        started.recreate(); settle()
        started.get().shows("Vamos preparar seu salão")
    }

    @Test fun `the place survives rotation`() {
        val started = Robolectric.buildActivity(ShellTestActivity::class.java).also { controller = it }
        ShellTestActivity.initial = AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES))
        started.setup(); settle()
        val first = started.get()
        first.click("Instalação")
        first.click("Cópia de segurança")
        first.shows("Fazer cópia agora")

        // a nova instância nasce com o estado inicial do teste (Hoje); só o estado salvo pode levá-la à Cópia de segurança
        ShellTestActivity.initial = null
        started.recreate(); settle()
        val second = started.get()
        second.shows("Fazer cópia agora")
        second.onBackPressedDispatcher.onBackPressed(); settle()
        second.onBackPressedDispatcher.onBackPressed(); settle()
        second.shows("Nenhum cliente ainda", "Cadastrar à mão")
    }

    @Test fun `reschedule sheet survives rotation on step two`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val started = Robolectric.buildActivity(ShellTestActivity::class.java).also { controller = it }
        ShellTestActivity.initial = AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA))
        started.setup(); settle()
        val first = started.get()
        first.shows("Maria")
        first.click("Maria")
        first.shows("Remarcar horário")
        first.click("Remarcar horário")
        first.shows("Confirmar novo horário")

        ShellTestActivity.initial = null
        started.recreate(); settle()
        val second = started.get()
        second.shows("Confirmar novo horário")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp")
    @Test fun `agenda with single active barber shows free gap and hides empty day message`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        val now = java.time.ZonedDateTime.now(zone)
        val minutesToMidnight = java.time.Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMinutes()
        org.junit.Assume.assumeTrue("perto da meia-noite o 'hoje' do teste e o do app podem divergir", minutesToMidnight > 20)
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno", active = false))
            db.dao().saveService(ServiceEntity("s1", "Corte", 15, 3_500L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", now.toLocalDate().dayOfWeek.value, 0, 1440))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Livre até")
        activity.doesNotShow("Nenhum agendamento neste dia.")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp")
    @Test fun `agenda under Todos hides free gaps with two active barbers and shows empty day message when no free gap exists`() {
        val zone = java.time.ZoneId.of("America/Sao_Paulo")
        val now = java.time.ZonedDateTime.now(zone)
        val minutesToMidnight = java.time.Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMinutes()
        org.junit.Assume.assumeTrue("perto da meia-noite o 'hoje' do teste e o do app podem divergir", minutesToMidnight > 20)
        val dow = now.toLocalDate().dayOfWeek.value
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bruno", active = true))
            db.dao().saveService(ServiceEntity("s1", "Corte", 15, 3_500L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", dow, 0, 1440))
            db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", dow, 0, 1440))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
        activity.shows("Todos", "Rafael", "Bruno", "Nenhum agendamento neste dia.")
        Thread.sleep(300); settle()
        assertTrue(
            "em Todos com 2 barbeiros ativos não deve mostrar blocos de livre; tem: ${texts(activity)}",
            texts(activity).none { it.contains("Livre até") },
        )

        activity.click("Rafael")
        activity.shows("Livre até")
        activity.doesNotShow("Nenhum agendamento neste dia.")

        // Abrir Novo agendamento pelo livre e fechar no X: a Agenda volta com "Rafael" ainda escolhido.
        activity.click("+ Agendar")
        activity.shows("Confirmar agendamento")
        val closeButton = roots(activity).flatMap { it.walk().toList() }.first { node ->
            node.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Fechar") }
        }
        closeButton.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!.invoke()
        settle()
        activity.shows("Livre até")
        activity.doesNotShow("Nenhum agendamento neste dia.")
    }

    @Test fun `activation screen title does not claim the device is activated`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.ATIVACAO)))
        activity.shows("Ativação")
        activity.doesNotShow("Aparelho ativado")
    }

    // --- orientação inicial (Foco 5) ---

    @Test fun `first run shows the orientation inside the shell and its buttons go to the named places`() {
        finishOnboarding(false)
        val activity = launch(null)
        activity.shows(
            "Vamos preparar seu salão",
            "5 passos. Leva uns 10 minutos.",
            "0 de 5 prontos",
            "Serviços",
            "Cadastrar serviço",
            "Ativar o aparelho",
            "Ver como o robô responde ›",
            "Ir para a agenda",
            *barLabels.toTypedArray(),
        )
        activity.doesNotShow(
            "Abrir o teste do robô",
            "4. Experimente sem WhatsApp",
            "Ver dados de demonstração",
            "Usar agenda local",
            "Concluir orientação",
            "Atualizar estados locais",
        )
        assertTrue(
            "a orientação inicial não deve citar Testar o robô; tem: ${texts(activity)}",
            texts(activity).none { it.contains("Testar o robô", ignoreCase = true) },
        )
        assertTrue(
            "a orientação inicial não deve citar demonstração; tem: ${texts(activity)}",
            texts(activity).none { it.contains("demonstração", ignoreCase = true) },
        )
        assertTrue(
            "a orientação inicial não deve citar Experimente sem WhatsApp; tem: ${texts(activity)}",
            texts(activity).none { it.contains("Experimente sem WhatsApp", ignoreCase = true) },
        )
        val activationRow = roots(activity).flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.Button &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Ativar o aparelho, pendente")
        }
        assertNotNull("linha compacta deve expor Role.Button e rótulo acessível", activationRow)
        activity.click("Ativar o aparelho")
        activity.shows("Ativação")
        activity.doesNotShow("Vamos preparar seu salão")
        // do item aberto pela orientação o voltar passa pela Instalação e volta à aba de origem
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Para o robô funcionar", "Cópia de segurança")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("PREVISTO NO DIA")
    }

    @Test fun `orientation buttons for services team clients and agenda land on the right tab`() {
        for ((button, marker) in listOf(
            "Cadastrar serviço" to "Serviços",
            "Equipe e horários" to "Equipe",
            "Primeiro cliente" to "Nenhum cliente ainda",
            "Ver como o robô responde ›" to "Jeito de falar",
            "Ligar o robô no WhatsApp" to "Nenhum cliente ainda",
        )) {
            finishOnboarding(false)
            controller?.let { runCatching { it.pause().stop().destroy() } }
            val activity = launch(null)
            activity.shows("Vamos preparar seu salão", button)
            activity.click(button)
            activity.shows(marker)
            activity.doesNotShow("Vamos preparar seu salão")
        }
    }

    @Test fun `finishing the orientation records it and lands on Hoje`() {
        finishOnboarding(false)
        val activity = launch(null)
        activity.shows("Vamos preparar seu salão", "Ir para a agenda")
        activity.click("Ir para a agenda")
        activity.shows(*barLabels.toTypedArray())
        activity.doesNotShow("Vamos preparar seu salão")
        // Depois deste toque o Robolectric não refaz o layout, e a lista de Hoje (LazyColumn) só compõe o que cabe;
        // por isso "estar em Hoje" se prova pela aba selecionada da barra, não pelo texto da tela.
        assertTrue("Hoje precisa ser a aba selecionada", activity.selectedBarTab() == "Hoje")
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).getBoolean("completed", false))
    }

    private fun seedTwoSpecialistsCatalog() = runBlocking {
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
        db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L))
        db.dao().saveService(ServiceEntity("s3", "Pedicure", 30, 5_000L))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s2"))
        db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 1, 9 * 60, 18 * 60))
    }

    private fun ShellTestActivity.clickAddButton(index: Int) {
        val addButtons = roots(this).asReversed().flatMap { it.walk().toList() }.filter { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "+ Adicionar" }
                }
        }
        assertEquals("esperava os dois botões + Adicionar (Serviços e Equipe)", 2, addButtons.size)
        val ok = addButtons[index].config[SemanticsActions.OnClick].action!!.invoke()
        check(ok) { "o botão '+ Adicionar' ($index) recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.sheetRootWithText(marker: String): SemanticsNode =
        roots(this).lastOrNull { root ->
            root.walk().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == marker }
            }
        } ?: error("nenhuma folha contendo '$marker'; textos: ${texts(this)}")

    private fun SemanticsNode.checkboxState(label: String): ToggleableState {
        val node = walk().firstOrNull { candidate ->
            candidate.config.contains(SemanticsProperties.ToggleableState) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhuma caixa de seleção '$label' na folha")
        return node.config[SemanticsProperties.ToggleableState]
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

    private fun ShellTestActivity.editableText(label: String): String =
        findTextField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun ShellTestActivity.selectedBarTab(): String? = roots(this).flatMap { it.walk().toList() }
        .filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
        .flatMap { node -> node.walk().toList() }
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        .firstOrNull { it in barLabels }
}
