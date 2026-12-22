package com.barberflow.app.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** As telas do aviso: banner de Hoje, botão "Ligar o robô agora", Funcionamento e o passo novo do guia (spec A, D, E). */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class AvisosDoRoboScreenTest : ShellHarness() {
    private var keysDir: File? = null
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

    private fun readyRobot(paused: Boolean) {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val keys = TestKeys(keysDir!!)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationRuntime.newController(context, keys.verifier)
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.issuer().issue(deviceId)))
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
}
