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
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.instalacao.KEY_PASSO2_FEITO
import com.barberflow.app.instalacao.KEY_PASSO3_FEITO
import com.barberflow.app.instalacao.PREFS_BATERIA
import com.barberflow.licensing.DeviceCode
import java.io.File
import kotlinx.coroutines.flow.first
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
import java.time.Duration

/**
 * Toque, botão voltar do Android e rotação, com o app inteiro. Cada teste roda num Robolectric novo
 * ([FreshSandboxRunner]): o Compose guarda o Looper do primeiro teste num estado estático e, nos testes
 * seguintes, a tela deixaria de recompor depois do primeiro toque.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class ShellInteractionTest : ShellHarness() {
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
            "Comece pelo seu negócio",
            "4. Veja como o robô responde",
            "Ver exemplo de conversa",
            "O robô responde todo mundo que escreve no seu WhatsApp Business. Quem não for cliente, você bloqueia em Conversas.",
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
        activity.shows("Fuso horário salvo. Instantes dos agendamentos foram preservados.")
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
        activity.shows("Novo cliente", "Buscar por nome ou telefone")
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

    // --- Hoje ---

    @Test fun `Hoje never says the robot is on without proof, and Ligar goes to Conversas`() {
        val activity = launch(AppNavigationState())
        // num aparelho novo (sem ativação, sem permissão, sem consentimento) o robô não pode aparecer como ligado
        activity.shows("Robô desligado no WhatsApp", "Ligar")
        activity.doesNotShow("Robô respondendo no WhatsApp")
        activity.click("Ligar")
        activity.shows("Robô respondendo")
        activity.doesNotShow(*barLabels.toTypedArray())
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
            val messagingSettings = com.barberflow.app.messaging.MessagingSettings(context)
            messagingSettings.operationalEnabled = true
            messagingSettings.setListenerConnected(true)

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
        activity.shows("Editar cliente", "Salvar cliente")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        val all = awaitDb({ db.dao().clients().first() }, { it.isNotEmpty() })
        assertEquals("editar não pode duplicar o cliente", listOf("c1"), all.map { it.id })
        assertEquals("o telefone não pode se perder ao salvar", "34999990000", all.single().phone)
    }

    @Test fun `a new client without a name is refused and nothing is saved`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.click("Novo cliente")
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
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        Thread.sleep(4_500)
        settle()
        activity.doesNotShow("Cliente salvo.")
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
        started.get().shows("Comece pelo seu negócio")
        started.get().click("Clientes")
        started.get().shows("Novo cliente", "Buscar por nome ou telefone")
        started.recreate(); settle()
        started.get().shows("Novo cliente", "Buscar por nome ou telefone")
        started.get().doesNotShow("Comece pelo seu negócio")
    }

    @Test fun `the orientation itself survives rotation while it is open`() {
        finishOnboarding(false)
        val started = Robolectric.buildActivity(ShellTestActivity::class.java).also { controller = it }
        ShellTestActivity.initial = null
        started.setup(); settle()
        started.recreate(); settle()
        started.get().shows("Comece pelo seu negócio")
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
        second.shows("Novo cliente", "Buscar por nome ou telefone")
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
            "Comece pelo seu negócio",
            "4. Veja como o robô responde",
            "Exemplo de conversa, sem enviar nada",
            "Ver exemplo de conversa",
            *barLabels.toTypedArray(),
        )
        activity.doesNotShow("Abrir o teste do robô", "4. Experimente sem WhatsApp", "Ver dados de demonstração")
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
        activity.click("Abrir ativação")
        activity.shows("Ativação")
        activity.doesNotShow("Comece pelo seu negócio")
        // do item aberto pela orientação o voltar passa pela Instalação e volta à aba de origem
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Para o robô funcionar", "Cópia de segurança")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("PREVISTO NO DIA")
    }

    @Test fun `orientation buttons for services team clients and agenda land on the right tab`() {
        for ((button, marker) in listOf(
            "Configurar serviços" to "Serviços",
            "Configurar equipe e expediente" to "Equipe",
            "Abrir clientes" to "Buscar por nome ou telefone",
            "Abrir agenda" to "Semana",
            "Ver exemplo de conversa" to "Jeito de falar",
            "Configurar conversas" to "Robô respondendo",
        )) {
            finishOnboarding(false)
            controller?.let { runCatching { it.pause().stop().destroy() } }
            val activity = launch(null)
            activity.click(button)
            activity.shows(marker)
            activity.doesNotShow("Comece pelo seu negócio")
        }
    }

    @Test fun `finishing the orientation records it and lands on Hoje`() {
        finishOnboarding(false)
        val activity = launch(null)
        activity.click("Concluir orientação")
        activity.shows(*barLabels.toTypedArray())
        activity.doesNotShow("Comece pelo seu negócio")
        // Depois deste toque o Robolectric não refaz o layout, e a lista de Hoje (LazyColumn) só compõe o que cabe;
        // por isso "estar em Hoje" se prova pela aba selecionada da barra, não pelo texto da tela.
        assertTrue("Hoje precisa ser a aba selecionada", activity.selectedBarTab() == "Hoje")
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).getBoolean("completed", false))
    }

    @Test fun `Barbearia warns on unlinked services and professionals and saves edited professional services`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
            db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows(
            "Manicure",
            "Coloração",
            "Ninguém faz este serviço — o robô não oferece",
            "Ana",
            "Bia",
            "Não faz nenhum serviço ainda",
        )

        // Abre detalhe de Bia, marca Coloração e salva.
        activity.click("Bia")
        activity.shows("Serviços que faz", "Não faz nenhum serviço ainda", "Salvar serviços")
        activity.click("Coloração")
        activity.click("Salvar serviços")
        activity.shows("Serviços do profissional salvos.")
        val savedLinks = awaitDb({ db.dao().professionalServicesForProfessional("p2") }, { it.size == 1 })
        assertEquals(listOf(ProfessionalServiceEntity("p2", "s2")), savedLinks)
    }

    @Test fun `Barbearia new service sheet starts with every active professional checked and none inactive`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p3", "Carla", active = false))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Ana", "Bia", "Carla", "Pausado")

        // Primeiro "+ Adicionar" abre a folha de novo serviço.
        activity.clickAddButton(index = 0)
        activity.shows("Novo serviço", "Quem faz este serviço", "Adicionar serviço")

        val sheetRoot = activity.sheetRootWithText("Novo serviço")
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Ana"))
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Bia"))
        assertEquals(ToggleableState.Off, sheetRoot.checkboxState("Carla"))

        activity.setText("Nome do serviço", "Escova")
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.")

        val savedServices = awaitDb({ db.dao().allServices() }, { it.any { s -> s.name == "Escova" } })
        val created = savedServices.single { it.name == "Escova" }
        val savedLinks = runBlocking { db.dao().professionalServicesForService(created.id) }
        assertEquals(
            "novo serviço deve nascer vinculado apenas às profissionais ativas",
            setOf("p1", "p2"),
            savedLinks.map { it.professionalId }.toSet(),
        )
    }

    @Test fun `Barbearia new professional sheet starts with every active service checked`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L, active = true))
            db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L, active = true))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe", "Manicure", "Coloração")

        // Segundo "+ Adicionar" abre a folha de novo profissional.
        activity.clickAddButton(index = 1)
        activity.shows("Novo profissional", "Serviços que faz", "Adicionar profissional")

        val sheetRoot = activity.sheetRootWithText("Novo profissional")
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Manicure"))
        assertEquals(ToggleableState.On, sheetRoot.checkboxState("Coloração"))

        activity.setText("Nome do profissional", "Carla")
        activity.click("Adicionar profissional")
        activity.shows("Cadastro salvo. Toque no nome para configurar o expediente.")

        val savedPros = awaitDb({ db.dao().allProfessionals() }, { it.any { p -> p.name == "Carla" } })
        val created = savedPros.single { it.name == "Carla" }
        val savedLinks = runBlocking { db.dao().professionalServicesForProfessional(created.id) }
        assertEquals(
            "nova profissional deve nascer vinculada a todos os serviços ativos",
            setOf("s1", "s2"),
            savedLinks.map { it.serviceId }.toSet(),
        )
    }

    @Test fun `Novo agendamento filters professionals by service shows specific empty hint and respects preselected professional`() {
        seedTwoSpecialistsCatalog()

        // 1) Abertura normal: escolher Manicure mostra só Ana; trocar para Pedicure (sem ninguém) exibe aviso específico.
        val normal = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        normal.shows("Manicure · 45 min · R$ 45", "Coloração · 90 min · R$ 150", "Pedicure · 30 min · R$ 50")
        normal.click("Manicure · 45 min · R$ 45")
        normal.shows("Horários livres de Ana")
        normal.doesNotShow("Bia")

        normal.click("Pedicure · 30 min · R$ 50")
        normal.shows("Ninguém da equipe faz este serviço. Ajuste em Salão › Serviços.")
        normal.doesNotShow("Horários livres de Ana")

        // 2) Vindo da Agenda com Ana pré-escolhida: chips de serviço mostram só os que Ana faz (Manicure).
        val fromAgenda = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03", professionalId = "p1")))
        fromAgenda.shows("Manicure · 45 min · R$ 45", "Horários livres de Ana")
        fromAgenda.doesNotShow("Coloração · 90 min · R$ 150", "Pedicure · 30 min · R$ 50")
    }

    @Test fun `Novo agendamento without preselection filters services after tapping professional and allows switching professional`() {
        seedTwoSpecialistsCatalog()

        val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = "2031-02-03")))
        activity.shows(
            "Manicure · 45 min · R$ 45",
            "Coloração · 90 min · R$ 150",
            "Pedicure · 30 min · R$ 50",
            "Ana",
            "Bia",
        )

        // Sem pré-escolha: tocar Bia esconde serviços que Bia não faz e mantém Ana acessível para troca.
        activity.click("Bia")
        activity.shows("Coloração · 90 min · R$ 150", "Horários livres de Bia", "Ana")
        activity.doesNotShow("Manicure · 45 min · R$ 45", "Pedicure · 30 min · R$ 50")

        // Trocar para Ana limpa Coloração e filtra os serviços para os que Ana faz (Manicure).
        activity.click("Ana")
        activity.shows("Manicure · 45 min · R$ 45", "Horários livres de Ana", "Bia")
        activity.doesNotShow("Coloração · 90 min · R$ 150", "Pedicure · 30 min · R$ 50")

        // Tocar novamente na profissional já fixada desmarca e volta a mostrar todos os serviços ativos.
        activity.click("Ana")
        activity.shows(
            "Manicure · 45 min · R$ 45",
            "Coloração · 90 min · R$ 150",
            "Pedicure · 30 min · R$ 50",
        )
        activity.doesNotShow("Horários livres de Ana", "Horários livres de Bia")
    }

    @Test fun `manual reserve failure distinguishes unlinked professional from schedule conflict`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L, active = true))
            db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L, active = true))
            db.dao().saveService(ServiceEntity("s3", "Inativo", 30, 3_000L, active = false))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Bia", active = false))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))

            assertEquals(
                "Essa profissional não faz esse serviço. Escolha outro.",
                manualReserveFailureMessage(db, professionalId = "p1", serviceId = "s2"),
            )
            assertEquals(
                "Horário indisponível. Confira expediente e conflitos.",
                manualReserveFailureMessage(db, professionalId = "p1", serviceId = "s1"),
            )
            assertEquals(
                "Horário indisponível. Confira expediente e conflitos.",
                manualReserveFailureMessage(db, professionalId = "p2", serviceId = "s2"),
            )
            assertEquals(
                "Horário indisponível. Confira expediente e conflitos.",
                manualReserveFailureMessage(db, professionalId = "p1", serviceId = "s3"),
            )
        }
    }

    @Test fun `Barbearia service suggestions fill name and duration leave price empty and hide saved services`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows(
            "Serviços",
            "Nenhum serviço ainda. Toque em + Adicionar e escolha um dos mais comuns.",
        )

        // Abre o formulário de novo serviço (primeiro "+ Adicionar" pertence à seção Serviços).
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "SUGESTÕES PARA SALÃO", "Corte feminino", "Manicure")

        // Tocar em "Manicure" seleciona o chip, preenche nome e 40 min e deixa o preço vazio.
        activity.click("Manicure")
        assertEquals("Manicure", activity.editableText("Nome do serviço"))
        assertEquals("40", activity.editableText("Duração em minutos"))
        assertEquals("", activity.editableText("Preço em reais"))
        assertTrue("o chip Manicure deve ficar selecionado após o toque", activity.isSelected("Manicure"))

        // Preço continua obrigatório: tentar salvar sem preço exibe erro e não grava no banco.
        activity.click("Adicionar serviço")
        activity.shows("Informe um preço válido (ex.: 35,00).")
        Thread.sleep(100); settle()
        assertTrue("sem preço o serviço não pode ser salvo", runBlocking { db.dao().services().first() }.isEmpty())

        // Editar o nome à mão desmarca o chip selecionado.
        activity.setText("Nome do serviço", "Manicure simples")
        assertFalse("editar o nome à mão deve desmarcar o chip", activity.isSelected("Manicure"))

        // Seleciona Manicure novamente, informa o preço e salva.
        activity.click("Manicure")
        assertEquals("Manicure", activity.editableText("Nome do serviço"))
        assertEquals("40", activity.editableText("Duração em minutos"))
        assertEquals("", activity.editableText("Preço em reais"))
        assertTrue("o chip Manicure deve voltar a ficar selecionado", activity.isSelected("Manicure"))
        activity.setText("Preço em reais", "45,00")
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.")
        val saved = awaitDb({ db.dao().services().first() }, { it.size == 1 })
        assertEquals("Manicure", saved.single().name)
        assertEquals(40, saved.single().durationMinutes)
        assertEquals(4_500L, saved.single().priceCents)
        settle()
        activity.doesNotShow("Novo serviço")

        // Ao reabrir Novo serviço, Manicure não aparece mais nas sugestões da folha.
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "SUGESTÕES PARA SALÃO", "Pedicure")
        val sheetRoot = roots(activity).last { root ->
            root.walk().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "SUGESTÕES PARA SALÃO" }
            }
        }
        val sheetTexts = sheetRoot.walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        assertFalse(
            "Manicure já cadastrada não deve reaparecer nas sugestões; folha tem: $sheetTexts",
            "Manicure" in sheetTexts,
        )
        activity.click("Cancelar")
        settle()
        activity.doesNotShow("Novo serviço")

        // Na edição de serviço existente, sugestões não aparecem.
        activity.click("Manicure")
        activity.shows("Editar serviço", "Salvar serviço")
        activity.doesNotShow("SUGESTÕES PARA SALÃO")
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
