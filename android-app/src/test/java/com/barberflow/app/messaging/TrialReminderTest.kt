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
 * O lembrete único "Seu teste grátis termina <dia>" (desenho, emenda 9): id próprio, uma vez por licença,
 * só marca como avisado depois de entregar, e nunca mexe no aviso de parada do robô.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrialReminderTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")

    /** Fim do 7º dia às 23:59:59 de São Paulo = sábado, 26/12/2026. */
    private val endsAt = Instant.parse("2026-12-27T02:59:59Z")
    private val license = UUID.fromString("11111111-1111-4111-8111-111111111111")

    private fun view(
        expiresAt: Instant = endsAt,
        licenseId: UUID? = license,
        activated: Boolean = true,
        plan: ActivationPlan? = ActivationPlan.TRIAL,
        clockJumpPending: Boolean = false,
    ) = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = activated,
        problem = null,
        plan = plan,
        trialExpiresAt = expiresAt,
        trialLicenseId = licenseId,
        clockJumpPending = clockJumpPending,
    )

    private fun reminder(notifier: ((Int, Notification) -> Unit)? = null) =
        TrialReminder(context, zone = { saoPaulo }, notifier = notifier)

    private fun posted(): Notification? = shadowOf(manager).getNotification(TrialReminder.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    private val withinTwoDays get() = endsAt.minus(Duration.ofHours(30))

    @Before fun setUp() {
        context.getSharedPreferences("trial_reminder", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        manager.cancelAll()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun `two days or less left posts one notice with the day in the business zone`() {
        assertTrue(reminder().notifyIfDue(view(), withinTwoDays))
        val notice = requireNotNull(posted())
        assertEquals("Seu teste grátis termina sábado, 26/12", notice.title())
        assertEquals(
            "Para o robô continuar atendendo no WhatsApp, toque aqui e cole o código de ativação.",
            notice.bigText(),
        )
        assertEquals(RobotAlerts.CHANNEL_PARADO, notice.channelId)
        assertEquals(R.drawable.ic_stat_robo, notice.icon)
        val open = shadowOf(requireNotNull(notice.contentIntent))
        assertTrue(open.isActivityIntent)
        assertEquals(MainActivity::class.java.name, open.savedIntent.component!!.className)
        assertTrue("toque abre a tela Ativação", MainActivity.wantsOpenActivation(open.savedIntent))
        assertTrue("FLAG_IMMUTABLE", open.flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `it has its own id and never touches the robot stopped alert`() {
        assertNotEquals(RobotAlerts.NOTIFICATION_ID, TrialReminder.NOTIFICATION_ID)
        assertTrue(reminder().notifyIfDue(view(), withinTwoDays))
        assertNull("o espaço do 7101 continua livre", shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
        assertFalse(RobotAlerts(context).hasActiveAlert())

        // O aviso de parada chega depois: os dois convivem, um não cobre o outro.
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.ATIVACAO))
        assertNotNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
        assertNotNull("o lembrete continua na bandeja", posted())
        // E limpar o aviso de parada não leva o lembrete junto.
        RobotAlerts(context).clear()
        assertNotNull(posted())
    }

    @Test fun `once per license even across new instances and processes`() {
        assertTrue(reminder().notifyIfDue(view(), withinTwoDays))
        manager.cancelAll()
        assertFalse(reminder().notifyIfDue(view(), withinTwoDays))
        assertFalse(reminder().notifyIfDue(view(), endsAt.minusSeconds(5)))
        assertNull("não reaparece", posted())
    }

    @Test fun `never rings at night - waits for 9h in the business zone and then posts once`() {
        // A janela de 48 h abre às 23:59:59 de 24/12 (SP); o vigia passaria logo depois da meia-noite.
        val r = reminder()
        assertFalse("00:05 de 25/12 em SP", r.notifyIfDue(view(), Instant.parse("2026-12-25T03:05:00Z")))
        assertFalse("08:59 de 25/12 em SP", r.notifyIfDue(view(), Instant.parse("2026-12-25T11:59:00Z")))
        assertNull("nada na bandeja de madrugada", posted())
        assertTrue("09:00 de 25/12 em SP", r.notifyIfDue(view(), Instant.parse("2026-12-25T12:00:00Z")))
        assertFalse("só uma vez", r.notifyIfDue(view(), Instant.parse("2026-12-25T12:10:00Z")))
    }

    @Test fun `after 21h it waits for the next morning`() {
        val r = reminder()
        assertFalse("21:00 de 25/12 em SP", r.notifyIfDue(view(), Instant.parse("2026-12-26T00:00:00Z")))
        assertTrue("20:59 de 25/12 em SP", r.notifyIfDue(view(), Instant.parse("2026-12-25T23:59:00Z")))
    }

    @Test fun `a longer trial is a new license and gets its own single notice`() {
        assertTrue(reminder().notifyIfDue(view(), withinTwoDays))
        val extended = endsAt.plus(Duration.ofDays(2))
        val newLicense = UUID.fromString("22222222-2222-4222-8222-222222222222")
        assertFalse("ainda longe do fim do novo", reminder().notifyIfDue(view(extended, newLicense), withinTwoDays))
        assertTrue(reminder().notifyIfDue(view(extended, newLicense), extended.minus(Duration.ofHours(10))))
        assertEquals("Seu teste grátis termina segunda-feira, 28/12", requireNotNull(posted()).title())
    }

    @Test fun `no notice when more than two days remain, when expired, or without a trial`() {
        val r = reminder()
        assertFalse(r.notifyIfDue(view(), endsAt.minus(Duration.ofDays(2)).minusSeconds(1)))
        assertFalse(r.notifyIfDue(view(), endsAt))
        assertFalse(r.notifyIfDue(view(), endsAt.plusSeconds(60)))
        assertFalse("permanente", r.notifyIfDue(view(plan = ActivationPlan.LIFETIME), withinTwoDays))
        assertFalse("não ativado", r.notifyIfDue(view(activated = false), withinTwoDays))
        assertFalse("sem identidade da licença não dá para lembrar de quem já foi avisado",
            r.notifyIfDue(view(licenseId = null), withinTwoDays))
        assertFalse(r.notifyIfDue(ActivationView(false, null, false, null), withinTwoDays))
        assertNull(posted())
    }

    @Test fun `without permission it does not post and does not burn the single notice`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(reminder().notifyIfDue(view(), withinTwoDays))
        assertNull(posted())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue("liberou a permissão: agora avisa", reminder().notifyIfDue(view(), withinTwoDays))
    }

    @Test fun `a system failure while delivering does not burn the single notice and never throws`() {
        val failing = reminder { _, _ -> throw SecurityException("sem permissão") }
        assertFalse(failing.notifyIfDue(view(), withinTwoDays))
        assertTrue(reminder().notifyIfDue(view(), withinTwoDays))
    }

    @Test fun `a paid plan ending in two days never triggers the trial reminder`() {
        // O plano pago tem o seu próprio lembrete (PaidReminder, 5 dias); o do teste não pode disparar por ele.
        val paid = ActivationView(
            initialized = true, deviceCode = "ABCD-EFGH", activated = true, problem = null,
            plan = ActivationPlan.PAID, expiresAt = endsAt, licenseId = license,
        )
        assertFalse(reminder().notifyIfDue(paid, withinTwoDays))
        assertNull(posted())
    }

    @Test fun `cancel removes only the reminder`() {
        reminder().notifyIfDue(view(), withinTwoDays)
        RobotAlerts(context).raise(RobotAlertKind.ATIVACAO)
        reminder().cancel()
        assertNull(posted())
        assertNotNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
    }

    @Test fun `unconfirmed clock jump does not call zone, does not post, and does not burn the single notice`() {
        var zoneCalls = 0
        val r = TrialReminder(context, zone = { zoneCalls++; saoPaulo })
        assertFalse(r.notifyIfDue(view(clockJumpPending = true), withinTwoDays))
        assertEquals("salto não confirmado não deve consultar zone()", 0, zoneCalls)
        assertNull(posted())

        assertTrue(r.notifyIfDue(view(clockJumpPending = false), withinTwoDays))
        assertEquals(1, zoneCalls)
        assertNotNull(posted())
    }
}
