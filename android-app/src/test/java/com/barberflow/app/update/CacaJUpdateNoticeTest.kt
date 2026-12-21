package com.barberflow.app.update

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Caca J1 (20/12/2026): o aviso de "Nova versao" de uma versao que AINDA vale nao pode ser apagado por uma consulta que leu um
 * manifesto MAIS VELHO que o do aviso (corrida entre o vigia e a consulta da abertura, ou o cache do CDN do GitHub servindo o
 * manifesto antigo por alguns minutos depois de publicar). Apagar queima o aviso: `notifyIfNew` recusa versao <= a ultima avisada.
 *
 * So uma consulta que PROVA que a versao saiu limpa o aviso: o manifesto lido foi assinado depois (ou ao mesmo tempo) do que gerou
 * o aviso (`issuedAt` lido >= `issuedAt` guardado do aviso). Resposta sem prova (manifesto mais velho, `issuedAt` desconhecido,
 * erro, aviso de antes do carimbo existir) NUNCA limpa.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CacaJUpdateNoticeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val store: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(context)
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
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { installed }
    }

    @After fun tearDown() {
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateBackgroundCheck.resetForTest()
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

    private fun trayNotice(): Notification? = shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    /** K4c: sem a prova do carimbo a consulta manual nao diz "atualizado": a oferta que ainda vale volta para a tela. */
    private fun awaitManualCheckKeepsTheOffer(offered: VerifiedUpdate) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value is UpdateCheckState.Checking && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
    }

    private fun awaitUpToDate() {
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value != UpdateCheckState.UpToDate && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }



    @Test fun `caca J1 - race - the open-app check that read an older manifest while the watchdog was notifying does not burn the notice`() = runBlocking {
        val v35 = update(installed + 1)
        // A consulta da abertura sai primeiro e le o manifesto VELHO (sem a 35); enquanto a resposta dela volta, o vigia le o novo,
        // grava o aviso da 35 e o poe na bandeja. Quando a consulta da abertura termina, ela so sabe que leu "sem versao".
        // Carimbos de verdade: o manifesto velho da abertura (1_000) e anterior ao novo do vigia (2_000).
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v35, 2_000L) }
        UpdateRuntime.manifestReader = {
            assertTrue("o vigia avisou a versao 35 no meio da consulta", UpdateBackgroundCheck.runIfDue(context))
            ManifestReading(null, 1_000L)
        }
        UpdateRuntime.runStartupTasks(context)
        assertEquals(v35.versionCode, store.readLastNotifiedVersionCode())
        assertEquals("o aviso guardou o carimbo do manifesto novo", 2_000L, store.readLastNotifiedManifestIssuedAt())
        assertFalse("o manifesto lido era mais velho que o do aviso: nao prova que a 35 saiu", store.isNotificationCleared())
        assertNotNull("o aviso da 35, que ainda vale, continua na bandeja", trayNotice())
        // E, se fosse apagado, nao voltava: `notifyIfNew` recusa versao <= a ultima avisada.
        assertFalse(UpdateNotification(context).notifyIfNew(v35, installed))
    }

    @Test fun `caca J1 - CDN still serving the old manifest to the manual check does not burn the notice`() {
        val v35 = watchdogNotifiesV35From(issuedAt = 2_000L)
        clock += 3 * 60_000L
        UpdateRuntime.manifestReader = { ManifestReading(null, 1_000L) }
        UpdateRuntime.checkForUpdates(context)
        awaitManualCheckKeepsTheOffer(v35)
        // A consulta manual marca a tela e SO DEPOIS decide sobre o aviso (fora da trava da tela): dar tempo dela terminar antes de
        // afirmar que nada foi limpo. Sem sinal de fim para esperar, o vermelho do teste (sem a correcao) aparece bem antes disto.
        Thread.sleep(500L)
        assertFalse("manifesto mais velho que o do aviso nao limpa", store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 - CDN still serving the old manifest to the watchdog does not burn the notice`() {
        watchdogNotifiesV35From(issuedAt = 2_000L)
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 1_000L) }
        UpdateBackgroundCheck.runIfDue(context)
        assertFalse("manifesto mais velho que o do aviso nao limpa", store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 control - failed fetch never clears`() = runBlocking {
        // Aviso COM carimbo, para a falha nao passar so porque o aviso nao tem carimbo. Na abertura, a leitura nula da falha
        // ja vira carimbo 0 e nao limparia a bandeja de qualquer jeito: e o cache e o estado que provam a guarda fetchSucceeded.
        val v35 = watchdogNotifiesV35From(issuedAt = 1_000L)
        assertEquals(v35, store.readCachedUpdate())
        clock += 65 * 60_000L
        UpdateRuntime.manifestFetcher = { throw java.io.IOException("sem rede") }
        UpdateRuntime.runStartupTasks(context)
        assertFalse(store.isNotificationCleared())
        assertNotNull(trayNotice())
        assertEquals("falha de rede na abertura nao apaga a versao guardada", v35, store.readCachedUpdate())
        assertFalse("falha de rede na abertura nao diz que o app esta atualizado", UpdateRuntime.state.value is UpdateCheckState.UpToDate)
    }

    @Test fun `caca J1 control - a notice posted before the stamp existed never clears on an answer without proof`() = runBlocking {
        // Aviso de uma 0.5.30 que atualizou: `last_notified_version_code` gravado, sem o carimbo do manifesto.
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE, installed + 1)
            .putBoolean(SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED, false)
            .commit()
        clock += 65 * 60_000L
        // Leitura COM carimbo (posterior a qualquer coisa): so a falta do carimbo do AVISO impede a limpeza.
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.runStartupTasks(context)
        assertFalse("sem carimbo guardado nao ha como provar: o aviso fica", store.isNotificationCleared())
        assertNull("nada foi postado nem apagado aqui", trayNotice())
    }
    // ---------- o que PROVA que a versao saiu: manifesto lido do aviso ou posterior ----------

    /** O vigia avisa a 35 lendo um manifesto assinado em [issuedAt] (a leitura inclui o carimbo, como a de verdade). */
    private fun watchdogNotifiesV35From(issuedAt: Long): VerifiedUpdate {
        val v35 = update(installed + 1)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v35, issuedAt) }
        assertTrue(UpdateBackgroundCheck.runIfDue(context))
        assertEquals(issuedAt, store.readLastNotifiedManifestIssuedAt())
        assertNotNull(trayNotice())
        return v35
    }

    @Test fun `caca J1 - a manifest signed after the notice that no longer offers the version takes the notice off - watchdog`() {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 2_000L) }
        UpdateBackgroundCheck.runIfDue(context)
        assertTrue("retirada de verdade (manifesto posterior sem a 35): o aviso sai", store.isNotificationCleared())
        assertNull(trayNotice())
    }

    @Test fun `caca J1 - a manifest signed BEFORE the notice never takes the notice off - watchdog`() {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 999L) }
        UpdateBackgroundCheck.runIfDue(context)
        assertFalse("manifesto mais velho que o do aviso: CDN atrasado, nao retirada", store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 - a manifest signed BEFORE the notice never takes the notice off - open app`() = runBlocking {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += 65 * 60_000L
        UpdateRuntime.manifestReader = { ManifestReading(null, 999L) }
        UpdateRuntime.runStartupTasks(context)
        assertFalse(store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 - a manifest signed after the notice takes the notice off - open app`() = runBlocking {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += 65 * 60_000L
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.runStartupTasks(context)
        assertTrue("a consulta da abertura leu um manifesto posterior sem a 35: o aviso sai", store.isNotificationCleared())
        assertNull(trayNotice())
    }

    @Test fun `caca J1 - a reading with the very stamp of the notice counts as proof - same manifest seen as expired between verify and check`() {
        // Fixa o limite da regra (>=): o mesmo carimbo e o mesmo manifesto. Em producao so aparece numa corrida de milissegundos: o
        // verificador aceita o manifesto e, logo depois, o checador ve o relogio passar do vencimento (o manifesto vencido de
        // verdade e rejeitado antes, como falha: ver o teste seguinte).
        val v35 = watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += 31L * 86_400_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v35, 1_000L) }
        UpdateBackgroundCheck.runIfDue(context)
        assertTrue("versao avisada vencida no canal: o aviso sai", store.isNotificationCleared())
        assertNull(trayNotice())
    }

    @Test fun `caca J1 - a manifest of the notice that really expired is rejected by the verifier and the notice stays`() {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += 31L * 86_400_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> throw UpdateManifestValidityException() }
        UpdateBackgroundCheck.runIfDue(context)
        assertFalse("falha de validade e resposta sem prova: o aviso fica", store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 - manual check that reads a manifest signed BEFORE the notice keeps the notice`() {
        val v35 = watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += 3 * 60_000L
        UpdateRuntime.manifestReader = { ManifestReading(null, 999L) }
        UpdateRuntime.checkForUpdates(context)
        awaitManualCheckKeepsTheOffer(v35)
        Thread.sleep(500L) // a consulta manual decide sobre o aviso depois de marcar a tela (ver o teste do CDN)
        assertFalse("carimbo real mais velho que o do aviso: CDN atrasado, nao retirada", store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 - manual check that reads a manifest signed AFTER the notice takes the notice off`() {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += 3 * 60_000L
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.checkForUpdates(context)
        awaitUpToDate()
        val deadline = System.currentTimeMillis() + 10_000L
        while (!store.isNotificationCleared() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(store.isNotificationCleared())
        assertNull(trayNotice())
    }

    @Test fun `caca J1 - a reading without stamp never takes the notice off even when the notice has one`() {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, ManifestReading.UNKNOWN_ISSUED_AT) }
        UpdateBackgroundCheck.runIfDue(context)
        assertFalse(store.isNotificationCleared())
        assertNotNull(trayNotice())
    }

    @Test fun `caca J1 - the notice and its stamp are written together and a higher version replaces both`() {
        watchdogNotifiesV35From(issuedAt = 1_000L)
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        val v36 = update(installed + 2)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v36, 5_000L) }
        assertTrue(UpdateBackgroundCheck.runIfDue(context))
        assertEquals(v36.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(5_000L, store.readLastNotifiedManifestIssuedAt())
    }

    @Test fun `caca J1 - the real verifier reports the signing stamp of a manifest that offers no update`() {
        val keys = java.security.KeyPairGenerator.getInstance("EC")
            .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val signedConfig = UpdateConfiguration(
            "https://updates.example.test/manifest.json",
            java.util.Base64.getEncoder().encodeToString(keys.public.encoded),
        )
        fun envelope(versionCode: Int): String {
            val payload = org.json.JSONObject().put("packageName", "com.barberflow.app").put("versionCode", versionCode)
                .put("versionName", "0.6.$versionCode").put("issuedAt", 1_000L).put("expiresAt", 2_000L)
                .put("downloadUrl", "https://updates.example.test/download/$versionCode").put("sha256", "a".repeat(64))
                .toString().toByteArray(Charsets.UTF_8)
            val signature = java.security.Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(payload) }.sign()
            return org.json.JSONObject().put("payload", java.util.Base64.getEncoder().encodeToString(payload))
                .put("signature", java.util.Base64.getEncoder().encodeToString(signature)).toString()
        }
        val verifier = UpdateVerifier(signedConfig)
        val same = verifier.verifyReading(envelope(34), "com.barberflow.app", 34, 1_500L)
        assertNull("manifesto da versao instalada nao oferece nada", same.update)
        assertEquals("mas o carimbo do manifesto vem junto", 1_000L, same.issuedAt)
        val newer = verifier.verifyReading(envelope(35), "com.barberflow.app", 34, 1_500L)
        assertEquals(35, newer.update?.versionCode)
        assertEquals(1_000L, newer.issuedAt)
        assertEquals("verify() segue igual", newer.update, verifier.verify(envelope(35), "com.barberflow.app", 34, 1_500L))
    }
}
