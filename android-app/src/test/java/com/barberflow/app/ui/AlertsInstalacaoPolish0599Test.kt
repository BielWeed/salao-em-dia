package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.legendaBotaoInstalacao
import com.barberflow.app.instalacao.rotuloBotao
import com.barberflow.app.instalacao.totalEtapasInstalacao
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.notificationSettingsOpener
import com.barberflow.app.messaging.rememberEnableAlerts
import com.barberflow.app.messaging.robotSdkIntProvider
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class AlertsInstalacaoPolish0599Test : ClientesHarness() {
    private var openedDb: AppDatabase? = null

    @After
    fun fecharBanco() {
        fechaHarness()
        openedDb?.close()
        openedDb = null
    }

    private fun abrirBanco(context: Context): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }

    private fun awaitNode(description: String, find: () -> SemanticsNode?): SemanticsNode {
        var found = find()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error("esperava '$description'; textos=${texts()} descricoes=${descriptions()}")
    }

    private fun showInstalacao(db: AppDatabase) {
        mostrar {
            InstalacaoScreen(
                db = db,
                data = fakeAppData(),
                host = ScreenHost(
                    busy = false,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                onBack = {},
                onOpen = {},
            )
        }
    }

    @Test
    fun `rememberEnableAlerts blocks duplicate ASK and avoids OPEN_SETTINGS while permission dialog is in flight`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousOpener = notificationSettingsOpener
        var settingsOpens = 0
        var answeredCount = 0
        try {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
            notificationSettingsOpener = {
                settingsOpens++
                true
            }

            mostrar {
                val enableAlerts = rememberEnableAlerts(onAnswered = { answeredCount++ })
                Button(onClick = enableAlerts) { Text("Ligar avisos") }
            }

            clicar("Ligar avisos")
            val request = shadowOf(activity).lastRequestedPermission
            assertNotNull("primeiro toque deve pedir POST_NOTIFICATIONS", request)
            assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
            assertEquals(1, RobotWatchState(context).permissionRequests)
            assertEquals(0, settingsOpens)

            // Segundo toque imediato dentro da janela de 800 ms não abre settings por cima do diálogo.
            clicar("Ligar avisos")
            assertEquals(0, settingsOpens)
            assertEquals(1, RobotWatchState(context).permissionRequests)
            assertEquals(0, answeredCount)

            // Mesmo após o cooldown de 800 ms, enquanto onResult não chegar, não pode abrir OPEN_SETTINGS.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Ligar avisos")
            assertEquals(0, settingsOpens)
            assertEquals(1, RobotWatchState(context).permissionRequests)
            assertEquals(0, answeredCount)

            // Quando o resultado da permissão chega, o bloqueio em voo libera e o toque seguinte abre settings.
            activity.onRequestPermissionsResult(
                request.requestCode,
                request.requestedPermissions,
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )
            settle()
            assertEquals(1, answeredCount)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Ligar avisos")
            assertEquals(1, settingsOpens)
        } finally {
            notificationSettingsOpener = previousOpener
        }
    }

    @Test
    fun `rememberEnableAlerts blocks second OPEN_SETTINGS within cooldown and releases after 800ms`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousOpener = notificationSettingsOpener
        var settingsOpens = 0
        try {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
            notificationSettingsOpener = {
                settingsOpens++
                true
            }

            mostrar {
                val enableAlerts = rememberEnableAlerts()
                Button(onClick = enableAlerts) { Text("Ligar avisos") }
            }

            clicar("Ligar avisos")
            assertEquals(1, settingsOpens)

            // Toque rápido logo em seguida (settle() avança só 300 ms < 800 ms) deve ser bloqueado.
            clicar("Ligar avisos")
            assertEquals(1, settingsOpens)

            // Após o cooldown de 800 ms, um novo toque volta a abrir as configurações.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Ligar avisos")
            assertEquals(2, settingsOpens)
        } finally {
            notificationSettingsOpener = previousOpener
        }
    }

    @Test
    fun `rotuloBotao and legendaBotaoInstalacao use total 2 for unsupported Android and total 3 for Android 9 plus`() {
        assertEquals(2, totalEtapasInstalacao(androidSuportado = false))
        assertEquals(3, totalEtapasInstalacao(androidSuportado = true))

        assertEquals(
            "Configurar tudo",
            rotuloBotao(listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.BATERIA), total = totalEtapasInstalacao(false)),
        )
        assertEquals(
            "Continuar configuração · falta 1",
            rotuloBotao(listOf(EtapaInstalacao.BATERIA), total = totalEtapasInstalacao(false)),
        )
        assertEquals("", rotuloBotao(emptyList(), total = totalEtapasInstalacao(false)))

        assertEquals(
            "Configurar tudo",
            rotuloBotao(
                listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA),
                total = totalEtapasInstalacao(true),
            ),
        )
        assertEquals(
            "Continuar configuração · faltam 2",
            rotuloBotao(listOf(EtapaInstalacao.ROBO, EtapaInstalacao.BATERIA), total = totalEtapasInstalacao(true)),
        )

        assertEquals(
            "2 passos simples: ativar e liberar a bateria.",
            legendaBotaoInstalacao(androidSuportado = false),
        )
        assertEquals(
            "3 passos simples: ativar, ligar o robô e liberar a bateria.",
            legendaBotaoInstalacao(androidSuportado = true),
        )
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen shows Configurar tudo and 2 passos caption when Android is below 9`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousSdkProvider = robotSdkIntProvider
        try {
            MessagingSettings(context).clearLocalData()
            ActivationRuntime.resetForTest()
            shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, false)
            robotSdkIntProvider = { Build.VERSION_CODES.O }

            showInstalacao(abrirBanco(context))
            awaitNode("Configurar tudo") { nodeWithTextOrNull("Configurar tudo") }
            awaitNode("2 passos simples: ativar e liberar a bateria.") {
                nodeWithTextOrNull("2 passos simples: ativar e liberar a bateria.")
            }
            naoMostra(
                "Continuar configuração · faltam 2",
                "3 passos simples: ativar, ligar o robô e liberar a bateria.",
            )
        } finally {
            robotSdkIntProvider = previousSdkProvider
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen shows Continuar configuracao falta 1 and 2 passos caption when only battery remains below 9`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousSdkProvider = robotSdkIntProvider
        var keysDir: File? = null
        try {
            MessagingSettings(context).clearLocalData()
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "polish-0599-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                controller.initialize()
                assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.issuer().issue(deviceId)))
            }
            ActivationRuntime.setForTest(controller)
            shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, false)
            robotSdkIntProvider = { Build.VERSION_CODES.O }

            showInstalacao(abrirBanco(context))
            awaitNode("Continuar configuração · falta 1") {
                nodeWithTextOrNull("Continuar configuração · falta 1")
            }
            awaitNode("2 passos simples: ativar e liberar a bateria.") {
                nodeWithTextOrNull("2 passos simples: ativar e liberar a bateria.")
            }
            naoMostra(
                "Configurar tudo",
                "3 passos simples: ativar, ligar o robô e liberar a bateria.",
            )
        } finally {
            robotSdkIntProvider = previousSdkProvider
            ActivationRuntime.resetForTest()
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen shows Configurar tudo and 3 passos caption on Android 9 plus`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousSdkProvider = robotSdkIntProvider
        try {
            MessagingSettings(context).clearLocalData()
            ActivationRuntime.resetForTest()
            shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, false)
            robotSdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }

            showInstalacao(abrirBanco(context))
            awaitNode("Configurar tudo") { nodeWithTextOrNull("Configurar tudo") }
            awaitNode("3 passos simples: ativar, ligar o robô e liberar a bateria.") {
                nodeWithTextOrNull("3 passos simples: ativar, ligar o robô e liberar a bateria.")
            }
            naoMostra("2 passos simples: ativar e liberar a bateria.")
        } finally {
            robotSdkIntProvider = previousSdkProvider
            ActivationRuntime.resetForTest()
        }
    }
}
