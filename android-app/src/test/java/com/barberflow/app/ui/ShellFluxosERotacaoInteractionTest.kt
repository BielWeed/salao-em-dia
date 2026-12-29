package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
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
import android.content.ActivityNotFoundException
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
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.licensing.DeviceCode
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.time.Duration

/**
 * Toque, botão voltar do Android e rotação — parte 2 (Configurar tudo, RoboGuia, Política de privacidade,
 * Histórico, Clientes/Barbearia, faixa de aviso/Desfazer, rotação, Agenda livre/Todos, Ativação e orientação inicial).
 * Cada teste roda num Robolectric novo ([FreshSandboxRunner]): o Compose guarda o Looper do primeiro teste num estado
 * estático e, nos testes seguintes, a tela deixaria de recompor depois do primeiro toque.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class ShellFluxosERotacaoInteractionTest : ShellInteractionTestBase() {
    private var originalEnabledListeners: String? = null

    @Before fun saveNotificationListeners() {
        originalEnabledListeners = Settings.Secure.getString(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            "enabled_notification_listeners",
        )
    }

    @After fun restoreRuntimeAndListeners() {
        ActivationRuntime.resetForTest()
        Settings.Secure.putString(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            "enabled_notification_listeners",
            originalEnabledListeners,
        )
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
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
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

    @Test fun `tapping a client edits that same client and does not create another`() {
        runBlocking { db.dao().saveClient(ClientEntity("c1", "Maria", "34999990000")) }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("1 CADASTRADO")
        activity.showsUnmerged("Maria")
        activity.clickLinha("Maria")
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
        assumeNotNearMidnight(zone)
        val start = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED"))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.showsUnmerged("Maria", "(34) 99123-4567", "Hoje, 12:00")
        activity.clickLinha("Maria")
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
        activity.clickLinha("Maria")
        activity.click("Editar")
        activity.click("Salvar cliente")
        activity.shows("Cliente salvo.")
        Thread.sleep(4_500)
        settle()
        var tries = 0
        while (texts(activity).any { it == "Cliente salvo." } && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        activity.doesNotShow("Cliente salvo.")
    }

    @Test fun `a general notice stacks above the undo strip instead of covering it and the strip stays tappable`() {
        val conversa = "wa:" + "5".repeat(64)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Maria", "34999990000"))
            db.dao().saveMessagingBinding(com.barberflow.app.data.MessagingBindingEntity(conversa, "Maria", "c1", paused = false, lastSeenAt = 1L))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.showsUnmerged("Maria")
        activity.clickLinha("Maria")
        activity.click("Bloquear")
        activity.click("Bloquear")
        activity.shows("Maria bloqueado.", "Desfazer")
        // Outro aviso geral enquanto a faixa está no ar (aqui, salvar o cliente).
        activity.clickLinha("Maria")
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
        assumeNotNearMidnight(zone)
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
        first.showsInDescription("Maria")
        first.clickByDescriptionContaining("Maria")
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
        activity.awaitContentDescriptionContaining("livre até")
        activity.doesNotShow("Nenhum agendamento neste dia.")
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedTexts(activity: ShellTestActivity): List<String> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    }

    private fun ShellTestActivity.awaitContentDescriptionContaining(substring: String) {
        fun present() = roots(this).flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { substring in it }
        }
        var tries = 0
        while (!present() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(
            "esperava descrição contendo '$substring' na tela; descrições: " +
                roots(this).flatMap { it.walk().toList() }
                    .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() },
            present(),
        )
    }

    private fun ShellTestActivity.clickByContentDescriptionContaining(substring: String) {
        fun button() = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { substring in it }
        }
        var found = button()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = button()
        }
        val node = found ?: error("nenhum botão com descrição contendo '$substring' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$substring' recusou o toque" }
        settle()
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
            "em Todos com 2 barbeiros ativos não deve mostrar blocos de livre; textos sem mesclar: ${unmergedTexts(activity)}",
            unmergedTexts(activity).none { it.contains("Livre até") },
        )
        assertTrue(
            "em Todos com 2 barbeiros ativos não deve expor descrição de slot livre",
            roots(activity).flatMap { it.walk().toList() }
                .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                .none { it.contains("livre até") },
        )

        activity.click("Rafael")
        activity.awaitContentDescriptionContaining("livre até")
        activity.doesNotShow("Nenhum agendamento neste dia.")

        // Abrir Novo agendamento pelo livre e fechar no X: a Agenda volta com "Rafael" ainda escolhido.
        activity.clickByContentDescriptionContaining(", agendar")
        activity.shows("Confirmar agendamento")
        val closeButton = roots(activity).flatMap { it.walk().toList() }.first { node ->
            node.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Fechar") }
        }
        closeButton.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!.invoke()
        settle()
        activity.awaitContentDescriptionContaining("livre até")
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
        val descriptions = roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        assertTrue(
            "esperava descrição 'Ver como o robô responde'; tem: $descriptions",
            "Ver como o robô responde" in descriptions,
        )
        val activationRow = roots(activity).flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.Button &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Ativar o aparelho, pendente")
        }
        assertNotNull("linha compacta deve expor Role.Button e rótulo acessível", activationRow)
        check(activationRow!!.config[SemanticsActions.OnClick].action!!.invoke()) {
            "o botão 'Ativar o aparelho, pendente' recusou o toque"
        }
        settle()
        activity.shows("Ativação")
        activity.doesNotShow("Vamos preparar seu salão")
        // do item aberto pela orientação o voltar passa pela Instalação e volta à aba de origem
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("Para o robô funcionar", "Cópia de segurança")
        activity.onBackPressedDispatcher.onBackPressed(); settle()
        activity.shows("PREVISTO NO DIA")
    }

    @Test fun `orientation buttons for services team clients and agenda land on the right tab`() {
        for ((button, byDescription, marker) in listOf(
            Triple("Cadastrar serviço", false, "Serviços"),
            Triple("Equipe e horários, pendente", true, "Equipe"),
            Triple("Primeiro cliente, pendente", true, "Nenhum cliente ainda"),
            Triple("Ver como o robô responde", true, "Jeito de falar"),
            Triple("Ligar o robô no WhatsApp, pendente", true, "Nenhum cliente ainda"),
        )) {
            finishOnboarding(false)
            controller?.let { runCatching { it.pause().stop().destroy() } }
            val activity = launch(null)
            activity.shows("Vamos preparar seu salão")
            if (byDescription) {
                fun findByDescription() = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(button)
                }
                var found = findByDescription()
                var tries = 0
                while (found == null && tries++ < 200) { Thread.sleep(25); settle(); found = findByDescription() }
                val node = found ?: error("nenhum botão com descrição '$button' na tela; tem: ${texts(activity)}")
                check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$button' recusou o toque" }
                settle()
            } else {
                activity.shows(button)
                activity.click(button)
            }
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
}
