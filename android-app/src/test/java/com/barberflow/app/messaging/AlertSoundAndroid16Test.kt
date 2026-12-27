package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.VerifiedUpdate
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * Android 16 (API 36): um aviso sem grupo que chega com outro aviso do app na bandeja é juntado pelo sistema ANTES de tocar
 * e sai mudo. Os avisos que devem tocar saem em grupo próprio, sem resumo, com o toque em cada um. Os quietos ficam como eram.
 * O Robolectric daqui não tem a imagem do 36: a versão é trocada em [Build.VERSION.SDK_INT].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertSoundAndroid16Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalSdk = Build.VERSION.SDK_INT
    private val originalForeground = RoboLigadoService.foregroundStarter
    private val originalBackground = RoboLigadoService.background
    private val originalBlindWindowBackground = BlindWindowNotice.background
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")

    /** 25/12/2026 12:00 em Brasília: dentro do horário em que os lembretes podem tocar. */
    private val now = Instant.parse("2026-12-25T15:00:00Z")

    @Before fun setUp() {
        listOf(
            "messaging_safety",
            "robot_watch",
            TrialReminder.PREFS_FILE,
            PaidReminder.PREFS_FILE,
            BatteryReminder.PREFS_FILE,
            BlindWindowNotice.PREFS_FILE,
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        manager.cancelAll()
        BlindWindowNotice.background = { it.run() }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        android(originalSdk)
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindWindowBackground
        RoboLigadoService.foregroundStarter = originalForeground
        RoboLigadoService.background = originalBackground
        KeepAlive.resetPendingForTest()
        RoboLigadoService.setRunningForTest(false)
    }

    private fun android(sdk: Int) = ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)

    private fun booking(): Notification {
        var posted: Notification? = null
        BookingAlerts(context) { _, _, n -> posted = n }.raise(
            BookingNotice(BookingChangeKind.BOOKED, "a1", "Ana", now.toEpochMilli(), null, "Corte", "Rui", saoPaulo),
        )
        return requireNotNull(posted) { "aviso de horário não saiu" }
    }

    private fun barberRequest(silent: Boolean): Notification {
        var posted: Notification? = null
        BarberRequestAlerts(context) { _, _, n -> posted = n }.raise("wa:" + "a".repeat(64), "Ana", silent = silent)
        return requireNotNull(posted) { "aviso de pedido não saiu" }
    }

    private fun blindWindow(): Notification {
        var posted: Notification? = null
        BlindWindowNotice(context, now = { now.toEpochMilli() }) { _, n -> posted = n }
            .record(now.toEpochMilli(), "wa:" + "b".repeat(64), "Bia")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        return requireNotNull(posted) { "aviso de clientes sem resposta não saiu" }
    }

    private fun robot(kind: RobotAlertKind, at: Long = now.toEpochMilli(), resumeAt: Long? = null): Notification {
        var posted: Notification? = null
        RobotAlerts(context, now = { at }, zone = { saoPaulo }) { _, n -> posted = n }.raise(kind, resumeAt)
        return requireNotNull(posted) { "aviso do robô não saiu" }
    }

    private fun dataDamaged(): Notification {
        RobotAlerts(context).raiseDataDamaged()
        return requireNotNull(shadowOf(manager).getNotification(RobotAlerts.DATA_DAMAGED_ID)) { "aviso de dados não saiu" }
    }

    private fun trial(): Notification {
        var posted: Notification? = null
        val view = ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.TRIAL,
            trialExpiresAt = now.plus(Duration.ofHours(20)),
            trialLicenseId = UUID.fromString("11111111-1111-4111-8111-111111111111"),
        )
        TrialReminder(context, zone = { saoPaulo }) { _, n -> posted = n }.notifyIfDue(view, now)
        return requireNotNull(posted) { "lembrete do teste não saiu" }
    }

    private fun paid(): Notification {
        var posted: Notification? = null
        val view = ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.PAID,
            expiresAt = now.plus(Duration.ofDays(2)),
            licenseId = UUID.fromString("33333333-3333-4333-8333-333333333333"),
        )
        PaidReminder(context, zone = { saoPaulo }) { _, n -> posted = n }.notifyIfDue(view, now)
        return requireNotNull(posted) { "lembrete do plano não saiu" }
    }

    private fun update(): Notification {
        var posted: Notification? = null
        UpdateNotification(context) { _, n -> posted = n }.notifyIfNew(
            VerifiedUpdate(1000, "9.9.9", "https://updates.example.test/v.apk", "a".repeat(64), Long.MAX_VALUE),
            installedVersionCode = 1,
        )
        return requireNotNull(posted) { "aviso de versão nova não saiu" }
    }

    private fun ringing(): Map<String, Notification> = linkedMapOf(
        "horario" to booking(),
        "pedido" to barberRequest(silent = false),
        "clientes sem resposta" to blindWindow(),
        "robo parou" to robot(RobotAlertKind.FALHAS),
        "dados danificados" to dataDamaged(),
        "teste acabando" to trial(),
        "plano acabando" to paid(),
        "versao nova" to update(),
    )

    private fun Notification.isSummary() = flags and Notification.FLAG_GROUP_SUMMARY != 0

    @Test fun `on Android 16 every notice that rings leaves in its own group and alerts by itself`() {
        android(36)
        val notices = ringing()
        notices.forEach { (name, notice) ->
            assertNotNull("$name sem grupo", notice.group)
            assertNotEquals("$name no grupo mudo", "silent", notice.group)
            assertEquals("$name precisa tocar no filho", Notification.GROUP_ALERT_CHILDREN, notice.groupAlertBehavior)
            assertEquals("$name não é resumo", false, notice.isSummary())
        }
        assertEquals("um grupo só para todos os que tocam", 1, notices.values.map { it.group }.toSet().size)
    }

    /** Vale para o aviso que ainda não existe: um que toque e fique fora do grupo volta a chegar mudo no Android 16. */
    @Test fun `every notification the app builds either joins the ringing group or is listed as quiet`() {
        val moduleDir = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        // Só estes dois não tocam (canal MIN e canal LOW). Aviso novo que toca chama keepSoundOnAndroid16().
        val quiet = setOf("RoboLigadoService.kt", "BatteryReminder.kt")
        val builder = Regex("""Notification(Compat)?\.Builder\(""")
        var found = 0
        File(moduleDir, "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val lines = file.readLines()
            // A versão pública (a da tela bloqueada) só é desenhada, nunca postada.
            val posted = lines.count { builder.containsMatchIn(it) && !it.contains("val generic =") }
            if (posted == 0) return@forEach
            found += posted
            val grouped = lines.count { it.trim().endsWith(".keepSoundOnAndroid16()") }
            assertEquals("${file.name}: avisos no grupo", if (file.name in quiet) 0 else posted, grouped)
        }
        assertTrue("a busca não achou os avisos do app: $found", found >= 10)
    }

    @Test fun `below Android 16 the notices that ring keep no group at all`() {
        android(35)
        ringing().forEach { (name, notice) ->
            assertNull("$name ganhou grupo", notice.group)
            assertEquals("$name mudou o toque", Notification.GROUP_ALERT_ALL, notice.groupAlertBehavior)
        }
    }

    @Test fun `a silent request for the barber stays silent on Android 15 and on Android 16`() {
        // Mudo para o Android: filho de um grupo em que só o resumo toca.
        for (sdk in listOf(35, 36)) {
            android(sdk)
            val notice = barberRequest(silent = true)
            assertNotNull("sdk $sdk sem grupo", notice.group)
            assertEquals("sdk $sdk tocaria", Notification.GROUP_ALERT_SUMMARY, notice.groupAlertBehavior)
            assertEquals("sdk $sdk não é resumo", false, notice.isSummary())
        }
    }

    @Test fun `on Android 16 the quiet notices stay out of the group of the ones that ring`() {
        android(36)
        val loudGroup = booking().group
        assertNotNull("o aviso que toca precisa de grupo", loudGroup)

        var battery: Notification? = null
        BatteryReminder(context, now = { now.toEpochMilli() }) { _, n -> battery = n }.check(false)
        assertNull("lembrete de bateria", requireNotNull(battery).group)

        var fixed: Notification? = null
        RoboLigadoService.foregroundStarter = { _, _, n, _ -> fixed = n }
        RoboLigadoService.background = { }
        Robolectric.buildService(RoboLigadoService::class.java).create().get().onStartCommand(Intent(), 0, 1)
        assertNotEquals("aviso fixo do robô ligado", loudGroup, requireNotNull(fixed).group)

        val pause = robot(RobotAlertKind.PAUSA_HORA, resumeAt = now.toEpochMilli() + 600_000L)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, pause.channelId)
        assertNull("pausa quieta", pause.group)

        // Segunda parada em menos de 30 minutos: sai no canal sem som e fica fora do grupo.
        RobotAlerts(context).clear()
        assertEquals(RobotAlerts.CHANNEL_PARADO, robot(RobotAlertKind.FALHAS).channelId)
        RobotAlerts(context).clear()
        val guarded = robot(RobotAlertKind.DESCONECTADO, at = now.toEpochMilli() + 60_000L)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, guarded.channelId)
        assertNull("parada dentro da guarda de som", guarded.group)
    }
}
