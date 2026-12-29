package com.barberflow.app.update

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.BuildConfig
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RoboLigadoService
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.RobotWatchdogReceiver
import com.barberflow.app.messaging.robotLicenseProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/**
 * Checagem em segundo plano (carona no vigia do robô) e notificação de nova versão:
 * uma notificação por versionCode, falhas silenciosas sem quebrar o vigia, janela de 1 h
 * própria respeitando checagem na abertura, toque levando à tela de atualização, limpeza
 * após atualizar e respeito total à permissão POST_NOTIFICATIONS.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateBackgroundCheckTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val store: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(context)

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalWatchdogBackground = RobotWatchdog.background

    private lateinit var keys: KeyPair
    private lateinit var testConfig: UpdateConfiguration
    private var clock = 1_800_000_000_000L
    private var installedVersion = BuildConfig.VERSION_CODE
    private var rebinds = 0
    private val listener =
        "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private fun updateNotification(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms

    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    private fun signedManifest(
        versionCode: Int,
        versionName: String = "0.6.$versionCode",
        issuedAt: Long = clock - 60_000L,
        expiresAt: Long = clock + 30L * 86_400_000L,
        tamperSignature: Boolean = false,
    ): String {
        val payload = JSONObject()
            .put("packageName", BuildConfig.APPLICATION_ID)
            .put("versionCode", versionCode)
            .put("versionName", versionName)
            .put("issuedAt", issuedAt)
            .put("expiresAt", expiresAt)
            .put("downloadUrl", "https://updates.example.test/releases/v$versionCode.apk")
            .put("sha256", "a".repeat(64))
            .toString()
            .toByteArray(Charsets.UTF_8)
        val signatureBytes = if (tamperSignature) {
            ByteArray(70)
        } else {
            Signature.getInstance("SHA256withECDSA").apply {
                initSign(keys.private)
                update(payload)
            }.sign()
        }
        return JSONObject()
            .put("payload", Base64.getEncoder().encodeToString(payload))
            .put("signature", Base64.getEncoder().encodeToString(signatureBytes))
            .toString()
    }

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateBackgroundCheck.alarmBackground = { it.run() }
        UpdateCleanup.updatesDir(context).deleteRecursively()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
            .edit().clear().commit()
        notifications.cancelAll()
        shadowOf(alarmManager).scheduledAlarms.clear()

        keys = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keys.public.encoded),
        )

        clock = 1_800_000_000_000L
        installedVersion = BuildConfig.VERSION_CODE
        rebinds = 0

        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }

        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        AppStartup.listenerRebinder = { rebinds++ }
        MessagingSettings(context).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
        }
        grantListener(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun tearDown() {
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateBackgroundCheck.resetForTest()
        UpdateCleanup.updatesDir(context).deleteRecursively()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        RobotWatchdog.background = originalWatchdogBackground
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        AppDatabase.resetForTest()
    }

    // ---------- notificação: uma vez por versão, sobe para versão maior ----------

    @Test(timeout = 30_000)
    fun `watchdog run with new signed version posts once, does not repeat same version, and notifies again on higher version`() {
        val v1 = installedVersion + 1
        val v2 = installedVersion + 2
        var currentBody = signedManifest(versionCode = v1, versionName = "0.6.0")
        val fetches = AtomicInteger(0)
        var lastConnection: FakeConnection? = null

        UpdateBackgroundCheck.connectionOpener = {
            fetches.incrementAndGet()
            FakeConnection(200, currentBody, currentBody.toByteArray(Charsets.UTF_8).size.toLong()).also {
                lastConnection = it
            }
        }

        // 1ª rodada do vigia: baixa manifesto assinado, verifica e posta a notificação uma vez.
        RobotWatchdog.run(context)
        assertEquals(1, fetches.get())
        assertEquals(1, alarms().size)

        val conn = requireNotNull(lastConnection)
        assertEquals(UpdateBackgroundCheck.CONNECT_TIMEOUT_MS, conn.connectTimeout)
        assertEquals(UpdateBackgroundCheck.READ_TIMEOUT_MS, conn.readTimeout)
        assertTrue(conn.disconnected)

        val posted = requireNotNull(updateNotification())
        assertNotEquals("ID próprio diferente do aviso do robô", RobotAlerts.NOTIFICATION_ID, UpdateNotification.NOTIFICATION_ID)
        assertNotEquals("ID próprio diferente do modo ligado", RoboLigadoService.NOTIFICATION_ID, UpdateNotification.NOTIFICATION_ID)
        assertEquals("versao_nova", posted.channelId)
        assertEquals("Nova versão do Salão em Dia", UpdateNotification.TITLE)
        assertEquals("Nova versão do ${UpdateNotification.APP_NAME}", UpdateNotification.TITLE)
        assertEquals("Toque para atualizar o app. Leva menos de um minuto.", UpdateNotification.TEXT)
        assertEquals(UpdateNotification.TITLE, posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(UpdateNotification.TEXT, posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(UpdateNotification.TEXT, posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PUBLIC, posted.visibility)
        assertTrue("autoCancel obrigatório", posted.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertEquals(R.drawable.ic_stat_robo, posted.icon)
        // Sem dado de cliente na notificação.
        assertNull(posted.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertNull(posted.extras.getCharSequence(Notification.EXTRA_INFO_TEXT))
        assertNull(posted.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        assertFalse(posted.extras.containsKey(Notification.EXTRA_MESSAGES))

        val channel: NotificationChannel = requireNotNull(notifications.getNotificationChannel("versao_nova"))
        assertEquals("Atualizações do app", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertEquals(Notification.VISIBILITY_PUBLIC, channel.lockscreenVisibility)
        assertTrue("versao_nova deve vibrar", channel.shouldVibrate())

        // Também grava o update no cache para o painel já abrir com "Atualizar agora", sem baixar nem instalar sozinho.
        assertEquals(v1, store.readCachedUpdate()?.versionCode)
        assertEquals(v1, store.readLastNotifiedVersionCode())
        assertFalse("nunca baixa APK sozinho", UpdateCleanup.updatesDir(context).exists())
        assertTrue("nunca inicia sessão de instalação sozinho", context.packageManager.packageInstaller.mySessions.isEmpty())

        // 2ª rodada logo depois (dentro de 1 h): nem vai à rede nem repete.
        RobotWatchdog.run(context)
        assertEquals(1, fetches.get())

        // Mesmo depois de 1 h e mesmo se a dona dispensou a notificação da bandeja, a MESMA versão v1 não repete.
        notifications.cancel(UpdateNotification.NOTIFICATION_ID)
        assertNull(updateNotification())
        clock += UpdateBackgroundCheck.INTERVAL_MS
        RobotWatchdog.run(context)
        assertEquals("após 1 h consulta a rede de novo", 2, fetches.get())
        assertNull("mesma versão v1 já foi avisada: não repete", updateNotification())
        assertEquals(v1, store.readLastNotifiedVersionCode())

        // Sai uma versão maior (v2): após mais 1 h volta a notificar.
        currentBody = signedManifest(versionCode = v2, versionName = "0.7.0")
        clock += UpdateBackgroundCheck.INTERVAL_MS
        RobotWatchdog.run(context)
        assertEquals(3, fetches.get())
        assertNotNull("versão mais nova v2 deve notificar novamente", updateNotification())
        assertEquals(v2, store.readLastNotifiedVersionCode())
        assertEquals(v2, store.readCachedUpdate()?.versionCode)
    }

    @Test(timeout = 30_000)
    fun `watchdog run checks updates even when the listener is connected`() {
        MessagingSettings(context).setListenerConnected(true)
        val body = signedManifest(versionCode = installedVersion + 1)
        UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, body, body.length.toLong()) }

        RobotWatchdog.run(context)

        assertEquals("ouvinte conectado nunca chama recover", 0, rebinds)
        assertNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID))
        assertNotNull("com ouvinte conectado a checagem de versão continua rodando", updateNotification())
        assertEquals(1, alarms().size)
    }

    @Test(timeout = 30_000)
    fun `watchdog broadcast receiver ACTION_TICK triggers the background update check`() {
        val body = signedManifest(versionCode = installedVersion + 1)
        UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, body, body.length.toLong()) }

        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))

        assertNotNull(updateNotification())
        assertEquals(1, alarms().size)
        assertEquals(1, rebinds)
    }

    // ---------- caca G1: versao retirada do canal tira o aviso da bandeja ----------

    private fun verified(versionCode: Int) = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.6.$versionCode",
        downloadUrl = "https://updates.example.test/releases/v$versionCode.apk",
        sha256 = "a".repeat(64),
        expiresAt = clock + 30L * 86_400_000L,
    )

    @Test(timeout = 30_000)
    fun `caca G1 - version withdrawn from the channel takes its notice off the tray`() {
        val withdrawn = installedVersion + 1
        var served: VerifiedUpdate? = verified(withdrawn)
        var servedIssuedAt = clock
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(served, servedIssuedAt) }

        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull("o aviso da versao nova saiu", updateNotification())
        assertEquals(withdrawn, store.readLastNotifiedVersionCode())

        // O canal retira a versao (manifesto sem atualizacao, assinado depois): o celular continua na versao antiga.
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        served = null
        servedIssuedAt = clock
        UpdateBackgroundCheck.runIfDue(context)
        assertNull("versao retirada: o aviso nao pode ficar na bandeja convidando a atualizar", updateNotification())
    }

    @Test(timeout = 30_000)
    fun `caca G1 - control - failed fetch does not take the notice off the tray`() {
        val v = installedVersion + 1
        // Aviso COM carimbo, para a falha nao passar so porque o aviso nao tem carimbo. A guarda fetchSucceeded do vigia e conferida
        // aqui pelo cache guardado (a leitura nula da falha ja vira carimbo 0 e nao limparia a bandeja de qualquer jeito).
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(verified(v), clock) }
        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull(updateNotification())
        assertEquals("o aviso guardou o carimbo do manifesto", clock, store.readLastNotifiedManifestIssuedAt())

        // Rede fora: nao se sabe se a versao foi retirada, o aviso fica.
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> throw IOException("sem internet") }
        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull("sem resposta do canal o aviso continua", updateNotification())
        assertEquals("sem resposta do canal a versao guardada continua", v, store.readCachedUpdate()?.versionCode)
    }

    @Test(timeout = 30_000)
    fun `caca G1 - control - version still offered keeps its notice`() {
        val v = installedVersion + 1
        // Aviso COM carimbo e uma leitura POSTERIOR que ainda oferece a versao: o carimbo posterior sozinho limparia o aviso se a
        // checagem tratasse "versao ainda oferecida" como retirada.
        var servedIssuedAt = clock
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(verified(v), servedIssuedAt) }
        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull(updateNotification())

        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        servedIssuedAt = clock
        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull("a versao segue no canal: o aviso fica", updateNotification())
    }

    @Test(timeout = 30_000)
    fun `caca G1 - after the withdrawal a higher version notifies again and a repeated check is harmless`() {
        val withdrawn = installedVersion + 1
        var served: VerifiedUpdate? = verified(withdrawn)
        var servedIssuedAt = clock
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(served, servedIssuedAt) }
        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull(updateNotification())

        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        served = null
        servedIssuedAt = clock
        UpdateBackgroundCheck.runIfDue(context)
        assertNull(updateNotification())
        // Repetir a checagem (nada a limpar) nao lanca nem recria nada.
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        servedIssuedAt = clock
        UpdateBackgroundCheck.runIfDue(context)
        assertNull(updateNotification())

        // Sai uma versao MAIOR: volta a avisar (o carimbo de "ja avisado" continua valendo so ate a versao retirada).
        clock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        servedIssuedAt = clock
        served = verified(withdrawn + 1)
        UpdateBackgroundCheck.runIfDue(context)
        assertNotNull("versao maior que a retirada avisa de novo", updateNotification())
        assertEquals(withdrawn + 1, store.readLastNotifiedVersionCode())
    }

    // ---------- falhas silenciosas sem jamais quebrar o vigia ----------

    @Test(timeout = 30_000)
    fun `network failure, missing config, bad signature, 404, expired manifest and timeout fail silently and keep watchdog working`() {
        val unconfiguredFetches = AtomicInteger(0)
        val cases: List<Pair<String, () -> Unit>> = listOf(
            "falha de rede" to {
                UpdateBackgroundCheck.connectionOpener = { throw IOException("sem internet") }
            },
            "canal não configurado (ex.: Play Store)" to {
                UpdateRuntime.configProvider = { null }
                UpdateBackgroundCheck.connectionOpener = {
                    unconfiguredFetches.incrementAndGet()
                    throw IOException("não deveria abrir rede")
                }
            },
            "assinatura inválida" to {
                val bad = signedManifest(versionCode = installedVersion + 1, tamperSignature = true)
                UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, bad, bad.length.toLong()) }
            },
            "Error da plataforma na rede (AssertionError do HttpsURLConnection)" to {
                UpdateBackgroundCheck.connectionOpener = { throw AssertionError("getsockname failed: EBADF") }
            },
            "canal 404 / repositório ausente" to {
                UpdateBackgroundCheck.connectionOpener = { FakeConnection(404, "Not Found", 9L) }
            },
            "manifesto expirado" to {
                val expired = signedManifest(
                    versionCode = installedVersion + 1,
                    issuedAt = clock - 10_000L,
                    expiresAt = clock,
                )
                UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, expired, expired.length.toLong()) }
            },
            "timeout dentro do orçamento do goAsync" to {
                val block = CountDownLatch(1)
                UpdateBackgroundCheck.fetchTimeoutMs = 100L
                UpdateBackgroundCheck.connectionOpener = {
                    block.await(5, TimeUnit.SECONDS)
                    throw IOException("late")
                }
            },
        )

        for ((label, arrange) in cases) {
            setUp()
            arrange()

            RobotWatchdog.run(context)

            assertNull("$label não pode postar notificação", updateNotification())
            assertEquals("$label não pode impedir o vigia de rearmar o alarme", 1, alarms().size)
            assertEquals("$label não pode impedir AppStartup.recover", 1, rebinds)
            assertFalse("$label não pode colocar erro na tela", UpdateRuntime.state.value is UpdateCheckState.Failed)
            assertEquals("$label não pode gravar versão avisada", 0, store.readLastNotifiedVersionCode())
        }
        assertEquals("canal não configurado nunca abre conexão de rede", 0, unconfiguredFetches.get())
    }

    @Test(timeout = 30_000)
    fun `when robot is not configured watchdog cancels itself and skips background update check`() {
        MessagingSettings(context).clearLocalData()
        val fetches = AtomicInteger(0)
        UpdateBackgroundCheck.connectionOpener = {
            fetches.incrementAndGet()
            val body = signedManifest(versionCode = installedVersion + 1)
            FakeConnection(200, body, body.length.toLong())
        }

        RobotWatchdog.run(context)

        assertEquals(0, fetches.get())
        assertNull(updateNotification())
        assertTrue(alarms().isEmpty())
    }

    // ---------- janela de 1 h própria do vigia + checagem na abertura conta ----------

    @Test(timeout = 30_000)
    fun `one hour interval uses its own timestamp, counts check on open, and recovers if clock moves backwards`() = runBlocking {
        val fetches = AtomicInteger(0)
        val body = signedManifest(versionCode = installedVersion) // versão atual -> sem notificação, só mede frequência
        UpdateBackgroundCheck.connectionOpener = {
            fetches.incrementAndGet()
            FakeConnection(200, body, body.length.toLong())
        }

        // 1) Checagem em segundo plano respeita 1 h e não mexe no carimbo da abertura.
        val t0 = clock
        RobotWatchdog.run(context)
        assertEquals(1, fetches.get())
        assertEquals(t0, store.readLastBackgroundCheckMs())
        assertEquals("não reutiliza o carimbo de 1 h da abertura", 0L, store.readLastCheckMs())

        clock = t0 + UpdateBackgroundCheck.INTERVAL_MS - 1L
        RobotWatchdog.run(context)
        assertEquals("antes de 1 h não consulta de novo", 1, fetches.get())

        clock = t0 + UpdateBackgroundCheck.INTERVAL_MS
        RobotWatchdog.run(context)
        assertEquals("exatamente 1 h depois consulta de novo", 2, fetches.get())
        assertEquals(clock, store.readLastBackgroundCheckMs())
        assertEquals(0L, store.readLastCheckMs())

        // 2) Uma checagem ao abrir o app também conta como "checado" para a janela de 1 h do vigia.
        setUp()
        val openFetches = AtomicInteger(0)
        val bgFetches = AtomicInteger(0)
        UpdateRuntime.manifestFetcher = {
            openFetches.incrementAndGet()
            null
        }
        // setUp() gera chave nova: o manifesto tem de ser assinado de novo, senão a consulta do vigia FALHA
        // (assinatura inválida) e só a falha seria contada — exatamente o que a abertura não pode aproveitar.
        val freshBody = signedManifest(versionCode = installedVersion)
        UpdateBackgroundCheck.connectionOpener = {
            bgFetches.incrementAndGet()
            FakeConnection(200, freshBody, freshBody.length.toLong())
        }

        val t1 = clock
        UpdateRuntime.runStartupTasks(context)
        assertEquals(1, openFetches.get())
        assertEquals(t1, store.readLastCheckMs())
        assertEquals(0L, store.readLastBackgroundCheckMs())

        clock = t1 + 10L * 60_000L
        RobotWatchdog.run(context)
        assertEquals("10 min depois da abertura não consulta no vigia", 0, bgFetches.get())

        clock = t1 + UpdateBackgroundCheck.INTERVAL_MS - 1L
        RobotWatchdog.run(context)
        assertEquals("1 ms antes de completar o intervalo do vigia ainda não consulta", 0, bgFetches.get())

        val t2 = t1 + UpdateBackgroundCheck.INTERVAL_MS
        clock = t2
        RobotWatchdog.run(context)
        assertEquals("após o intervalo da abertura o vigia consulta", 1, bgFetches.get())
        assertEquals("carimbo da abertura segue intacto", t1, store.readLastCheckMs())
        assertEquals(t2, store.readLastBackgroundCheckMs())

        // A abertura também conta a consulta que o vigia acabou de fazer (t2): 10 min depois dela não consulta de novo.
        clock = t2 + 10L * 60_000L
        UpdateRuntime.runStartupTasks(context)
        assertEquals("o vigia consultou há 10 min: abrir o app não repete a rede", 1, openFetches.get())

        // Nova abertura 1 h depois da consulta mais recente (a do vigia) segue seu ciclo sem tocar o carimbo do vigia.
        val t3 = t2 + UpdateAutoChecker.INTERVAL_MS
        clock = t3
        UpdateRuntime.runStartupTasks(context)
        assertEquals(2, openFetches.get())
        assertEquals(t3, store.readLastCheckMs())
        assertEquals("carimbo do vigia segue intacto após a abertura", t2, store.readLastBackgroundCheckMs())

        // Mesmo depois de vencer o carimbo próprio do vigia (t2), a abertura recente (t3) faz o vigia pular.
        clock = maxOf(t3 + 10L * 60_000L, t2 + UpdateBackgroundCheck.INTERVAL_MS)
        RobotWatchdog.run(context)
        assertEquals("abertura recente faz o vigia pular mesmo após vencer o próprio carimbo", 1, bgFetches.get())

        // 3) Relógio voltando para trás não trava permanentemente nem vira tempestade a cada 10 min.
        store.writeLastBackgroundCheckMs(clock + 24L * 60L * 60_000L)
        store.writeLastCheckMs(clock + 24L * 60L * 60_000L)
        RobotWatchdog.run(context)
        assertEquals("relógio atrasado permite rodar uma vez", 2, bgFetches.get())
        assertEquals(clock, store.readLastBackgroundCheckMs())

        clock += 10L * 60_000L
        RobotWatchdog.run(context)
        assertEquals("10 min depois não repete mesmo com last_auto_check_ms ainda no futuro", 2, bgFetches.get())
    }

    // ---------- toque abre MainActivity direto na tela de Atualizações ----------

    @Test(timeout = 30_000)
    fun `tapping notification carries MainActivity intent to update screen with FLAG_IMMUTABLE and autoCancel`() {
        val body = signedManifest(versionCode = installedVersion + 1)
        UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, body, body.length.toLong()) }

        RobotWatchdog.run(context)

        val posted = requireNotNull(updateNotification())
        assertTrue(posted.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val pending: PendingIntent = requireNotNull(posted.contentIntent)
        val shadow = shadowOf(pending)
        assertTrue(shadow.isActivityIntent)
        assertEquals(MainActivity::class.java.name, shadow.savedIntent.component!!.className)
        assertTrue("Intent deve pedir abertura da tela de atualização", MainActivity.wantsOpenUpdates(shadow.savedIntent))
        assertTrue("FLAG_IMMUTABLE obrigatório", shadow.flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }

    // ---------- limpeza quando instalada >= avisada ----------

    @Test(timeout = 30_000)
    fun `notification is cleared once installed version reaches or exceeds notified version on watchdog, app open and package replaced`() =
        runBlocking {
            val base = installedVersion
            val fetches = AtomicInteger(0)
            var advertised = base + 1
            UpdateBackgroundCheck.connectionOpener = {
                fetches.incrementAndGet()
                val body = signedManifest(versionCode = advertised)
                FakeConnection(200, body, body.length.toLong())
            }

            // A) Limpa no vigia, mesmo DENTRO da janela de 1 h (sem precisar ir à rede).
            RobotWatchdog.run(context)
            assertNotNull(updateNotification())
            assertEquals(1, fetches.get())

            // Ainda na versão antiga: não limpa.
            clock += 10L * 60_000L
            RobotWatchdog.run(context)
            assertNotNull("enquanto instalada < avisada o aviso fica", updateNotification())
            UpdateRuntime.ensureStartupCleanup(context)
            assertNotNull("abrir na versão antiga também mantém o aviso", updateNotification())

            // Atualizou para versão igual à avisada: próxima rodada do vigia (ainda < 1 h) já limpa!
            installedVersion = advertised
            clock += 10L * 60_000L
            RobotWatchdog.run(context)
            assertNull("instalada == avisada deve limpar no vigia", updateNotification())
            assertEquals("limpeza não depende de nova chamada de rede", 1, fetches.get())

            // B) Limpa ao abrir o app (instalada > avisada).
            advertised = base + 3
            installedVersion = base
            clock += UpdateBackgroundCheck.INTERVAL_MS
            RobotWatchdog.run(context)
            assertNotNull(updateNotification())

            installedVersion = base + 4
            UpdateRuntime.manifestFetcher = { null }
            UpdateRuntime.runStartupTasks(context)
            assertNull("instalada > avisada deve limpar ao abrir o app", updateNotification())

            // C) Limpa logo após ACTION_MY_PACKAGE_REPLACED.
            advertised = base + 5
            installedVersion = base
            clock += UpdateBackgroundCheck.INTERVAL_MS
            RobotWatchdog.run(context)
            assertNotNull(updateNotification())

            installedVersion = base + 5
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertNull("ACTION_MY_PACKAGE_REPLACED com nova versão instalada limpa na hora", updateNotification())
        }

    // ---------- permissão POST_NOTIFICATIONS, notificações desligadas e SecurityException ----------

    @Test(timeout = 30_000)
    fun `without POST_NOTIFICATIONS, notifications disabled, or on SecurityException nothing is posted and nothing breaks`() {
        val v1 = installedVersion + 1
        val body = signedManifest(versionCode = v1)
        UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, body, body.length.toLong()) }

        // 1) Sem POST_NOTIFICATIONS no Android 13+.
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(UpdateNotification.canPost(context))
        RobotWatchdog.run(context)
        assertNull(updateNotification())
        assertEquals("não queima a versão enquanto sem permissão", 0, store.readLastNotifiedVersionCode())
        assertEquals(1, alarms().size)
        assertEquals(1, rebinds)

        // 2) Com permissão, mas notificações do app desligadas nas configurações do celular.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(false)
        assertFalse(UpdateNotification.canPost(context))
        clock += UpdateBackgroundCheck.INTERVAL_MS
        RobotWatchdog.run(context)
        assertNull(updateNotification())
        assertEquals(0, store.readLastNotifiedVersionCode())

        // 3) SecurityException vinda do sistema ao postar.
        shadowOf(notifications).setNotificationsEnabled(true)
        var notifyAttempts = 0
        UpdateBackgroundCheck.notificationNotifier = { _, _ ->
            notifyAttempts++
            throw SecurityException("sem permissão")
        }
        clock += UpdateBackgroundCheck.INTERVAL_MS
        RobotWatchdog.run(context)
        assertEquals(1, notifyAttempts)
        assertNull(updateNotification())
        assertEquals("SecurityException não deixa versão marcada como avisada", 0, store.readLastNotifiedVersionCode())

        // 4) Com tudo liberado depois, a próxima rodada entrega normalmente.
        UpdateBackgroundCheck.notificationNotifier = null
        clock += UpdateBackgroundCheck.INTERVAL_MS
        RobotWatchdog.run(context)
        assertNotNull(updateNotification())
        assertEquals(v1, store.readLastNotifiedVersionCode())
    }

    @Test(timeout = 30_000)
    @Config(sdk = [28])
    fun `before Android 13 update notification posts without runtime POST_NOTIFICATIONS permission`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val body = signedManifest(versionCode = installedVersion + 1)
        UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, body, body.length.toLong()) }

        assertTrue(UpdateNotification.canPost(context))
        RobotWatchdog.run(context)
        assertNotNull(updateNotification())
    }

    // ---------- janela de 1 h: abertura do app, vigia e "Procurar atualização" não repetem a rede ----------

    @Test(timeout = 30_000)
    fun `opening the app a minute after the watchdog already checked does not fetch again`() = runBlocking {
        val body = signedManifest(versionCode = installedVersion)
        val backgroundFetches = AtomicInteger(0)
        val openFetches = AtomicInteger(0)
        UpdateBackgroundCheck.connectionOpener = {
            backgroundFetches.incrementAndGet()
            FakeConnection(200, body, body.length.toLong())
        }
        UpdateRuntime.manifestFetcher = {
            openFetches.incrementAndGet()
            null
        }
        val t0 = clock

        RobotWatchdog.run(context)
        assertEquals(1, backgroundFetches.get())

        clock = t0 + 60_000L
        UpdateRuntime.runStartupTasks(context)
        assertEquals("o vigia acabou de consultar: abrir o app não repete a rede", 0, openFetches.get())

        clock = t0 + UpdateAutoChecker.INTERVAL_MS
        UpdateRuntime.runStartupTasks(context)
        assertEquals("passada 1 h, a abertura consulta", 1, openFetches.get())
        assertEquals(clock, store.readLastCheckMs())
    }

    @Test(timeout = 30_000)
    fun `a failed watchdog check does not stop the app from checking when it opens`() = runBlocking {
        val backgroundFetches = AtomicInteger(0)
        val openFetches = AtomicInteger(0)
        UpdateBackgroundCheck.connectionOpener = {
            backgroundFetches.incrementAndGet()
            throw IOException("sem internet")
        }
        UpdateRuntime.manifestFetcher = {
            openFetches.incrementAndGet()
            null
        }
        val t0 = clock

        RobotWatchdog.run(context)
        assertEquals(1, backgroundFetches.get())
        assertEquals("falha não pode queimar o carimbo de sucesso de 1 h do vigia", 0L, store.readLastBackgroundCheckMs())
        assertEquals("falha grava o carimbo curto de falha do vigia", t0, store.readLastBackgroundFailureMs())
        assertEquals("falha não grava carimbo de sucesso do vigia", 0L, store.readLastBackgroundSuccessMs())

        clock = t0 + 5L * 60_000L
        RobotWatchdog.run(context)
        assertEquals("5 min depois da falha o vigia ainda aguarda os 15 min", 1, backgroundFetches.get())

        UpdateRuntime.runStartupTasks(context)
        assertEquals("vigia falhou em t0: abrir o app 5 min depois deve consultar", 1, openFetches.get())
        assertEquals(clock, store.readLastCheckMs())
    }

    @Test(timeout = 30_000)
    fun `a watchdog stamp in the future because the clock went back never blocks the app opening`() = runBlocking {
        val openFetches = AtomicInteger(0)
        UpdateRuntime.manifestFetcher = {
            openFetches.incrementAndGet()
            null
        }
        store.writeLastBackgroundCheckMs(clock + 24L * 60L * 60_000L)
        store.writeLastBackgroundSuccessMs(clock + 24L * 60L * 60_000L)

        UpdateRuntime.runStartupTasks(context)

        assertEquals(1, openFetches.get())
    }

    @Test(timeout = 30_000)
    fun `a manual check counts as checked for the app opening and for the watchdog`() = runBlocking {
        val manualFetches = AtomicInteger(0)
        val backgroundFetches = AtomicInteger(0)
        val body = signedManifest(versionCode = installedVersion)
        UpdateRuntime.manifestFetcher = {
            manualFetches.incrementAndGet()
            null
        }
        UpdateBackgroundCheck.connectionOpener = {
            backgroundFetches.incrementAndGet()
            FakeConnection(200, body, body.length.toLong())
        }
        val t0 = clock

        UpdateRuntime.checkForUpdates(context)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (UpdateRuntime.state.value !is UpdateCheckState.UpToDate && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertEquals(1, manualFetches.get())
        assertEquals("a checagem manual grava o carimbo da abertura", t0, store.readLastCheckMs())

        clock = t0 + 60_000L
        UpdateRuntime.runStartupTasks(context)
        RobotWatchdog.run(context)
        assertEquals("a abertura não repete a consulta que a dona acabou de pedir", 1, manualFetches.get())
        assertEquals("o vigia também não", 0, backgroundFetches.get())
    }

    @Test(timeout = 30_000)
    fun `a failed manual check does not count as checked`() = runBlocking {
        UpdateRuntime.manifestFetcher = { throw IOException("sem rede") }

        UpdateRuntime.checkForUpdates(context)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (UpdateRuntime.state.value !is UpdateCheckState.Failed && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(UpdateRuntime.state.value is UpdateCheckState.Failed)

        assertEquals("falhou: a próxima abertura ainda pode tentar", 0L, store.readLastCheckMs())
    }

    // ---------- L1: alarme inexato próprio de atualização (independe de robô/ativação) ----------

    @Test(timeout = 30_000)
    fun `L1 independent update alarm arms on boot and package replaced and notifies even with robot off and unlicensed`() {
        MessagingSettings(context).clearLocalData()
        robotLicenseProvider = { false }
        val v1 = installedVersion + 1
        val body = signedManifest(versionCode = v1, versionName = "0.7.1")
        val fetches = AtomicInteger(0)
        UpdateBackgroundCheck.connectionOpener = {
            fetches.incrementAndGet()
            FakeConnection(200, body, body.length.toLong())
        }

        // Manifest declara UpdateCheckReceiver (privado) para BOOT_COMPLETED e MY_PACKAGE_REPLACED.
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val found = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue("$action sem UpdateCheckReceiver no manifest", found.any { it.activityInfo.name == UpdateCheckReceiver::class.java.name })
        }

        // Boot e atualização do pacote armam o alarme inexato próprio mesmo sem robô e sem licença.
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            UpdateBackgroundCheck.cancelAlarm(context)
            shadowOf(alarmManager).scheduledAlarms.clear()
            UpdateCheckReceiver().onReceive(context, Intent(action))
            assertEquals("$action deve armar o alarme de atualização", 1, alarms().size)
            val alarm = alarms().single()
            assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
            assertTrue(
                "intervalo deve ficar entre 3 h e 6 h; veio ${alarm.interval}",
                alarm.interval in (3L * 3_600_000L)..(6L * 3_600_000L),
            )
            val shadow = shadowOf(alarm.operation)
            assertTrue(shadow.isBroadcastIntent)
            assertEquals(UpdateCheckReceiver::class.java.name, shadow.savedIntent.component!!.className)
            assertEquals(UpdateBackgroundCheck.ACTION_CHECK, shadow.savedIntent.action)
            assertTrue("FLAG_IMMUTABLE obrigatório", shadow.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        }

        // Disparo do alarme próprio checa e notifica mesmo com robô desligado e sem licença.
        UpdateCheckReceiver().onReceive(context, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        assertEquals(1, fetches.get())
        assertNotNull("mesmo com robô desligado e sem ativação, o aviso de nova versão chega", updateNotification())
        assertEquals(v1, store.readLastNotifiedVersionCode())

        // Se o vigia do robô também rodar dentro da mesma hora, o filtro de 1 h evita tráfego duplicado.
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        robotLicenseProvider = { true }
        RobotWatchdog.run(context)
        assertEquals("filtro de 1 h evita tráfego duplicado entre alarme próprio e vigia", 1, fetches.get())
    }

    @Test(timeout = 30_000)
    fun `L1 ensureAlarmArmed arms once when configured and does nothing when update channel is not configured`() {
        UpdateRuntime.configProvider = { null }
        UpdateBackgroundCheck.ensureAlarmArmed(context)
        assertTrue("canal não configurado não agenda alarme", alarms().isEmpty())

        UpdateRuntime.configProvider = { testConfig }
        UpdateBackgroundCheck.ensureAlarmArmed(context)
        assertEquals(1, alarms().size)
        val firstTrigger = alarms().single().triggerAtTime
        UpdateBackgroundCheck.ensureAlarmArmed(context)
        assertEquals("reabrir não duplica nem empurra o alarme", 1, alarms().size)
        assertEquals(firstTrigger, alarms().single().triggerAtTime)
    }

    // ---------- L3: falha passageira tenta de novo em 15 min (não queima 1 h) ----------

    @Test(timeout = 30_000)
    fun `L3 failed background and startup checks allow retry after 15 minutes and only success holds for 1 hour`() =
        runBlocking {
            val v1 = installedVersion + 1
            val body = signedManifest(versionCode = v1, versionName = "0.7.2")
            var failBg = true
            val bgFetches = AtomicInteger(0)
            UpdateBackgroundCheck.connectionOpener = {
                bgFetches.incrementAndGet()
                if (failBg) throw IOException("falha rápida de rede")
                FakeConnection(200, body, body.length.toLong())
            }

            val t0 = clock
            assertFalse(UpdateBackgroundCheck.runIfDue(context))
            assertEquals(1, bgFetches.get())
            assertEquals(0L, store.readLastBackgroundCheckMs())
            assertEquals(t0, store.readLastBackgroundFailureMs())

            // 14 min depois da falha: ainda não repete.
            clock = t0 + UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS - 1L
            assertFalse(UpdateBackgroundCheck.runIfDue(context))
            assertEquals(1, bgFetches.get())

            // 15 min depois da falha: tenta de novo e notifica.
            failBg = false
            clock = t0 + UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS
            assertTrue(UpdateBackgroundCheck.runIfDue(context))
            assertEquals(2, bgFetches.get())
            assertNotNull(updateNotification())
            assertEquals(clock, store.readLastBackgroundCheckMs())
            assertEquals(0L, store.readLastBackgroundFailureMs())

            // Depois do sucesso, respeita a janela cheia de 1 h.
            clock += 30L * 60_000L
            assertFalse(UpdateBackgroundCheck.runIfDue(context))
            assertEquals(2, bgFetches.get())

            // Mesmo comportamento na checagem de abertura (startup).
            setUp()
            val expected = VerifiedUpdate(
                versionCode = v1,
                versionName = "0.7.2",
                downloadUrl = "https://updates.example.test/v$v1.apk",
                sha256 = "a".repeat(64),
                expiresAt = clock + 30L * 86_400_000L,
            )
            var failOpen = true
            val openFetches = AtomicInteger(0)
            UpdateRuntime.manifestFetcher = {
                openFetches.incrementAndGet()
                if (failOpen) throw IOException("oscilação")
                expected
            }

            val t1 = clock
            UpdateRuntime.runStartupTasks(context)
            assertEquals(1, openFetches.get())
            assertEquals(0L, store.readLastCheckMs())
            assertEquals(t1, store.readLastFailureMs())

            clock = t1 + UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS - 1L
            UpdateRuntime.runStartupTasks(context)
            assertEquals(1, openFetches.get())

            failOpen = false
            clock = t1 + UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS
            UpdateRuntime.runStartupTasks(context)
            assertEquals(2, openFetches.get())
            assertEquals(expected, UpdateRuntime.availableBannerUpdate.value)
            assertEquals(clock, store.readLastCheckMs())
            assertEquals(0L, store.readLastFailureMs())
        }

    // ---------- Lote 0.5.73-E: janela de 1 h, saturação do executor, Play receiver e rollback ----------

    @Test(timeout = 30_000)
    fun `rejected background offer by isStaleAgainstKnownOffers does not spend the 1 hour window`() {
        val v7 = verified(installedVersion + 2)
        val v6 = verified(installedVersion + 1)
        val v8 = verified(installedVersion + 3)
        store.writeCachedUpdate(v7, 3_000L)

        // Costura antiga sem carimbo (0) passa em admitReading(0), mas isStaleAgainstKnownOffers recusa v6 contra v7 (3_000L).
        UpdateBackgroundCheck.manifestFetcher = { _, _, _ -> v6 }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertEquals("não grava last_background_success_ms quando recusada", 0L, store.readLastBackgroundSuccessMs())
        assertEquals("não grava last_background_check_ms quando recusada", 0L, store.readLastBackgroundCheckMs())
        assertEquals(v7, store.readCachedUpdate())
        assertNull(updateNotification())

        // Logo em seguida (sem esperar 1 h), uma leitura válida da v8 é aceita e só então grava os carimbos de sucesso.
        UpdateBackgroundCheck.manifestFetcher = null
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v8, 5_000L) }
        assertTrue(UpdateBackgroundCheck.runIfDue(context))
        assertEquals(clock, store.readLastBackgroundSuccessMs())
        assertEquals(clock, store.readLastBackgroundCheckMs())
        assertEquals(v8, store.readCachedUpdate())
        assertNotNull(updateNotification())
    }

    @Test(timeout = 30_000)
    fun `saturated networkExecutor fails fast with busy diagnostic without hanging watchdog and recovers after release`() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(2)
        UpdateBackgroundCheck.fetchTimeoutMs = 500L
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            entered.countDown()
            val holdDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            try {
                // Simula uma chamada bloqueante de DNS que ignora Thread.interrupt() disparado por future.cancel(true).
                while (release.count > 0L) {
                    val remaining = holdDeadline - System.nanoTime()
                    if (remaining <= 0L) break
                    try {
                        release.await(remaining, TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        // Continua presa até release.countDown() para exercitar a saturação real do executor.
                    }
                }
            } finally {
                Thread.interrupted()
                exited.countDown()
            }
            ManifestReading(null, clock)
        }
        try {
            // Duas chamadas em momentos distintos prendem as 2 threads do executor e estouram timeout rápido.
            assertFalse(UpdateBackgroundCheck.runIfDue(context))
            clock += UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS
            assertFalse(UpdateBackgroundCheck.runIfDue(context))
            assertTrue("as 2 threads do executor devem estar ocupadas", entered.await(5, TimeUnit.SECONDS))

            // A 3ª chamada recebe RejectedExecutionException imediata, grava diagnóstico "busy" e não trava.
            clock += UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS
            val startNanos = System.nanoTime()
            assertFalse(UpdateBackgroundCheck.runIfDue(context))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("saturação deve falhar rápido (levou ${elapsedMs}ms)", elapsedMs < 1_000L)
            assertEquals("busy", store.readLastBackgroundDiagnostic())
            assertEquals(0L, store.readLastBackgroundSuccessMs())
            assertEquals(0L, store.readLastBackgroundCheckMs())

            // Depois que as threads presas retornam, a consulta volta a funcionar normalmente.
            release.countDown()
            assertTrue("as 2 threads devem sair após liberar a latch", exited.await(5, TimeUnit.SECONDS))
            UpdateBackgroundCheck.fetchTimeoutMs = UpdateBackgroundCheck.HARD_TIMEOUT_MS
            UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, clock) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var recovered = false
            while (System.nanoTime() < deadline) {
                clock += UpdateAutoChecker.FAILURE_RETRY_INTERVAL_MS
                UpdateBackgroundCheck.runIfDue(context)
                if (store.readLastBackgroundDiagnostic() == "up_to_date") {
                    recovered = true
                    break
                }
                Thread.sleep(20)
            }
            assertTrue("executor deve se recuperar após liberar as threads", recovered)
        } finally {
            release.countDown()
            exited.await(5, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 30_000)
    fun `play receiver clears inherited updater on package replaced and boot completed`() {
        val v1 = installedVersion + 1
        val body = signedManifest(versionCode = v1)
        UpdateBackgroundCheck.connectionOpener = { FakeConnection(200, body, body.length.toLong()) }

        // Simula o estado herdado de um APK anterior com atualizador próprio.
        UpdateBackgroundCheck.armAlarm(context)
        store.writePendingPermissionReturn(v1, clock)
        assertTrue(UpdateNotification(context).notifyIfNew(verified(v1), installedVersion, clock))
        assertEquals(1, alarms().size)
        assertNotNull(store.readPendingPermissionReturn())
        assertNotNull(updateNotification())

        // No build Play, ACTION_CHECK não faz limpeza nem busca rede.
        UpdateRuntime.selfUpdateEnabled = { false }
        UpdateCheckReceiver().onReceive(context, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        assertEquals(1, alarms().size)
        assertNotNull(updateNotification())

        // ACTION_MY_PACKAGE_REPLACED limpa alarme, pendência de permissão e aviso herdado.
        UpdateCheckReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertTrue("alarme herdado cancelado", alarms().isEmpty())
        assertNull("pendência de permissão limpa", store.readPendingPermissionReturn())
        assertNull("aviso herdado removido da bandeja", updateNotification())
        assertTrue(store.isNotificationCleared())

        // Repete o cenário para ACTION_BOOT_COMPLETED.
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateBackgroundCheck.armAlarm(context)
        store.writePendingPermissionReturn(v1, clock)
        assertTrue(UpdateNotification(context).notifyIfNew(verified(v1 + 1), installedVersion, clock))
        assertEquals(1, alarms().size)
        assertNotNull(updateNotification())

        UpdateRuntime.selfUpdateEnabled = { false }
        UpdateCheckReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue("alarme herdado cancelado no boot", alarms().isEmpty())
        assertNull("pendência de permissão limpa no boot", store.readPendingPermissionReturn())
        assertNull("aviso herdado removido no boot", updateNotification())
        assertTrue(store.isNotificationCleared())
    }

    @Test(timeout = 30_000)
    fun `channel rollback v7 to v6 with newer or equal stamp updates notified mark and reemits notification`() {
        val v5 = installedVersion
        val v6 = verified(v5 + 1)
        val v7 = verified(v5 + 2)

        // Canal anuncia v7 (3_000L).
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 3_000L) }
        assertTrue(UpdateBackgroundCheck.runIfDue(context))
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertNotNull(updateNotification())

        // CDN atrasado (v6 com carimbo 2_999L < 3_000L) chamado direto em notifyIfNew não rebaixa nem reemite.
        notifications.cancel(UpdateNotification.NOTIFICATION_ID)
        assertFalse(UpdateNotification(context).notifyIfNew(v6, v5, 2_999L))
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertNull(updateNotification())
        assertFalse(UpdateNotification(context).notifyIfNew(v6, v5, ManifestReading.UNKNOWN_ISSUED_AT))
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())

        // Rollback legítimo do canal para v6 (4_000L >= 3_000L): reemite e rebaixa a marca para v6.
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v6, 4_000L) }
        assertTrue("rollback legítimo v7 -> v6 deve reemitir notificação", UpdateBackgroundCheck.runIfDue(context))
        assertEquals(v6.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(4_000L, store.readLastNotifiedManifestIssuedAt())
        assertNotNull(updateNotification())

        // Na rodada seguinte com a mesma v6 (5_000L) não repete.
        notifications.cancel(UpdateNotification.NOTIFICATION_ID)
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v6, 5_000L) }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertNull(updateNotification())
        assertEquals(v6.versionCode, store.readLastNotifiedVersionCode())

        // Quando a v7 voltar corrigida (6_000L), avisa de novo (7 > 6).
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 6_000L) }
        assertTrue("nova v7 após rollback para v6 deve notificar", UpdateBackgroundCheck.runIfDue(context))
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(6_000L, store.readLastNotifiedManifestIssuedAt())
        assertNotNull(updateNotification())
    }

    @Test(timeout = 30_000)
    fun `withdrawn version republished with newer stamp notifies again and rejects stale or equal stamps`() {
        val v5 = installedVersion
        val v6 = verified(v5 + 1)
        val v7 = verified(v5 + 2)

        // Canal anuncia v7 (1_000L).
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 1_000L) }
        assertTrue(UpdateBackgroundCheck.runIfDue(context))
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(1_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        assertNotNull(updateNotification())

        // Canal retira v7 (2_000L): bandeja limpa, marca marcada como retirada, fallback K4g preservado.
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 2_000L) }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertNull(updateNotification())
        assertTrue(store.isNotificationCleared())
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(1_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())

        // Chamadas diretas sem carimbo, iguais ao aviso, anteriores ou iguais à retirada (e rollback velho) não reemitem.
        for (stamp in listOf(ManifestReading.UNKNOWN_ISSUED_AT, 1_000L, 1_500L, 2_000L)) {
            assertFalse("carimbo $stamp não pode reemitir v7 retirada", UpdateNotification(context).notifyIfNew(v7, v5, stamp))
        }
        assertFalse("rollback v6 com carimbo anterior à retirada não reemite", UpdateNotification(context).notifyIfNew(v6, v5, 1_500L))
        assertNull(updateNotification())
        assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())

        // Republicação legítima da mesma v7 (3_000L > 2_000L): avisa de novo e limpa o carimbo de retirada.
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 3_000L) }
        assertTrue("v7 republicada com carimbo mais novo deve notificar de novo", UpdateBackgroundCheck.runIfDue(context))
        assertNotNull(updateNotification())
        assertFalse(store.isNotificationCleared())
        assertEquals(v7.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())

        // Sem nova retirada, dispensar e rever a mesma v7 (4_000L) não repete.
        notifications.cancel(UpdateNotification.NOTIFICATION_ID)
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 4_000L) }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertNull(updateNotification())

        // Segunda retirada (5_000L): falha de entrega em 6_000L não queima a republicação; nova tentativa entrega.
        clock += UpdateBackgroundCheck.INTERVAL_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 5_000L) }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertEquals(5_000L, store.readLastNotifiedWithdrawnIssuedAt())
        assertFalse(
            UpdateNotification(context, notifier = { _, _ -> throw SecurityException("bloqueado") })
                .notifyIfNew(v7, v5, 6_000L),
        )
        assertEquals(5_000L, store.readLastNotifiedWithdrawnIssuedAt())
        assertTrue(UpdateNotification(context).notifyIfNew(v7, v5, 6_000L))
        assertEquals(6_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())

        // Rollback legítimo para v6 após retirada da v7 (7_000L -> 8_000L) também notifica.
        assertTrue(UpdateNotification(context).clearIfWithdrawn(v5, 7_000L))
        assertTrue(UpdateNotification(context).notifyIfNew(v6, v5, 8_000L))
        assertEquals(v6.versionCode, store.readLastNotifiedVersionCode())
        assertEquals(8_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `ACTION_MY_PACKAGE_REPLACED cleans old apks and part files while preserving newer apk`() {
        val dir = UpdateCleanup.updatesDir(context).apply { mkdirs() }
        val olderApk = File(dir, "${installedVersion - 1}.apk").apply { writeBytes(byteArrayOf(1)) }
        val currentApk = File(dir, "${installedVersion}.apk").apply { writeBytes(byteArrayOf(2)) }
        val partFile = File(dir, "${installedVersion + 1}.apk.part").apply { writeBytes(byteArrayOf(3)) }
        val newerApk = File(dir, "${installedVersion + 1}.apk").apply { writeBytes(byteArrayOf(4)) }

        UpdateCheckReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertFalse("APK mais antigo deve ser removido", olderApk.exists())
        assertFalse("APK da versão instalada deve ser removido", currentApk.exists())
        assertFalse("arquivo .part deve ser removido", partFile.exists())
        assertTrue("APK de versão mais nova deve ser preservado", newerApk.exists())
        assertEquals(1, alarms().size)
    }

    @Test(timeout = 30_000)
    fun `notifyIfNew rejects stale manifest stamp below persisted watermark under lock`() {
        val v1 = verified(installedVersion + 1)
        assertTrue(store.admitManifestIssuedAt(3_000L))

        assertFalse(
            "carimbo menor que a marca d'água não pode postar aviso",
            UpdateNotification(context).notifyIfNew(v1, installedVersion, manifestIssuedAt = 2_000L),
        )
        assertNull(updateNotification())
        assertEquals(0, store.readLastNotifiedVersionCode())

        assertTrue(
            "carimbo igual à marca d'água pode postar aviso",
            UpdateNotification(context).notifyIfNew(v1, installedVersion, manifestIssuedAt = 3_000L),
        )
        assertNotNull(updateNotification())
        assertEquals(v1.versionCode, store.readLastNotifiedVersionCode())
    }

    @Test(timeout = 30_000)
    fun `notifyIfNew with requireActiveOffer rejects withdrawn or replaced offer and waits for scopeLock`() {
        val v7 = verified(installedVersion + 1)
        val v8 = verified(installedVersion + 2)

        // 1) Cache vazio (oferta retirada): requireActiveOffer bloqueia notificação.
        assertFalse(
            UpdateNotification(context).notifyIfNew(v7, installedVersion, 2_000L, requireActiveOffer = true),
        )
        assertNull(updateNotification())

        // 2) Cache substituído por v8: requireActiveOffer bloqueia aviso obsoleto da v7.
        store.writeCachedUpdate(v8, 3_000L)
        assertFalse(
            UpdateNotification(context).notifyIfNew(v7, installedVersion, 3_000L, requireActiveOffer = true),
        )
        assertNull(updateNotification())

        // 3) Retirada segurando scopeLock: notifyIfNew bloqueia até a retirada soltar a trava e então não posta.
        store.writeCachedUpdate(v7, 4_000L)
        var notifyResult = true
        var notifyThread: Thread? = null
        UpdateRuntime.withScopeLockForTest {
            notifyThread = Thread {
                notifyResult = UpdateNotification(context).notifyIfNew(
                    v7,
                    installedVersion,
                    4_000L,
                    requireActiveOffer = true,
                )
            }.also { it.start() }
            val deadline = System.currentTimeMillis() + 5_000L
            while (notifyThread!!.state != Thread.State.BLOCKED && notifyThread!!.isAlive && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals("notifyIfNew deve esperar scopeLock", Thread.State.BLOCKED, notifyThread!!.state)
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(context, readingIssuedAt = 5_000L))
        }
        notifyThread!!.join(5_000L)
        assertFalse("após retirada sob scopeLock não pode postar aviso", notifyResult)
        assertNull(updateNotification())
        assertEquals(0, store.readLastNotifiedVersionCode())
    }

    @Test(timeout = 30_000)
    fun `runIfDue does not post notification or overwrite up_to_date diagnostic when withdrawal wins before notifyIfNew`() {
        val v7 = verified(installedVersion + 1)

        // Cenário A: retirada acontece antes de admitReading/publishBackgroundUpdate aceitar v7.
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(context, readingIssuedAt = 5_000L))
            store.writeLastBackgroundDiagnostic("up_to_date")
            ManifestReading(v7, 2_000L)
        }
        assertFalse(UpdateBackgroundCheck.runIfDue(context))
        assertNull(updateNotification())
        assertEquals("stale_manifest", store.readLastBackgroundDiagnostic())
        assertEquals(0, store.readLastNotifiedVersionCode())

        // Cenário B: retirada concorre durante a entrega da notificação -> ordem de trava scopeLock -> LOCK garante
        // que a notificação entregue seja imediatamente cancelada pela retirada e o diagnóstico não vire available.
        setUp()
        var withdrawalThread: Thread? = null
        val posted = AtomicInteger(0)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 6_000L) }
        UpdateBackgroundCheck.notificationNotifier = { id, notification ->
            posted.incrementAndGet()
            notifications.notify(id, notification)
            withdrawalThread = Thread {
                if (UpdateRuntime.publishBackgroundNoUpdate(context, readingIssuedAt = 7_000L)) {
                    UpdateNotification(context).clearIfWithdrawn(installedVersion, 7_000L)
                    store.writeLastBackgroundDiagnostic("up_to_date")
                }
            }.also { it.start() }
            val deadline = System.currentTimeMillis() + 5_000L
            while (withdrawalThread!!.state != Thread.State.BLOCKED && withdrawalThread!!.isAlive && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals("retirada deve aguardar fim da entrega sob scopeLock", Thread.State.BLOCKED, withdrawalThread!!.state)
        }

        assertTrue(UpdateBackgroundCheck.runIfDue(context))
        withdrawalThread!!.join(5_000L)
        assertEquals(1, posted.get())
        assertNull("retirada após soltar trava deve cancelar o aviso recém-postado", updateNotification())
        assertTrue(store.isNotificationCleared())
        assertEquals(7_000L, store.readLastNotifiedWithdrawnIssuedAt())
        assertNull(store.readCachedUpdate())
        assertEquals("up_to_date", store.readLastBackgroundDiagnostic())
    }

    private class FakeConnection(
        private val code: Int,
        private val body: String,
        private val length: Long,
    ) : HttpsURLConnection(URL("https://updates.example.test/manifest.json")) {
        var disconnected = false
        override fun getResponseCode() = code
        override fun getContentLengthLong() = length
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getCipherSuite() = "TEST_ONLY"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
