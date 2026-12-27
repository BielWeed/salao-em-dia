package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Looper
import android.os.PowerManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HealthPanel
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.notificationSettingsOpener
import com.barberflow.app.messaging.rememberAskAlertsPermission
import com.barberflow.app.messaging.rememberEnableAlerts
import com.barberflow.app.readIgnoringBatteryOptimizations
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPowerManager

@Implements(PowerManager::class)
class FailingBatteryPowerManagerShadow : ShadowPowerManager() {
    @Implementation
    override fun isIgnoringBatteryOptimizations(packageName: String?): Boolean {
        nextFailure.getAndSet(null)?.let { throw it }
        return super.isIgnoringBatteryOptimizations(packageName)
    }

    companion object {
        val nextFailure = AtomicReference<RuntimeException?>(null)
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class RoboGuiaAlertsPolish05100Test : ClientesHarness() {
    private var openedDb: AppDatabase? = null

    @After
    fun limparEstado() {
        FailingBatteryPowerManagerShadow.nextFailure.set(null)
        openedDb?.close()
        openedDb = null
        ActivationRuntime.resetForTest()
    }

    private fun abrirBanco(context: Context): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }

    private fun isHealthPanelReady(): Boolean {
        val currentTexts = texts()
        return currentTexts.any { it.contains("Banco v") } &&
            currentTexts.any { it == "Estado atualizado localmente." } &&
            allNodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
    }

    private fun awaitHealthLoaded() {
        var tries = 0
        while (!isHealthPanelReady() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(
            "esperava diagnóstico carregado; textos: ${texts()}",
            isHealthPanelReady(),
        )
        settle()
    }

    @Test(timeout = 30_000)
    @Config(
        sdk = [34],
        qualifiers = "w360dp-h900dp-xhdpi",
        shadows = [FailingBatteryPowerManagerShadow::class],
    )
    fun `HealthPanel survives PowerManager RuntimeException returning null`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FailingBatteryPowerManagerShadow.nextFailure.set(IllegalStateException("binder dead"))
        val runtimeResult = runBlocking { readIgnoringBatteryOptimizations(context) }
        assertNull("RuntimeException de Binder deve retornar null", runtimeResult)

        FailingBatteryPowerManagerShadow.nextFailure.set(SecurityException("power denied"))
        val securityResult = runBlocking { readIgnoringBatteryOptimizations(context) }
        assertNull("SecurityException de PowerManager deve retornar null", securityResult)

        val db = abrirBanco(context)
        FailingBatteryPowerManagerShadow.nextFailure.set(RuntimeException("binder transient error"))
        mostrar {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                HealthPanel(db = db)
            }
        }
        awaitHealthLoaded()

        assertNull(
            "shadow deve ter lançado a falha simulada no PowerManager",
            FailingBatteryPowerManagerShadow.nextFailure.get(),
        )
        mostra("Estado atualizado localmente.", "Bateria: estado não consultado")
        naoMostra("Não foi possível consultar o diagnóstico. Tente atualizar.")
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `RoboGuiaScreen keeps title heading without word split at w320dp 2x`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            MessagingSettings(context).clearLocalData()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()

            mostrar(fontScale = 2.0f) {
                RoboGuiaScreen(onBack = {})
            }

            val titleNode = textoSolto("Ligar o robô do WhatsApp")
            assertTrue(
                "título deve manter semântica heading()",
                titleNode.config.contains(SemanticsProperties.Heading),
            )
            confereInteiro(titleNode, "RoboGuiaScreen titulo w320dp 2x")
        } finally {
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `rememberEnableAlerts handles launch failure without incrementing count`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousOpener = notificationSettingsOpener
        var launchCalls = 0
        var openerCalls = 0
        var settingsFailedCalls = 0
        var answeredCalls = 0
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launchCalls++
                when (launchCalls) {
                    1 -> throw ActivityNotFoundException("sem tela de permissao")
                    2 -> throw SecurityException("permissao bloqueada")
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        try {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
            notificationSettingsOpener = {
                openerCalls++
                false
            }

            mostrar {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    val enableAlerts = rememberEnableAlerts(
                        onOpenSettingsFailed = { settingsFailedCalls++ },
                        onAnswered = { answeredCalls++ },
                    )
                    Button(onClick = enableAlerts) { Text("Ligar avisos") }
                }
            }

            clicar("Ligar avisos")
            assertEquals(1, launchCalls)
            assertEquals(0, RobotWatchState(context).permissionRequests)
            assertEquals(0, answeredCalls)
            assertEquals(1, openerCalls)
            assertEquals(1, settingsFailedCalls)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Ligar avisos")
            assertEquals(2, launchCalls)
            assertEquals(0, RobotWatchState(context).permissionRequests)
            assertEquals(0, answeredCalls)
            assertEquals(2, openerCalls)
            assertEquals(2, settingsFailedCalls)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Ligar avisos")
            assertEquals(3, launchCalls)
            assertEquals(1, RobotWatchState(context).permissionRequests)
        } finally {
            notificationSettingsOpener = previousOpener
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test(timeout = 30_000)
    fun `rememberAskAlertsPermission returns false on failure without counting`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var launchCalls = 0
        var launchFailedCalls = 0
        var answeredCalls = 0
        var lastResult: Boolean? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launchCalls++
                when (launchCalls) {
                    1 -> throw ActivityNotFoundException("sem tela de permissao")
                    2 -> throw SecurityException("permissao bloqueada")
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        try {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            mostrar {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    val ask = rememberAskAlertsPermission(
                        onLaunchFailed = { launchFailedCalls++ },
                        onAnswered = { answeredCalls++ },
                    )
                    Button(onClick = { lastResult = ask() }) { Text("Perguntar avisos") }
                }
            }

            clicar("Perguntar avisos")
            assertEquals(false, lastResult)
            assertEquals(1, launchFailedCalls)
            assertEquals(0, answeredCalls)
            assertEquals(0, RobotWatchState(context).permissionRequests)

            clicar("Perguntar avisos")
            assertEquals(false, lastResult)
            assertEquals(2, launchFailedCalls)
            assertEquals(0, answeredCalls)
            assertEquals(0, RobotWatchState(context).permissionRequests)

            clicar("Perguntar avisos")
            assertEquals(true, lastResult)
            assertEquals(2, launchFailedCalls)
            assertEquals(1, RobotWatchState(context).permissionRequests)
        } finally {
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
