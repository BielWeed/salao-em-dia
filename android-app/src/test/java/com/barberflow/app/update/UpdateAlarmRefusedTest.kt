package com.barberflow.app.update

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager

/** Faz o sistema recusar o alarme (limite do fabricante, recusa passageira no boot) uma vez, quando mandado. */
@Implements(AlarmManager::class)
class RefusingAlarmManagerShadow : ShadowAlarmManager() {
    @Implementation
    override fun setInexactRepeating(type: Int, triggerAtMillis: Long, intervalMillis: Long, operation: PendingIntent?) {
        if (refuseNext) {
            refuseNext = false
            throw SecurityException("limite de alarmes do aparelho")
        }
        super.setInexactRepeating(type, triggerAtMillis, intervalMillis, operation)
    }

    companion object {
        @Volatile var refuseNext = false
    }
}

/**
 * O alarme de 4 horas que a primeira recusa do sistema deixava sem agendar para sempre (o PendingIntent ficava vivo e
 * `ensureAlarmArmed` achava que estava armado).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [RefusingAlarmManagerShadow::class])
class UpdateAlarmRefusedTest {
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
        RefusingAlarmManagerShadow.refuseNext = false
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.installedVersionCodeProvider = { installed }
    }

    @After fun tearDown() {
        RefusingAlarmManagerShadow.refuseNext = false
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateRuntime.resetForTest()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun `alarm refused once is armed again the next time the app is opened`() {
        RefusingAlarmManagerShadow.refuseNext = true
        UpdateBackgroundCheck.armAlarm(context)
        assertTrue("o sistema recusou: nada agendado", shadowOf(alarmManager).scheduledAlarms.isEmpty())

        UpdateBackgroundCheck.ensureAlarmArmed(context)
        assertEquals(
            "a recusa passageira não pode deixar o alarme de 4 horas desligado até o celular reiniciar",
            1,
            shadowOf(alarmManager).scheduledAlarms.size,
        )
    }

    @Test fun `alarm erased by a force stop is armed again when the app is opened in the new process`() {
        UpdateBackgroundCheck.armAlarm(context)
        // "Forçar parada" até o Android 14: o alarme some e o PendingIntent continua vivo. O app aberto depois é outro processo.
        val pending = PendingIntent.getBroadcast(
            context,
            7107,
            Intent(context, UpdateCheckReceiver::class.java).setAction(UpdateBackgroundCheck.ACTION_CHECK),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.cancel(requireNotNull(pending))
        assertTrue("o alarme sumiu", shadowOf(alarmManager).scheduledAlarms.isEmpty())
        UpdateBackgroundCheck.resetForTest()

        UpdateBackgroundCheck.ensureAlarmArmed(context)
        assertEquals("a checagem de versão nova volta", 1, shadowOf(alarmManager).scheduledAlarms.size)
    }

    @Test fun `ensureAlarmArmed still does not duplicate an alarm that is really armed`() {
        UpdateBackgroundCheck.armAlarm(context)
        UpdateBackgroundCheck.ensureAlarmArmed(context)
        UpdateBackgroundCheck.ensureAlarmArmed(context)
        assertEquals(1, shadowOf(alarmManager).scheduledAlarms.size)
    }
}
