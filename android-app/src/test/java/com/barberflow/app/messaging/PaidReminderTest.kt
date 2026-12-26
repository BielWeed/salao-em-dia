package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationView
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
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

/**
 * O lembrete único de 5 dias "Seu plano termina <dia>": id próprio (fora de 7101 e 7109), uma vez por `licenseId`,
 * só das 9h às 20h59 no fuso do negócio, só marca como avisado depois de entregar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaidReminderTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")

    /** Fim do plano às 23:59:59 de São Paulo = sábado, 18/04/2026. */
    private val endsAt = Instant.parse("2026-04-19T02:59:59Z")
    private val license = UUID.fromString("33333333-3333-4333-8333-333333333333")

    private fun view(
        expiresAt: Instant? = endsAt,
        licenseId: UUID? = license,
        activated: Boolean = true,
        plan: ActivationPlan? = ActivationPlan.PAID,
        clockJumpPending: Boolean = false,
    ) = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = activated,
        problem = null,
        plan = plan,
        expiresAt = expiresAt,
        licenseId = licenseId,
        clockJumpPending = clockJumpPending,
    )

    private fun reminder(notifier: ((Int, Notification) -> Unit)? = null) =
        PaidReminder(context, zone = { saoPaulo }, notifier = notifier)

    private fun posted(): Notification? = shadowOf(manager).getNotification(PaidReminder.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    /** Terça, 14/04/2026 12:00 em SP: faltam ~4d 12h (<= 5 dias) e dentro do horário 9h..20h59. */
    private val withinFiveDays = Instant.parse("2026-04-14T15:00:00Z")

    @Before fun setUp() {
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        manager.cancelAll()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun `five days or less left posts one notice with the day in the business zone`() {
        assertTrue(reminder().notifyIfDue(view(), withinFiveDays))
        val notice = requireNotNull(posted())
        assertEquals("Seu plano termina sábado, 18/04", notice.title())
        assertEquals(PaidReminder.TEXT, notice.bigText())
        assertEquals(RobotAlerts.CHANNEL_PARADO, notice.channelId)
        assertEquals(R.drawable.ic_stat_robo, notice.icon)
        val open = shadowOf(requireNotNull(notice.contentIntent))
        assertTrue(open.isActivityIntent)
        assertEquals(MainActivity::class.java.name, open.savedIntent.component!!.className)
        assertTrue("toque abre a tela Ativação", MainActivity.wantsOpenActivation(open.savedIntent))
        assertTrue("FLAG_IMMUTABLE", open.flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `it has its own id distinct from 7101 and 7109 and never touches other alerts`() {
        assertNotEquals(RobotAlerts.NOTIFICATION_ID, PaidReminder.NOTIFICATION_ID)
        assertNotEquals(TrialReminder.NOTIFICATION_ID, PaidReminder.NOTIFICATION_ID)
        assertTrue(
            "id fora de todos os avisos existentes",
            PaidReminder.NOTIFICATION_ID !in setOf(7101, 7102, 7104, 7105, 7106, 7109),
        )
        assertTrue(reminder().notifyIfDue(view(), withinFiveDays))
        assertNull("o espaço do 7101 continua livre", shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
        assertNull("o espaço do 7109 continua livre", shadowOf(manager).getNotification(TrialReminder.NOTIFICATION_ID))
        assertFalse(RobotAlerts(context).hasActiveAlert())

        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
        assertNotNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
        assertNotNull("o lembrete continua na bandeja", posted())
        RobotAlerts(context).clear()
        assertNotNull(posted())
    }

    @Test fun `once per license even across new instances and processes`() {
        assertTrue(reminder().notifyIfDue(view(), withinFiveDays))
        manager.cancelAll()
        assertFalse(reminder().notifyIfDue(view(), withinFiveDays))
        assertFalse(reminder().notifyIfDue(view(), endsAt.minusSeconds(5)))
        assertNull("não reaparece", posted())
    }

    @Test fun `never rings at night - waits for 9h in the business zone and then posts once`() {
        // A janela de 5 dias abre às 23:59:59 de 13/04 (SP); o vigia passaria de madrugada em 14/04.
        val r = reminder()
        assertFalse("00:05 de 14/04 em SP", r.notifyIfDue(view(), Instant.parse("2026-04-14T03:05:00Z")))
        assertFalse("08:59 de 14/04 em SP", r.notifyIfDue(view(), Instant.parse("2026-04-14T11:59:00Z")))
        assertNull("nada na bandeja de madrugada", posted())
        assertTrue("09:00 de 14/04 em SP", r.notifyIfDue(view(), Instant.parse("2026-04-14T12:00:00Z")))
        assertFalse("só uma vez", r.notifyIfDue(view(), Instant.parse("2026-04-14T12:10:00Z")))
    }

    @Test fun `after 21h it waits for the next morning`() {
        val r = reminder()
        assertFalse("21:00 de 14/04 em SP", r.notifyIfDue(view(), Instant.parse("2026-04-15T00:00:00Z")))
        assertTrue("20:59 de 14/04 em SP", r.notifyIfDue(view(), Instant.parse("2026-04-14T23:59:00Z")))
    }

    @Test fun `a renewal is a new license and gets its own single notice`() {
        assertTrue(reminder().notifyIfDue(view(), withinFiveDays))
        val renewedEnd = Instant.parse("2026-05-19T02:59:59Z") // segunda-feira, 18/05/2026 23:59:59 SP
        val newLicense = UUID.fromString("44444444-4444-4444-8444-444444444444")
        assertFalse("ainda longe do fim da renovação", reminder().notifyIfDue(view(renewedEnd, newLicense), withinFiveDays))
        assertTrue(reminder().notifyIfDue(view(renewedEnd, newLicense), renewedEnd.minus(Duration.ofHours(10))))
        assertEquals("Seu plano termina segunda-feira, 18/05", requireNotNull(posted()).title())
    }

    @Test fun `no notice when more than five days remain, when expired, or outside a paid plan`() {
        val r = reminder()
        assertFalse("6 dias antes em horário comercial", r.notifyIfDue(view(), Instant.parse("2026-04-12T15:00:00Z")))
        assertFalse("5 dias + 1 s antes", r.notifyIfDue(view(), endsAt.minus(Duration.ofDays(5)).minusSeconds(1)))
        assertFalse(r.notifyIfDue(view(), endsAt))
        assertFalse(r.notifyIfDue(view(), endsAt.plusSeconds(60)))
        assertFalse("permanente", r.notifyIfDue(view(plan = ActivationPlan.LIFETIME), withinFiveDays))
        assertFalse("teste grátis usa TrialReminder, não PaidReminder", r.notifyIfDue(view(plan = ActivationPlan.TRIAL), withinFiveDays))
        assertFalse("não ativado", r.notifyIfDue(view(activated = false), withinFiveDays))
        assertFalse("sem licenseId", r.notifyIfDue(view(licenseId = null), withinFiveDays))
        assertFalse(r.notifyIfDue(ActivationView(false, null, false, null), withinFiveDays))
        assertNull(posted())
    }

    @Test fun `without permission it does not post and does not burn the single notice`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(reminder().notifyIfDue(view(), withinFiveDays))
        assertNull(posted())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue("liberou a permissão: agora avisa", reminder().notifyIfDue(view(), withinFiveDays))
    }

    @Test fun `a system failure while delivering does not burn the single notice and never throws`() {
        val failing = reminder { _, _ -> throw SecurityException("sem permissão") }
        assertFalse(failing.notifyIfDue(view(), withinFiveDays))
        assertTrue(reminder().notifyIfDue(view(), withinFiveDays))
    }

    @Test fun `cancel removes only the paid reminder`() {
        reminder().notifyIfDue(view(), withinFiveDays)
        RobotAlerts(context).raise(RobotAlertKind.ATIVACAO)
        reminder().cancel()
        assertNull(posted())
        assertNotNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
    }

    @Test fun `unconfirmed clock jump does not call zone, does not post, and does not burn the single notice`() {
        var zoneCalls = 0
        val r = PaidReminder(context, zone = { zoneCalls++; saoPaulo })
        assertFalse(r.notifyIfDue(view(clockJumpPending = true), withinFiveDays))
        assertEquals("salto não confirmado não deve consultar zone()", 0, zoneCalls)
        assertNull(posted())

        assertTrue(r.notifyIfDue(view(clockJumpPending = false), withinFiveDays))
        assertEquals(1, zoneCalls)
        assertNotNull(posted())
    }
}
