package com.barberflow.app.update

import android.app.AlarmManager
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * O aviso de "Nova versão disponível" de uma versão que o vigia já viu ser retirada do canal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateWithdrawnNoticeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private var clock = 1_800_000_000_000L
    private val installed = 34
    private val config = UpdateConfiguration(
        manifestUrl = "https://updates.example.test/manifest.json",
        publicKey = java.util.Base64.getEncoder().encodeToString(
            java.security.KeyPairGenerator.getInstance("EC")
                .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().public.encoded,
        ),
    )

    @Before fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateBackgroundCheck.alarmBackground = { it.run() }
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(alarmManager).scheduledAlarms.clear()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { installed }
    }

    @After fun tearDown() {
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateRuntime.resetForTest()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun update(versionCode: Int) = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.6.$versionCode",
        downloadUrl = "https://updates.example.test/releases/v$versionCode.apk",
        sha256 = "a".repeat(64),
        expiresAt = clock + 30L * 86_400_000L,
    )

    @Test fun `background check that sees the update withdrawn takes the notice off the screen too`() = runBlocking {
        val v35 = update(installed + 1)
        var served: VerifiedUpdate? = v35
        UpdateBackgroundCheck.manifestFetcher = { _, _, _ -> served }

        UpdateBackgroundCheck.runIfDue(context)
        assertEquals(v35, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.Available(v35), UpdateRuntime.state.value)

        clock += 65 * 60_000L
        served = null
        UpdateBackgroundCheck.runIfDue(context)
        assertNull("versão retirada: o aviso não pode continuar por mais uma hora", UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)

        // Abrir o app logo depois (dentro da janela de 1 h, sem rede) também não traz o aviso de volta.
        clock += 5 * 60_000L
        UpdateRuntime.runStartupTasks(context)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test fun `background check that finds no update leaves an install failure on screen`() {
        val v35 = update(installed + 1)
        UpdateRuntime.setAvailableUpdateForTest(v35)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_FAILED, v35)
        UpdateBackgroundCheck.manifestFetcher = { _, _, _ -> null }
        UpdateBackgroundCheck.runIfDue(context)
        assertEquals(
            "a falha de instalação continua na tela para o dono ver",
            UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v35),
            UpdateRuntime.state.value,
        )
    }
}
