package com.barberflow.app.instalacao

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
class InstalacaoComponentsTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, false)
    }

    @After
    fun tearDown() {
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
    }

    private fun activateDevice() {
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val keys = TestKeys(temporary.newFolder("vault-${System.nanoTime()}"))
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
        )
    }

    @Test
    fun `readEtapasPendentes omits ROBO on sdk 27 while keeping ATIVACAO and BATERIA`() = runBlocking {
        assertEquals(
            listOf(EtapaInstalacao.ATIVACAO, EtapaInstalacao.BATERIA),
            readEtapasPendentes(context),
        )

        activateDevice()
        assertEquals(
            listOf(EtapaInstalacao.BATERIA),
            readEtapasPendentes(context),
        )

        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        assertEquals(
            emptyList<EtapaInstalacao>(),
            readEtapasPendentes(context),
        )
    }

    @Test
    @Config(sdk = [28])
    fun `readEtapasPendentes keeps ROBO pending on sdk 28 when robot is not ready`() = runBlocking {
        activateDevice()
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)

        assertEquals(
            listOf(EtapaInstalacao.ROBO),
            readEtapasPendentes(context),
        )
    }
}
