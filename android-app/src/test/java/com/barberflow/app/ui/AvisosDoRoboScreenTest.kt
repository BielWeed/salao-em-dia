package com.barberflow.app.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.BarberRequestAlerts
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.messaging.BookingAlerts
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.StoppedWithoutWarning
import com.barberflow.licensing.DeviceCode
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration

class AvisosFlowTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/** As telas do aviso: banner de Hoje, botão "Ligar o robô agora", Funcionamento e o passo novo do guia (spec A, D, E). */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class AvisosDoRoboScreenTest : ShellHarness() {
    private var keysDir: File? = null
    private var flowController: ActivityController<AvisosFlowTestActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val asking = "O celular vai perguntar se o Salão em Dia pode mostrar notificações. " +
        "Toque em Permitir: é assim que o app te avisa se o robô parar."
    private val guide = "Deixe as notificações do WhatsApp Business ligadas. Não silencie nem arquive conversa de cliente. " +
        "Conversa aberta na tela enquanto você digita, o robô não responde: é você atendendo."

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun ShellTestActivity.findButton(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")

    private fun ShellTestActivity.isDisabled(label: String): Boolean =
        findButton(label).config.contains(SemanticsProperties.Disabled)

    @After fun cleanUp() {
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        flowController = null
        AvisosFlowTestActivity.contentProvider = null
        ActivationRuntime.resetForTest()
        MessagingSettings(context).setListenerConnected(false)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        manager.deleteNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        manager.deleteNotificationChannel(BookingAlerts.CHANNEL_ID)
        keysDir?.deleteRecursively()
    }

    private fun launchWithFlows(
        state: AppNavigationState,
        flows: OperationalDataFlows,
    ): AvisosFlowTestActivity {
        AvisosFlowTestActivity.contentProvider = {
            OperationalApp(db = db, initialState = state, dataFlows = flows)
        }
        val started = Robolectric.buildActivity(AvisosFlowTestActivity::class.java).setup()
        flowController = started
        flowSettle()
        return started.get()
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flowSettle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val activity = flowController?.get() ?: return@repeat
            val windows = listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun flowTexts(activity: AvisosFlowTestActivity): List<String> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        val roots = windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
        return roots.flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    }

    private fun AvisosFlowTestActivity.flowShows(vararg expected: String) {
        var on = flowTexts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            on = flowTexts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun AvisosFlowTestActivity.flowDoesNotShow(vararg unexpected: String) {
        val on = flowTexts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun readyRobot(paused: Boolean, seedCatalog: Boolean = true) {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val keys = TestKeys(keysDir!!)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationRuntime.newController(context, keys.verifier)
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.issuer().issue(deviceId)))
            if (seedCatalog) {
                db.dao().saveService(ServiceEntity("s-pronto", "Corte clássico", 30, 4_000L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p-pronto", "Henrique", active = true))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p-pronto", "s-pronto"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-pronto", "p-pronto", 1, 9 * 60, 18 * 60))
            }
        }
        ActivationRuntime.setForTest(controller)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
            },
        )
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            this.paused = paused
        }
    }

    private fun alertsOff(askable: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        if (!askable) RobotWatchState(context).permissionRequests = 2 // já negou duas vezes: o Android não pergunta mais
    }

    // ---------- Hoje ----------

    @Test fun `Hoje shows the alerts-off line and the button only while the robot is active and alerts are off`() {
        readyRobot(paused = false)
        alertsOff(askable = true)
        val activity = launch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        activity.shows(
            "Robô respondendo no WhatsApp",
            "Avisos desligados: se o robô parar, você não fica sabendo.",
            "Ligar avisos",
        )
    }

    @Test fun `Hoje with alerts on shows no extra line`() {
        readyRobot(paused = false)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = launch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        activity.shows("Robô respondendo no WhatsApp")
        activity.doesNotShow("Ligar avisos", "Avisos desligados: se o robô parar, você não fica sabendo.")
    }

    @Test fun `Ligar avisos asks for the permission through the system dialog while Android can still ask`() {
        readyRobot(paused = false)
        alertsOff(askable = true)
        val activity = launch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        activity.shows("Ligar avisos")
        activity.click("Ligar avisos")
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull("deve abrir o pedido de permissão do Android", request)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        assertEquals("o pedido fica contado", 1, RobotWatchState(context).permissionRequests)
    }

    @Test fun `Ligar avisos opens the app notification settings when Android will not ask again`() {
        readyRobot(paused = false)
        alertsOff(askable = false)
        val activity = launch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        activity.shows("Ligar avisos")
        activity.click("Ligar avisos")
        assertNull("não pergunta de novo", shadowOf(activity).lastRequestedPermission)
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, started.action)
        assertEquals(context.packageName, started.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test fun `opening the app never asks for the permission by itself`() {
        readyRobot(paused = false)
        alertsOff(askable = true)
        val activity = launch(null)
        activity.shows("Robô respondendo no WhatsApp")
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertEquals(0, RobotWatchState(context).permissionRequests)
    }

    // ---------- Ligar o robô agora ----------

    @Test fun `Ligar o robo agora shows the approved sentence, asks, and turns the robot on whatever the answer`() {
        readyRobot(paused = true)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Falta só ligar o robô.", asking, "Ligar o robô agora")

        activity.click("Ligar o robô agora")
        val request = requireNotNull(shadowOf(activity).lastRequestedPermission)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        assertTrue("ainda esperando a resposta da dona", MessagingSettings(context).paused)
        assertEquals(1, RobotWatchState(context).permissionRequests)

        // A dona toca em "Não permitir": o robô liga do mesmo jeito.
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        settle()
        // O robô liga em segundo plano: espera a tela mostrar antes de olhar a trava.
        activity.shows("Pronto! O robô está respondendo seus clientes.")
        assertFalse("ligou mesmo negando", MessagingSettings(context).paused)
    }

    @Test fun `Ligar o robo agora with the permission already granted turns on at once without asking or the sentence`() {
        readyRobot(paused = true)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Falta só ligar o robô.", "Ligar o robô agora")
        activity.doesNotShow(asking)
        activity.click("Ligar o robô agora")
        assertNull(shadowOf(activity).lastRequestedPermission)
        activity.shows("Pronto! O robô está respondendo seus clientes.")
        assertFalse(MessagingSettings(context).paused)
    }

    @Test fun `turning the robot on clears a stale alert`() {
        readyRobot(paused = true)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        com.barberflow.app.messaging.RobotAlerts(context).raise(com.barberflow.app.messaging.RobotAlertKind.FALHAS)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertNotNull(shadowOf(manager).getNotification(com.barberflow.app.messaging.RobotAlerts.NOTIFICATION_ID))
        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Ligar o robô agora")
        activity.click("Ligar o robô agora")
        activity.shows("Pronto! O robô está respondendo seus clientes.")
        assertNull(shadowOf(manager).getNotification(com.barberflow.app.messaging.RobotAlerts.NOTIFICATION_ID))
    }

    @Test fun `rapid double tap on Ligar o robo agora asks for alerts permission only once and disables button while waiting`() {
        readyRobot(paused = true)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Falta só ligar o robô.", asking, "Ligar o robô agora")

        val button = activity.findButton("Ligar o robô agora")
        check(button.config[SemanticsActions.OnClick].action!!.invoke()) { "primeiro toque recusado" }
        button.config[SemanticsActions.OnClick].action!!.invoke()
        settle()

        assertEquals("dois toques rápidos só podem gastar uma pergunta", 1, RobotWatchState(context).permissionRequests)
        assertTrue("botão precisa ficar desabilitado enquanto a pergunta está aberta", activity.isDisabled("Ligar o robô agora"))
        assertTrue("ainda aguardando a resposta da dona", MessagingSettings(context).paused)

        val request = requireNotNull(shadowOf(activity).lastRequestedPermission)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        settle()
        activity.shows("Pronto! O robô está respondendo seus clientes.")
        assertFalse("ligou normalmente após a resposta", MessagingSettings(context).paused)
    }

    @Test fun `recreating the screen while alerts prompt was open does not leave Ligar o robo agora stuck disabled`() {
        readyRobot(paused = true)
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

        activity.click("Ligar o robô agora")
        assertEquals(1, RobotWatchState(context).permissionRequests)
        assertTrue("enquanto aguarda resposta o botão fica desabilitado", activity.isDisabled("Ligar o robô agora"))

        val recreated = recreateActivity()
        recreated.shows("Falta só ligar o robô.", "Ligar o robô agora")
        assertFalse("recriar sem resposta pendente não pode deixar o botão preso", recreated.isDisabled("Ligar o robô agora"))

        recreated.click("Ligar o robô agora")
        recreated.shows("Pronto! O robô está respondendo seus clientes.")
        assertFalse("depois de recriar, tocar no botão volta a ligar o robô", MessagingSettings(context).paused)
    }

    // ---------- guia (spec E) ----------

    @Test fun `the robot guide carries the approved care step word for word`() {
        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows(guide)
    }

    // ---------- Funcionamento ----------

    @Test fun `Funcionamento shows the alerts state on the main card and keeps the stopped-without-warning counter hidden in the support tools`() {
        readyRobot(paused = false)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Avisos ligados: o celular te avisa se o robô parar", "Ferramentas de suporte")
        assertTrue(
            "recolhido: a frase do contador não existe na tela (decisão da dona, 17/12)",
            texts(activity).none { it.contains("sem avisar") },
        )

        activity.click("Ferramentas de suporte")
        activity.shows("O celular ainda não parou o robô sem avisar")
        activity.shows("Avisos ligados: o celular te avisa se o robô parar")

        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        RobotWatchState(context).recordStoppedWithoutWarning(1_700_000_000_000L, keepAliveOn = true)
        val after = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        after.shows("Avisos desligados: se o robô parar, você não fica sabendo.", "Ferramentas de suporte")
        assertTrue("de novo recolhido: escondido", texts(after).none { it.contains("sem avisar") })
        after.click("Ferramentas de suporte")
        after.shows("O celular parou o robô sem avisar 1 vez")
        assertEquals(1, StoppedWithoutWarning.read(context).total)

        after.click("Ferramentas de suporte")
        assertTrue("recolher esconde de novo", texts(after).none { it.contains("sem avisar") })
    }

    private fun blockChannel(channelId: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel(channelId)
        manager.createNotificationChannel(NotificationChannel(channelId, "bloqueado", NotificationManager.IMPORTANCE_NONE))
    }

    @Test fun `only barber request channel blocked shows the channel name in Hoje and Funcionamento and Ligar avisos opens settings`() {
        readyRobot(paused = false)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        blockChannel(BarberRequestAlerts.CHANNEL_ID)

        val hoje = launch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        hoje.shows(
            "Robô respondendo no WhatsApp",
            "Um aviso está desligado no celular: Cliente pediu atendimento",
            "Ligar avisos",
        )
        hoje.doesNotShow("Avisos desligados: se o robô parar, você não fica sabendo.")

        hoje.click("Ligar avisos")
        val started = shadowOf(hoje).nextStartedActivity
        assertNotNull("o botão Ligar avisos deve abrir as configurações de notificação do app", started)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, started.action)
        assertEquals(context.packageName, started.getStringExtra(Settings.EXTRA_APP_PACKAGE))

        val funcionamento = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        funcionamento.shows("Um aviso está desligado no celular: Cliente pediu atendimento")
        funcionamento.doesNotShow(
            "Avisos ligados: o celular te avisa se o robô parar",
            "Avisos desligados: se o robô parar, você não fica sabendo.",
        )
    }

    @Test fun `blocked booking or blind window channel stays quiet in Hoje and shows the channel name in Funcionamento`() {
        readyRobot(paused = false)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)

        blockChannel(BookingAlerts.CHANNEL_ID)
        val hojeBooking = launch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        hojeBooking.shows("Robô respondendo no WhatsApp")
        hojeBooking.doesNotShow(
            "Ligar avisos",
            "Um aviso está desligado no celular: Horários marcados pelo robô",
            "Avisos desligados: se o robô parar, você não fica sabendo.",
        )

        val funcBooking = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        funcBooking.shows("Um aviso está desligado no celular: Horários marcados pelo robô")
        funcBooking.doesNotShow("Avisos ligados: o celular te avisa se o robô parar")

        manager.deleteNotificationChannel(BookingAlerts.CHANNEL_ID)
        blockChannel(BlindWindowNotice.CHANNEL_ID)
        val hojeBlind = relaunch(AppNavigationState().navigate(Destination.Tab(com.barberflow.app.ui.shell.MainTab.HOJE)))
        hojeBlind.shows("Robô respondendo no WhatsApp")
        hojeBlind.doesNotShow("Ligar avisos", "Um aviso está desligado no celular: Clientes sem resposta")

        val funcBlind = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        funcBlind.shows("Um aviso está desligado no celular: Clientes sem resposta")
        funcBlind.doesNotShow("Avisos ligados: o celular te avisa se o robô parar")
    }

    @Test fun `Hoje shows booking gap attention banner when robot is active without service, professional or hours and opens Salao`() {
        readyRobot(paused = false, seedCatalog = false)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        runBlocking {
            db.dao().saveService(ServiceEntity("s-inativo", "Degradê", 40, 4_500L, active = false))
            db.dao().saveProfessional(ProfessionalEntity("p-ativo", "Danilo", active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p-ativo", "s-inativo"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w-ativo", "p-ativo", 2, 9 * 60, 18 * 60))
        }

        // 1) Sem serviço ativo: mostra a frase de atenção, não pausa o robô, e o toque abre Salão.
        val semServico = launch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        semServico.shows("Sem nenhum serviço ativo, o robô não consegue marcar horário.", "Arrumar")
        semServico.doesNotShow("Robô respondendo no WhatsApp")
        assertFalse("o aviso não pode desligar o robô", MessagingSettings(context).paused)
        semServico.click("Sem nenhum serviço ativo, o robô não consegue marcar horário.")
        semServico.shows("SERVIÇOS E EQUIPE", "Salão", "Degradê")

        // 2) Com serviço ativo, mas sem profissional ativo.
        runBlocking {
            db.dao().saveService(ServiceEntity("s-inativo", "Degradê", 40, 4_500L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("p-ativo", "Danilo", active = false))
        }
        val semProfissional = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        semProfissional.shows("Sem nenhum profissional ativo, o robô não consegue marcar horário.", "Arrumar")
        semProfissional.doesNotShow("Robô respondendo no WhatsApp")
        semProfissional.click("Sem nenhum profissional ativo, o robô não consegue marcar horário.")
        semProfissional.shows("SERVIÇOS E EQUIPE", "Salão", "Danilo")

        // 3) Com serviço e profissional ativos, mas sem jornada.
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p-ativo", "Danilo", active = true))
            db.dao().deleteWorkingHours("w-ativo")
        }
        val semJornada = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        semJornada.shows("Sem nenhum horário na jornada, o robô não consegue marcar horário.", "Arrumar")
        semJornada.doesNotShow("Robô respondendo no WhatsApp")
        semJornada.click("Sem nenhum horário na jornada, o robô não consegue marcar horário.")
        semJornada.shows("SERVIÇOS E EQUIPE", "Salão", "Danilo")

        // 4) Quando a jornada volta, a faixa volta para "Robô respondendo no WhatsApp".
        runBlocking {
            db.dao().saveWorkingHours(WorkingHoursEntity("w-volta", "p-ativo", 3, 9 * 60, 18 * 60))
        }
        val pronto = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        pronto.shows("Robô respondendo no WhatsApp")
        pronto.doesNotShow(
            "Sem nenhum serviço ativo, o robô não consegue marcar horário.",
            "Sem nenhum profissional ativo, o robô não consegue marcar horário.",
            "Sem nenhum horário na jornada, o robô não consegue marcar horário.",
        )

        // 5) Só do Salão: ninguém faz o serviço ativo. O aviso entra no lugar do banner verde e o toque abre Salão.
        runBlocking { db.dao().deleteServicesForProfessional("p-ativo") }
        val ninguemFaz = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        ninguemFaz.shows("Sem ninguém para fazer os serviços, o robô não consegue marcar horário.", "Arrumar")
        ninguemFaz.doesNotShow("Robô respondendo no WhatsApp")
        ninguemFaz.click("Sem ninguém para fazer os serviços, o robô não consegue marcar horário.")
        ninguemFaz.shows("SERVIÇOS E EQUIPE", "Salão", "Danilo")

        // Controle: com o robô pausado e sem jornada, prevalece "Robô desligado no WhatsApp".
        runBlocking { db.dao().deleteWorkingHours("w-volta") }
        MessagingSettings(context).paused = true
        val desligado = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        desligado.shows("Robô desligado no WhatsApp")
        desligado.doesNotShow("Sem nenhum horário na jornada, o robô não consegue marcar horário.")
    }

    @Test fun `Hoje keeps active banner while catalog lists are still loading and only shows gap after all three load`() {
        readyRobot(paused = false, seedCatalog = false)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val servicesFlow = MutableSharedFlow<List<ServiceEntity>>(replay = 1)
        val professionalsFlow = MutableSharedFlow<List<ProfessionalEntity>>(replay = 1)
        val workingHoursFlow = MutableSharedFlow<List<WorkingHoursEntity>>(replay = 1)
        val linksFlow = MutableSharedFlow<List<ProfessionalServiceEntity>>(replay = 1)
        val flows = OperationalDataFlows(
            services = { servicesFlow },
            professionals = { professionalsFlow },
            clients = { flowOf(emptyList()) },
            appointments = { flowOf(emptyList()) },
            workingHours = { workingHoursFlow },
            timeBlocks = { flowOf(emptyList()) },
            messagingBindings = { flowOf(emptyList()) },
            settings = { flowOf(null) },
            professionalServices = { linksFlow },
        )

        val activity = launchWithFlows(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)), flows)

        // Enquanto nenhuma lista chegou do banco, a faixa não pisca aviso falso.
        activity.flowShows("Robô respondendo no WhatsApp")
        activity.flowDoesNotShow(
            "Sem nenhum serviço ativo, o robô não consegue marcar horário.",
            "Sem nenhum profissional ativo, o robô não consegue marcar horário.",
            "Sem nenhum horário na jornada, o robô não consegue marcar horário.",
        )

        // Só serviços chegaram: equipe e jornadas ainda carregando -> nada de aviso falso.
        assertTrue(servicesFlow.tryEmit(listOf(ServiceEntity("s1", "Corte navalhado", 30, 4_500L, active = true))))
        flowSettle()
        activity.flowShows("Robô respondendo no WhatsApp")
        activity.flowDoesNotShow(
            "Sem nenhum profissional ativo, o robô não consegue marcar horário.",
            "Sem nenhum horário na jornada, o robô não consegue marcar horário.",
        )

        // Serviços e equipe chegaram, mas jornadas ainda carregando -> ainda sem aviso falso.
        assertTrue(professionalsFlow.tryEmit(listOf(ProfessionalEntity("p1", "Otávio", active = true))))
        flowSettle()
        activity.flowShows("Robô respondendo no WhatsApp")
        activity.flowDoesNotShow("Sem nenhum horário na jornada, o robô não consegue marcar horário.")

        // Agora as jornadas chegam vazias de verdade: o aviso aparece.
        assertTrue(workingHoursFlow.tryEmit(emptyList()))
        flowSettle()
        activity.flowShows("Sem nenhum horário na jornada, o robô não consegue marcar horário.", "Arrumar")
        activity.flowDoesNotShow("Robô respondendo no WhatsApp")

        // Chegando uma jornada ativa, volta ao normal.
        assertTrue(workingHoursFlow.tryEmit(listOf(WorkingHoursEntity("w1", "p1", 4, 9 * 60, 18 * 60))))
        flowSettle()
        activity.flowShows("Robô respondendo no WhatsApp")
        activity.flowDoesNotShow("Sem nenhum horário na jornada, o robô não consegue marcar horário.")

        // Até aqui os vínculos (quem faz cada serviço) não chegaram, e nada piscou. Chegando vazios de verdade, avisa.
        val semNinguem = "Sem ninguém para fazer os serviços, o robô não consegue marcar horário."
        activity.flowDoesNotShow(semNinguem)
        assertTrue(linksFlow.tryEmit(emptyList()))
        flowSettle()
        activity.flowShows(semNinguem, "Arrumar")
        activity.flowDoesNotShow("Robô respondendo no WhatsApp")
        assertTrue(linksFlow.tryEmit(listOf(ProfessionalServiceEntity("p1", "s1"))))
        flowSettle()
        activity.flowShows("Robô respondendo no WhatsApp")
        activity.flowDoesNotShow(semNinguem)
    }

    @Test fun `Hoje shows both booking gap and Ligar avisos when robot is active with missing setup and alerts off`() {
        readyRobot(paused = false, seedCatalog = false)
        alertsOff(askable = true)
        runBlocking {
            db.dao().saveService(ServiceEntity("s-inativo", "Degradê", 40, 4_500L, active = false))
            db.dao().saveProfessional(ProfessionalEntity("p-ativo", "Danilo", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("w-ativo", "p-ativo", 2, 9 * 60, 18 * 60))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        activity.shows(
            "Sem nenhum serviço ativo, o robô não consegue marcar horário.",
            "Arrumar",
            "Avisos desligados: se o robô parar, você não fica sabendo.",
            "Ligar avisos",
        )

        // Tocar em "Ligar avisos" pede a permissão sem navegar para Barbearia.
        activity.click("Ligar avisos")
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull("Ligar avisos deve abrir o pedido de permissão do Android", request)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        assertEquals(1, RobotWatchState(context).permissionRequests)
        activity.shows("Sem nenhum serviço ativo, o robô não consegue marcar horário.")

        // Tocar no aviso de cadastro abre Salão normalmente.
        activity.click("Sem nenhum serviço ativo, o robô não consegue marcar horário.")
        activity.shows("SERVIÇOS E EQUIPE", "Salão", "Degradê")

        // Com apenas o canal "Cliente pediu atendimento" bloqueado, também mostra os dois avisos.
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        blockChannel(BarberRequestAlerts.CHANNEL_ID)
        val canalBloqueado = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
        canalBloqueado.shows(
            "Sem nenhum serviço ativo, o robô não consegue marcar horário.",
            "Arrumar",
            "Um aviso está desligado no celular: Cliente pediu atendimento",
            "Ligar avisos",
        )
    }
}
