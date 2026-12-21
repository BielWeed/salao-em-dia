package com.barberflow.app.update

import android.app.AlarmManager
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    // O aviso nasce de um manifesto assinado em NOTICE_ISSUED_AT; a retirada e um manifesto assinado depois.
    private val noticeIssuedAt = 1_799_000_000_000L

    private fun postNoticeFor(v: VerifiedUpdate): SharedPrefsUpdateCheckStore {
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val store = SharedPrefsUpdateCheckStore(context)
        assertTrue(UpdateNotification(context, notifier = { _, _ -> }).notifyIfNew(v, installed, noticeIssuedAt))
        assertFalse("o aviso da versão ${v.versionCode} está na bandeja", store.isNotificationCleared())
        return store
    }

    @Test fun `manual check that finds the update withdrawn takes the notice off the tray`() {
        val store = postNoticeFor(update(installed + 1))
        clock += 65 * 60_000L
        // Retirada: o canal passou a servir um manifesto da versao instalada, assinado DEPOIS do que gerou o aviso.
        UpdateRuntime.manifestReader = { ManifestReading(null, noticeIssuedAt + 60_000L) }
        UpdateRuntime.checkForUpdates(context)
        awaitUpToDate()
        // A consulta manual marca "sem atualizacao" na tela e SO DEPOIS tira o aviso da bandeja (fora da trava da tela): esperar o
        // aviso sair, nao so a tela, senao o teste corre contra a propria consulta.
        assertTrue("a consulta manual confirmou que a versão saiu: o aviso dela sai da bandeja", awaitNoticeCleared(store))
    }

    @Test fun `opening the app with no answer from the channel keeps the notice because nobody knows if the update left`() = runBlocking {
        val store = postNoticeFor(update(installed + 1))
        clock += 65 * 60_000L
        UpdateRuntime.manifestFetcher = { throw java.io.IOException("sem rede") }
        UpdateRuntime.runStartupTasks(context)
        assertFalse("sem resposta do canal o aviso fica", store.isNotificationCleared())
    }

    @Test fun `opening the app with the notified update still on the channel keeps the notice`() = runBlocking {
        val v35 = update(installed + 1)
        val store = postNoticeFor(v35)
        clock += 65 * 60_000L
        // Leitura POSTERIOR ao aviso que ainda oferece a 35: o carimbo sozinho limparia se "versão ainda oferecida" valesse como retirada.
        UpdateRuntime.manifestReader = { ManifestReading(v35, noticeIssuedAt + 60_000L) }
        UpdateRuntime.runStartupTasks(context)
        assertFalse("a versão avisada segue no canal: o aviso fica", store.isNotificationCleared())
    }

    private fun awaitNoticeCleared(store: SharedPrefsUpdateCheckStore): Boolean {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!store.isNotificationCleared() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        return store.isNotificationCleared()
    }

    private fun awaitUpToDate() {
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value != UpdateCheckState.UpToDate && System.currentTimeMillis() < deadline) Thread.sleep(20)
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
