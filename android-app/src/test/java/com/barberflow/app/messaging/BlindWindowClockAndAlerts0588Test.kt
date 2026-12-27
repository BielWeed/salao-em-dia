package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/**
 * Testes do lote 0.5.88-R:
 * 1) BlindWindowNotice expurga nomes pendentes e já entregues após salto futuro de relógio além de FUTURE_GENERATION_TOLERANCE_MS;
 * 2) ReturnToRobotReceiver garante PendingResult.finish() exatamente uma vez via try/finally + AtomicBoolean;
 * 3) openAppNotificationSettings cai para ACTION_APPLICATION_DETAILS_SETTINGS em ActivityNotFoundException / SecurityException.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BlindWindowClockAndAlerts0588Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application get() = context as Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val prefs get() = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
    private val baseClock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val chatAna = "wa:" + "a".repeat(64)
    private val chatBia = "wa:" + "b".repeat(64)
    private val dbName = "blind-window-clock-0588-test.db"

    private val originalBlindBackground = BlindWindowNotice.background
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        context.deleteDatabase(dbName)
        prefs.edit().clear().commit()
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = { it.run() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        ReturnToRobotReceiver.databaseProvider = { db }
    }

    @After
    fun teardown() {
        ReturnToRobotReceiver.resetForTest()
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindBackground
        manager.cancelAll()
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun blindNotice(): Notification? =
        shadowOf(manager).getNotification(BlindWindowNotice.NOTIFICATION_ID)

    private fun flushNotice() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
    }

    private fun simulateProcessDeathWithDiskPreserved() {
        val snapshot = prefs.all.toMap()
        BlindWindowNotice(context).clear()
        val restore = prefs.edit()
        for ((key, value) in snapshot) {
            when (value) {
                is Long -> restore.putLong(key, value)
                is String -> restore.putString(key, value)
                is Boolean -> restore.putBoolean(key, value)
            }
        }
        assertTrue(restore.commit())
    }

    private fun entriesJson(vararg pairs: Pair<String, String>): String {
        val array = JSONArray()
        for ((id, name) in pairs) {
            array.put(JSONObject().put("id", id).put("name", name))
        }
        return array.toString()
    }

    private fun newPendingResult(): BroadcastReceiver.PendingResult {
        val ctor = BroadcastReceiver.PendingResult::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            String::class.java,
            Bundle::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            IBinder::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        return ctor.newInstance(0, null, null, 0, false, false, null, 0, 0)
    }

    private fun attachPendingResult(receiver: BroadcastReceiver, pending: BroadcastReceiver.PendingResult) {
        val setter = BroadcastReceiver::class.java.getDeclaredMethod(
            "setPendingResult",
            BroadcastReceiver.PendingResult::class.java,
        )
        setter.isAccessible = true
        setter.invoke(receiver, pending)
    }

    private fun isPendingFinished(pending: BroadcastReceiver.PendingResult): Boolean {
        val shadow = shadowOf(pending)
        val future = shadow.javaClass.getMethod("getFuture").invoke(shadow) as Future<*>
        return future.isDone
    }

    private class RecordingSettingsContext(
        base: Context,
        private val onStart: (Intent) -> Unit,
    ) : ContextWrapper(base) {
        val tried = mutableListOf<Intent>()

        override fun startActivity(intent: Intent) {
            tried += intent
            onStart(intent)
        }
    }

    // ---------- BlindWindowNotice: salto de relógio futuro ----------

    @Test
    fun `retryPending purges pending entries and cancels scheduled post when pending_recorded_at is beyond future tolerance`() {
        val jumpedClock = baseClock + FUTURE_GENERATION_TOLERANCE_MS + 1L
        assertTrue(BlindWindowNotice(context, now = { jumpedClock }).record(baseClock, chatAna, "Ana"))
        val delayLock = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue("WakeLock deve estar ativo antes do expurgo", delayLock.isHeld)
        assertTrue(prefs.getBoolean("post_pending", false))
        assertEquals(jumpedClock, prefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))

        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("salto futuro além da tolerância deve expurgar todas as chaves: ${prefs.all}", prefs.all.isEmpty())
        assertFalse("expurgo deve cancelar e liberar o WakeLock da espera", delayLock.isHeld)

        flushNotice()
        assertNull("nenhuma notificação pode sair após expurgo por salto futuro", blindNotice())

        // Idempotência: segunda chamada continua retornando false e mantém disco vazio.
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `retryPending purges legacy pending entry without pending_recorded_at when window_from is beyond future tolerance`() {
        val futureWindow = baseClock + FUTURE_GENERATION_TOLERANCE_MS + 1L
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", futureWindow)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )

        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("pendência legada sem pending_recorded_at no futuro deve ser expurgada: ${prefs.all}", prefs.all.isEmpty())
    }

    @Test
    fun `retryPending preserves pending entry when referenceAt is within or exactly at future tolerance`() {
        // Exatamente no limite de FUTURE_GENERATION_TOLERANCE_MS: ainda válido.
        val atBoundary = baseClock + FUTURE_GENERATION_TOLERANCE_MS
        assertTrue(BlindWindowNotice(context, now = { atBoundary }).record(baseClock, chatAna, "Ana"))
        simulateProcessDeathWithDiskPreserved()

        assertTrue(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue(prefs.getBoolean("post_pending", false))
        assertTrue(prefs.contains("entries"))
        flushNotice()
        assertNotNull("pendência exatamente no limite futuro deve ser entregue", blindNotice())
        assertFalse(prefs.getBoolean("post_pending", true))
        assertFalse(prefs.contains(BlindWindowNotice.KEY_PENDING_RECORDED_AT))
        assertEquals(baseClock, prefs.getLong(BlindWindowNotice.KEY_POSTED_AT, 0L))

        // Dentro da tolerância futura (ex.: 9 min à frente): também preservado e entregue.
        manager.cancelAll()
        prefs.edit().clear().commit()
        val within = baseClock + FUTURE_GENERATION_TOLERANCE_MS - 60_000L
        assertTrue(BlindWindowNotice(context, now = { within }).record(baseClock, chatBia, "Bia"))
        simulateProcessDeathWithDiskPreserved()

        assertTrue(BlindWindowNotice(context, now = { baseClock }).retryPending())
        flushNotice()
        assertNotNull("pendência dentro da tolerância futura deve ser entregue", blindNotice())
    }

    @Test
    fun `purgeExpiredDelivered preserves delivered entries at future boundary and purges beyond tolerance`() {
        // Exatamente no limite futuro com post_pending == false: preserva.
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_POSTED_AT, baseClock + FUTURE_GENERATION_TOLERANCE_MS)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", false)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("dados entregues exatamente no limite futuro devem permanecer", prefs.contains("entries"))

        // 1 ms além da tolerância futura: expurga tudo.
        assertTrue(
            prefs.edit()
                .putLong(BlindWindowNotice.KEY_POSTED_AT, baseClock + FUTURE_GENERATION_TOLERANCE_MS + 1L)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("dados entregues além da tolerância futura devem ser expurgados: ${prefs.all}", prefs.all.isEmpty())

        // Preferência legada entregue sem post_pending nem posted_at, com window_from muito no futuro: expurga.
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock + FUTURE_GENERATION_TOLERANCE_MS + 1L)
                .putString("entries", entriesJson(chatBia to "Bia"))
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("preferência legada entregue no futuro deve ser expurgada: ${prefs.all}", prefs.all.isEmpty())
    }

    @Test
    fun `purgeExpiredDelivered clears 200 stored names after clock falls back from future jump`() {
        val futureClock = baseClock + FUTURE_GENERATION_TOLERANCE_MS + 60_000L
        val notice = BlindWindowNotice(context, now = { futureClock })
        for (i in 0 until 200) {
            val id = "wa:" + i.toString(16).padStart(64, '0')
            assertTrue(notice.record(futureClock, id, "Cliente $i"))
        }
        flushNotice()
        assertNotNull(blindNotice())
        assertFalse(prefs.getBoolean("post_pending", true))
        val rawEntries = requireNotNull(prefs.getString("entries", null))
        assertTrue("entries gravados devem estar cifrados", rawEntries.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        assertFalse("nomes não podem aparecer em texto claro", rawEntries.contains("Cliente "))
        assertEquals(200, notice.readEntries().size)

        // Relógio recua para baseClock: os 200 nomes reais não podem ficar presos por dias/anos no XML.
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("os 200 nomes devem ser expurgados após recuo do relógio: ${prefs.all}", prefs.all.isEmpty())
    }

    @Test
    fun `retryPending purges corrupt zero referenceAt for both pending and delivered records`() {
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", 0L)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L)
                .putString("entries", entriesJson(chatAna to "Ana"))
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue(prefs.all.isEmpty())

        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", 0L)
                .putLong(BlindWindowNotice.KEY_POSTED_AT, 0L)
                .putString("entries", entriesJson(chatBia to "Bia"))
                .putBoolean("post_pending", false)
                .commit(),
        )
        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue(prefs.all.isEmpty())
    }

    // ---------- ReturnToRobotReceiver: goAsync try/finally ----------

    @Test
    fun `ReturnToRobotReceiver finishes pending result when background throws synchronously`() {
        var dbOpened = false
        ReturnToRobotReceiver.databaseProvider = { dbOpened = true; db }
        val expected = IllegalStateException("sync dispatch failure")
        ReturnToRobotReceiver.background = { throw expected }

        val receiver = ReturnToRobotReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)

        val thrown = runCatching {
            receiver.onReceive(context, ReturnToRobotReceiver.intentFor(context, chatAna))
        }.exceptionOrNull()

        assertSame(expected, thrown)
        assertTrue(shadowOf(receiver).wentAsync())
        assertTrue("PendingResult.finish() deve ser chamado se background lançar sincronamente", isPendingFinished(pending))
        assertFalse("não deve abrir banco quando o dispatch falha antes da tarefa rodar", dbOpened)
    }

    @Test
    fun `ReturnToRobotReceiver finishes pending result exactly once when task runs and background throws afterwards`() {
        var taskRan = false
        val expected = IllegalStateException("post-run failure")
        ReturnToRobotReceiver.background = { task ->
            task.run()
            taskRan = true
            throw expected
        }

        val receiver = ReturnToRobotReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)

        val thrown = runCatching {
            receiver.onReceive(context, ReturnToRobotReceiver.intentFor(context, chatAna))
        }.exceptionOrNull()

        assertTrue(taskRan)
        assertSame(
            "se finish() fosse chamado duas vezes o ShadowBroadcastPendingResult lançaria Broadcast already finished",
            expected,
            thrown,
        )
        assertTrue(shadowOf(receiver).wentAsync())
        assertTrue(isPendingFinished(pending))
    }

    @Test
    fun `ReturnToRobotReceiver finishes pending result exactly once across async completion and concurrent throw`() {
        // 1) Fluxo assíncrono normal: não finaliza antes de task.run(), finaliza ao concluir.
        var captured: Runnable? = null
        ReturnToRobotReceiver.background = { task -> captured = task }

        val asyncReceiver = ReturnToRobotReceiver()
        val asyncPending = newPendingResult()
        attachPendingResult(asyncReceiver, asyncPending)
        asyncReceiver.onReceive(context, ReturnToRobotReceiver.intentFor(context, chatAna))

        assertTrue(shadowOf(asyncReceiver).wentAsync())
        assertFalse("não deve finalizar antes de a tarefa terminar", isPendingFinished(asyncPending))
        requireNotNull(captured).run()
        assertTrue(isPendingFinished(asyncPending))

        // 2) Concorrência real entre thread de fundo terminando task.run() e falha síncrona no caller.
        val started = CountDownLatch(1)
        val workerError = AtomicReference<Throwable?>()
        val workerDone = AtomicBoolean(false)
        val expected = IllegalStateException("concurrent dispatch failure")
        var worker: Thread? = null
        ReturnToRobotReceiver.background = { task ->
            worker = Thread {
                try {
                    started.countDown()
                    task.run()
                } catch (t: Throwable) {
                    workerError.set(t)
                } finally {
                    workerDone.set(true)
                }
            }.also { it.start() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            throw expected
        }

        val raceReceiver = ReturnToRobotReceiver()
        val racePending = newPendingResult()
        attachPendingResult(raceReceiver, racePending)
        val thrown = runCatching {
            raceReceiver.onReceive(context, ReturnToRobotReceiver.intentFor(context, chatBia))
        }.exceptionOrNull()

        requireNotNull(worker).join(5_000L)
        assertTrue(workerDone.get())
        assertNull("thread de fundo não pode receber Broadcast already finished: ${workerError.get()}", workerError.get())
        assertSame(expected, thrown)
        assertTrue(isPendingFinished(racePending))
    }

    @Test
    fun `ReturnToRobotReceiver finishes pending result exactly once when background throws Error after task runs`() {
        var taskRan = false
        val expected = AssertionError("post-run fatal error")
        ReturnToRobotReceiver.background = { task ->
            task.run()
            taskRan = true
            throw expected
        }

        val receiver = ReturnToRobotReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)

        val thrown = try {
            receiver.onReceive(context, ReturnToRobotReceiver.intentFor(context, chatAna))
            null
        } catch (error: Throwable) {
            error
        }

        assertTrue(taskRan)
        assertSame(expected, thrown)
        assertTrue(isPendingFinished(pending))
    }

    // ---------- AlertsPermissionUi.openAppNotificationSettings ----------

    @Test
    fun `openAppNotificationSettings opens direct notification settings without fallback when it succeeds`() {
        val recording = RecordingSettingsContext(context) { }

        assertTrue(openAppNotificationSettings(recording))
        assertEquals(1, recording.tried.size)
        val intent = recording.tried.single()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun `openAppNotificationSettings falls back to application details on ActivityNotFoundException and SecurityException`() {
        val expectedUri = Uri.fromParts("package", context.packageName, null)
        for (failure in listOf(ActivityNotFoundException("sem tela"), SecurityException("ROM bloqueou"))) {
            val recording = RecordingSettingsContext(context) { intent ->
                if (intent.action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) throw failure
            }

            assertTrue("fallback deve abrir após ${failure.javaClass.simpleName}", openAppNotificationSettings(recording))
            assertEquals(2, recording.tried.size)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, recording.tried[0].action)
            val fallback = recording.tried[1]
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, fallback.action)
            assertEquals(expectedUri, fallback.data)
            assertTrue(fallback.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
    }

    @Test
    fun `openAppNotificationSettings returns false when both direct and fallback intents fail`() {
        val pairs = listOf(
            ActivityNotFoundException("1") to ActivityNotFoundException("2"),
            SecurityException("1") to SecurityException("2"),
            ActivityNotFoundException("1") to SecurityException("2"),
            SecurityException("1") to ActivityNotFoundException("2"),
        )
        for ((firstFailure, secondFailure) in pairs) {
            val recording = RecordingSettingsContext(context) { intent ->
                when (intent.action) {
                    Settings.ACTION_APP_NOTIFICATION_SETTINGS -> throw firstFailure
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS -> throw secondFailure
                }
            }

            assertFalse(
                "deve retornar false para ${firstFailure.javaClass.simpleName} + ${secondFailure.javaClass.simpleName}",
                openAppNotificationSettings(recording),
            )
            assertEquals(2, recording.tried.size)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, recording.tried[0].action)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, recording.tried[1].action)
        }
    }
}
