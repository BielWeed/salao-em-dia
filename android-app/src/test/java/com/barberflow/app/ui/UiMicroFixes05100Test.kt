package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.notificationSettingsOpener
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.update.UPDATE_ALERTS_ACTION_LABEL
import com.barberflow.app.update.UPDATE_ALERTS_OFF_TEXT
import com.barberflow.app.update.UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdatePanel
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.time.ZoneId

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class UiMicroFixes05100Test : ClientesHarness() {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalNotificationSettingsOpener = notificationSettingsOpener
    private var openedDb: AppDatabase? = null
    private var keysDir: File? = null

    @Before
    fun setUpState() {
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun tearDownState() {
        notificationSettingsOpener = originalNotificationSettingsOpener
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        openedDb?.close()
        openedDb = null
        keysDir?.deleteRecursively()
        keysDir = null
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun openDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }

    private fun seedReadyRobot() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        keysDir = File(context.cacheDir, "ui-micro-05100-keys-${System.nanoTime()}").apply { mkdirs() }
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
            paused = false
        }
        RobotWatchState(context).permissionRequests = 2
    }

    private fun blockChannel(channelId: String, name: String) {
        notifications.deleteNotificationChannel(channelId)
        notifications.createNotificationChannel(
            NotificationChannel(channelId, name, NotificationManager.IMPORTANCE_NONE),
        )
    }

    private fun awaitTexto(expected: String) {
        var tries = 0
        while (texts().none { it == expected } && tries++ < 80) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("esperava '$expected' na tela; tem: ${texts()}", texts().any { it == expected })
    }

    private fun awaitSemTexto(unexpected: String) {
        var tries = 0
        while (texts().any { it == unexpected } && tries++ < 80) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            Thread.sleep(25)
            settle()
        }
        assertTrue("não esperava '$unexpected' na tela; tem: ${texts()}", texts().none { it == unexpected })
    }

    private fun assertUnavailableErrorAssertive() {
        val errorNode = allNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                it.text == UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT
            }
        }
        assertNotNull("erro ao abrir ajustes deve estar na árvore semântica", errorNode)
        assertEquals(
            LiveRegionMode.Assertive,
            errorNode!!.config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test(timeout = 30_000)
    fun `UpdatePanel preserves alertsSettingsUnavailable on rejected tap inside 800ms and clears after 800ms`() {
        Assume.assumeTrue("requer canal de auto-atualização ativo", BuildConfig.SELF_UPDATE_ENABLED)
        UpdateRuntime.configProvider = { null }
        blockChannel(UpdateNotification.CHANNEL_ID, UpdateNotification.CHANNEL_NAME)

        var openerCalls = 0
        var openerResult = false
        notificationSettingsOpener = {
            openerCalls++
            openerResult
        }

        mostrar { UpdatePanel() }
        awaitTexto(UPDATE_ALERTS_ACTION_LABEL)
        mostra(UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        // 1o toque falha ao abrir ajustes e mostra erro assertivo.
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals(1, openerCalls)
        mostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
        assertUnavailableErrorAssertive()

        // 2o toque dentro de 800 ms é rejeitado pelo tapGuard e NÃO apaga o erro nem dispara ajustes.
        openerResult = true
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals("2o toque dentro de 800 ms deve ser bloqueado", 1, openerCalls)
        mostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        // Novo toque aceito após 800 ms abre ajustes e limpa a mensagem de erro.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals("toque após 800 ms deve disparar ajustes", 2, openerCalls)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen active banner preserves error inside 800ms and clears on accepted tap after 800ms`() {
        seedReadyRobot()
        blockChannel(RobotAlerts.CHANNEL_PARADO, RobotAlerts.CHANNEL_PARADO)
        val db = openDb()
        val data = AppData(
            services = listOf(ServiceEntity("s-1", "Corte", 30, 4_000L, active = true)),
            professionals = listOf(ProfessionalEntity("p-1", "Henrique", active = true)),
            clients = emptyList(),
            appointments = emptyList(),
            workingHours = listOf(WorkingHoursEntity("w-1", "p-1", 1, 9 * 60, 18 * 60)),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = ZoneId.of("America/Sao_Paulo"),
            professionalServices = listOf(ProfessionalServiceEntity("p-1", "s-1")),
        )
        val host = ScreenHost(
            busy = false,
            execute = {},
            navigate = {},
            onOpenAppointment = {},
        )

        var openerCalls = 0
        var openerResult = false
        notificationSettingsOpener = {
            openerCalls++
            openerResult
        }

        mostrar { HojeScreen(db = db, data = data, host = host) }
        awaitTexto(UPDATE_ALERTS_ACTION_LABEL)
        mostra("Robô respondendo no WhatsApp", UPDATE_ALERTS_ACTION_LABEL)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        // 1o toque falha e mostra aviso assertivo.
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals(1, openerCalls)
        mostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
        assertUnavailableErrorAssertive()

        // 2o toque dentro de 800 ms não apaga o erro nem chama os ajustes.
        openerResult = true
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals("2o toque dentro de 800 ms deve ser bloqueado", 1, openerCalls)
        mostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        // Novo toque aceito após 800 ms limpa o erro.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals("toque após 800 ms deve disparar ajustes", 2, openerCalls)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen missing booking setup banner shows error on failure and resets when alerts return`() {
        seedReadyRobot()
        blockChannel(RobotAlerts.CHANNEL_PARADO, RobotAlerts.CHANNEL_PARADO)
        val db = openDb()
        val data = fakeAppData()
        val host = ScreenHost(
            busy = false,
            execute = {},
            navigate = {},
            onOpenAppointment = {},
        )

        var openerCalls = 0
        notificationSettingsOpener = {
            openerCalls++
            false
        }

        mostrar { HojeScreen(db = db, data = data, host = host) }
        awaitTexto(UPDATE_ALERTS_ACTION_LABEL)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals(1, openerCalls)
        mostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
        assertUnavailableErrorAssertive()

        // 2o toque dentro de 800 ms é bloqueado e mantém o erro visível.
        clicar(UPDATE_ALERTS_ACTION_LABEL)
        assertEquals(1, openerCalls)
        mostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        // Quando os avisos voltam a ficar ativos, aviso e erro somem e o erro não reaparece depois.
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        repeat(16) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
        awaitSemTexto(UPDATE_ALERTS_ACTION_LABEL)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

        blockChannel(RobotAlerts.CHANNEL_PARADO, RobotAlerts.CHANNEL_PARADO)
        repeat(16) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
        awaitTexto(UPDATE_ALERTS_ACTION_LABEL)
        naoMostra(UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
    }
}
