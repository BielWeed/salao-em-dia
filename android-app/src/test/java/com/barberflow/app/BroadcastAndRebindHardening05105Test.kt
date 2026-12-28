package com.barberflow.app

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.ReturnToRobotReceiver
import com.barberflow.app.update.ManifestReading
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateCheckReceiver
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BroadcastAndRebindHardening05105Test {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val notifications: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val updateStore: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(app)
    private val listenerComponent: String
        get() = "${app.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
    private val chatAna = "wa:" + "a".repeat(64)
    private val chatBia = "wa:" + "b".repeat(64)
    private val dbName = "broadcast-rebind-hardening-05105-test.db"
    private val nowMs = 1_800_000_000_000L

    private lateinit var testConfig: UpdateConfiguration
    private lateinit var db: AppDatabase

    private fun grantListener(granted: Boolean) {
        Settings.Secure.putString(
            app.contentResolver,
            "enabled_notification_listeners",
            if (granted) listenerComponent else "",
        )
    }

    private fun updateNotification(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    private fun sampleUpdate(versionCode: Int = BuildConfig.VERSION_CODE + 1): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.105",
        downloadUrl = "https://updates.example.test/salao-$versionCode.apk",
        sha256 = "b".repeat(64),
        expiresAt = nowMs + 30L * 86_400_000L,
    )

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

    @Before
    fun setUp() {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        AppStartup.resetForTest()
        ReturnToRobotReceiver.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()

        app.deleteDatabase(dbName)
        db = Room.databaseBuilder(app, AppDatabase::class.java, dbName).build()
        ReturnToRobotReceiver.databaseProvider = { db }

        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        notifications.cancelAll()

        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { BuildConfig.VERSION_CODE }

        MessagingSettings(app).setListenerConnected(false)
        grantListener(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        AppStartup.resetForTest()
        ReturnToRobotReceiver.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        notifications.cancelAll()
        MessagingSettings(app).setListenerConnected(false)
        grantListener(false)
        if (::db.isInitialized) runCatching { db.close() }
        app.deleteDatabase(dbName)
        ShadowLog.clear()
    }

    // ---------- AppStartup: cooldown de rebindListenerIfDisconnected ----------

    @Test(timeout = 30_000)
    fun `rebindListenerIfDisconnected coalesces within 2000ms and allows rebind at 2000ms`() {
        var elapsedNow = 0L
        val calls = AtomicInteger(0)
        AppStartup.elapsedClock = { elapsedNow }
        AppStartup.listenerRebinder = { calls.incrementAndGet() }

        // Primeira chamada logo após boot (elapsed = 0L) precisa rodar mesmo com relógio em zero.
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(1, calls.get())

        // Dentro da janela (< 2_000ms): coalescida.
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(1, calls.get())

        elapsedNow = AppStartup.RESUME_REBIND_COOLDOWN_MS - 1L
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(1, calls.get())

        // No limite exato (>= 2_000ms): liberada novamente.
        elapsedNow = AppStartup.RESUME_REBIND_COOLDOWN_MS
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(2, calls.get())

        elapsedNow = AppStartup.RESUME_REBIND_COOLDOWN_MS * 2L - 1L
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(2, calls.get())

        // Se o relógio voltar para trás (nowElapsed < lastElapsed), não fica preso em cooldown.
        elapsedNow = 500L
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(3, calls.get())

        // O carimbo de cooldown é registrado ao concluir rebindListener (não antes).
        elapsedNow = 5_000L
        AppStartup.listenerRebinder = {
            calls.incrementAndGet()
            elapsedNow = 5_500L
        }
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(4, calls.get())

        elapsedNow = 7_499L
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(4, calls.get())

        elapsedNow = 7_500L
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(5, calls.get())
    }

    @Test(timeout = 30_000)
    fun `rebindListenerIfDisconnected allows immediate retry when rebindListener throws`() {
        val elapsedNow = 10_000L
        val calls = AtomicInteger(0)
        val shouldFail = AtomicBoolean(true)
        AppStartup.elapsedClock = { elapsedNow }
        AppStartup.listenerRebinder = {
            calls.incrementAndGet()
            if (shouldFail.get()) throw IllegalStateException("falha transitoria no rebind")
        }

        val thrown = runCatching { AppStartup.rebindListenerIfDisconnected(app) }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(1, calls.get())

        // Retry imediato (0ms depois) precisa rodar porque a tentativa anterior lançou exceção.
        shouldFail.set(false)
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(2, calls.get())

        // Só após sucesso o cooldown entra em vigor.
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(2, calls.get())
    }

    @Test(timeout = 30_000)
    fun `recover repeated three times and direct rebindListener are unaffected by resume cooldown`() {
        val elapsedNow = 10_000L
        val calls = AtomicInteger(0)
        AppStartup.elapsedClock = { elapsedNow }
        AppStartup.listenerRebinder = { calls.incrementAndGet() }

        // Ativa o cooldown de ON_RESUME.
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(1, calls.get())
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(1, calls.get())

        // recover() 3x seguidas não é afetado pelo cooldown.
        AppStartup.recover(app)
        AppStartup.recover(app)
        AppStartup.recover(app)
        assertEquals(4, calls.get())

        // rebindListener() direto também não é afetado pelo cooldown.
        AppStartup.rebindListener(app)
        AppStartup.rebindListener(app)
        assertEquals(6, calls.get())

        // O cooldown de rebindListenerIfDisconnected continua ativo até resetForTest().
        assertFalse(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(6, calls.get())

        AppStartup.resetForTest()
        AppStartup.elapsedClock = { elapsedNow }
        AppStartup.listenerRebinder = { calls.incrementAndGet() }
        assertTrue(AppStartup.rebindListenerIfDisconnected(app))
        assertEquals(7, calls.get())
    }

    @Test(timeout = 30_000)
    fun `concurrent rebindListenerIfDisconnected from AppEntry and ClientesScreen invokes rebindListener once`() {
        val elapsedNow = 20_000L
        val calls = AtomicInteger(0)
        val enteredRebind = CountDownLatch(1)
        val releaseRebind = CountDownLatch(1)
        val appEntryResult = AtomicReference<Boolean?>(null)
        val clientesResult = AtomicReference<Boolean?>(null)
        val failure = AtomicReference<Throwable?>(null)
        var tAppEntry: Thread? = null
        var tClientes: Thread? = null

        AppStartup.elapsedClock = { elapsedNow }
        AppStartup.listenerRebinder = {
            calls.incrementAndGet()
            enteredRebind.countDown()
            check(releaseRebind.await(5, TimeUnit.SECONDS)) { "tempo esgotado aguardando liberação do rebind" }
        }

        try {
            tAppEntry = Thread {
                runCatching { appEntryResult.set(AppStartup.rebindListenerIfDisconnected(app)) }
                    .onFailure { failure.compareAndSet(null, it) }
            }.apply { start() }
            assertTrue("primeira thread não entrou no rebind a tempo", enteredRebind.await(5, TimeUnit.SECONDS))

            tClientes = Thread {
                runCatching { clientesResult.set(AppStartup.rebindListenerIfDisconnected(app)) }
                    .onFailure { failure.compareAndSet(null, it) }
            }.apply { start() }

            val blockedDeadline = System.currentTimeMillis() + 2_000L
            while (tClientes.state != Thread.State.BLOCKED && System.currentTimeMillis() < blockedDeadline) {
                Thread.sleep(10)
            }
            assertEquals("segunda thread precisa aguardar em rebindLock", Thread.State.BLOCKED, tClientes.state)

            releaseRebind.countDown()
            tAppEntry.join(5_000L)
            tClientes.join(5_000L)
            failure.get()?.let { throw it }

            assertEquals(true, appEntryResult.get())
            assertEquals(false, clientesResult.get())
            assertEquals("duas chamadas concorrentes em ON_RESUME devem religar apenas uma vez", 1, calls.get())
        } finally {
            releaseRebind.countDown()
            runCatching { tAppEntry?.join(5_000L) }
            runCatching { tClientes?.join(5_000L) }
        }
    }

    // ---------- ReturnToRobotReceiver: orçamento de goAsync() ----------

    @Test(timeout = 30_000)
    fun `ReturnToRobotReceiver skips database and finishes PendingResult once when queue wait reaches 8000ms`() {
        var elapsedNow = 10_000L
        val dbOpened = AtomicBoolean(false)
        val queued = mutableListOf<Runnable>()
        ReturnToRobotReceiver.elapsedClock = { elapsedNow }
        ReturnToRobotReceiver.databaseProvider = {
            dbOpened.set(true)
            db
        }
        ReturnToRobotReceiver.background = { task -> queued += task }

        // Caso 1: espera exata de 8_000ms na fila -> remainingTimeoutMs == 0L.
        val receiverExact = ReturnToRobotReceiver()
        val pendingExact = newPendingResult()
        attachPendingResult(receiverExact, pendingExact)
        receiverExact.onReceive(app, ReturnToRobotReceiver.intentFor(app, chatAna))
        assertTrue(shadowOf(receiverExact).wentAsync())
        assertEquals(1, queued.size)
        assertFalse(isPendingFinished(pendingExact))

        elapsedNow = 18_000L
        queued.removeAt(0).run()

        assertFalse("não deve abrir banco quando espera na fila atingiu 8000ms", dbOpened.get())
        assertTrue("PendingResult precisa ser finalizado exatamente uma vez", isPendingFinished(pendingExact))
        val exactWarnings = ShadowLog.getLogsForTag("ReturnToRobotReceiver")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue(
            "esperava aviso de tempo esgotado; logs=$exactWarnings",
            exactWarnings.contains("devolução ao robô demorou demais"),
        )

        // Caso 2: espera acima de 8_000ms na fila -> remainingTimeoutMs < 0L.
        ShadowLog.clear()
        elapsedNow = 30_000L
        val receiverOver = ReturnToRobotReceiver()
        val pendingOver = newPendingResult()
        attachPendingResult(receiverOver, pendingOver)
        receiverOver.onReceive(app, ReturnToRobotReceiver.intentFor(app, chatBia))
        assertEquals(1, queued.size)

        elapsedNow = 42_000L
        queued.removeAt(0).run()

        assertFalse("não deve abrir banco quando espera na fila passou de 8000ms", dbOpened.get())
        assertTrue("PendingResult precisa ser finalizado quando orçamento fica negativo", isPendingFinished(pendingOver))
    }

    @Test(timeout = 30_000)
    fun `ReturnToRobotReceiver cancels within remaining 150ms budget and finishes PendingResult`() {
        var elapsedNow = 10_000L
        val dbOpened = AtomicBoolean(false)
        val queued = mutableListOf<Runnable>()
        ReturnToRobotReceiver.elapsedClock = { elapsedNow }
        ReturnToRobotReceiver.databaseProvider = {
            dbOpened.set(true)
            db
        }
        ReturnToRobotReceiver.background = { task -> queued += task }

        val receiver = ReturnToRobotReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        receiver.onReceive(app, ReturnToRobotReceiver.intentFor(app, chatAna))
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(1, queued.size)

        // 7_850ms gastos na fila -> sobram 150ms de orçamento para withTimeout.
        elapsedNow = 17_850L
        val lockOwner = Any()
        runBlocking { DataMaintenanceLock.processingMutex.lock(lockOwner) }
        try {
            val startNanos = System.nanoTime()
            queued.removeAt(0).run()
            val wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertTrue("com 150ms restantes ainda deve tentar abrir o banco", dbOpened.get())
            assertTrue(
                "withTimeout deve cancelar usando o saldo restante de 150ms, não 8000ms (wallMs=$wallMs)",
                wallMs < 3_000L,
            )
            assertTrue("PendingResult deve ser finalizado após timeout", isPendingFinished(pending))
            val warnings = ShadowLog.getLogsForTag("ReturnToRobotReceiver")
                .filter { it.type == Log.WARN }
                .mapNotNull { it.msg }
            assertTrue(
                "esperava aviso de timeout no ReturnToRobotReceiver; logs=$warnings",
                warnings.contains("devolução ao robô demorou demais"),
            )
        } finally {
            DataMaintenanceLock.processingMutex.unlock(lockOwner)
        }
    }

    // ---------- UpdateCheckReceiver: orçamento de goAsync() ----------

    @Test(timeout = 30_000)
    fun `UpdateCheckReceiver skips fetch without timeout diagnostic and finishes PendingResult when queue wait reaches 7500ms`() {
        var elapsedNow = 10_000L
        val fetches = AtomicInteger(0)
        val queued = mutableListOf<Runnable>()
        UpdateBackgroundCheck.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.alarmBackground = { task -> queued += task }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            fetches.incrementAndGet()
            ManifestReading(sampleUpdate(), nowMs)
        }

        val receiver = UpdateCheckReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        receiver.onReceive(app, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(1, queued.size)
        assertFalse(isPendingFinished(pending))

        // Fila consumiu todo SAFE_RECEIVER_BUDGET_MS (7_500ms) -> maxTimeoutMs == 0L.
        elapsedNow = 10_000L + UpdateBackgroundCheck.SAFE_RECEIVER_BUDGET_MS
        queued.removeAt(0).run()

        assertEquals("não deve disparar fetch quando a fila consumiu 7500ms", 0, fetches.get())
        assertNull("não deve gravar diagnóstico falso de timeout", updateStore.readLastBackgroundDiagnostic())
        assertNull(updateNotification())
        assertTrue("PendingResult deve ser finalizado", isPendingFinished(pending))
    }

    @Test(timeout = 30_000)
    fun `UpdateCheckReceiver caps runIfDue to remaining 200ms budget without hanging`() {
        var elapsedNow = 10_000L
        val fetches = AtomicInteger(0)
        val queued = mutableListOf<Runnable>()
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        UpdateBackgroundCheck.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.alarmBackground = { task -> queued += task }
        UpdateBackgroundCheck.fetchTimeoutMs = UpdateBackgroundCheck.HARD_TIMEOUT_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            fetches.incrementAndGet()
            try {
                release.await(10, TimeUnit.SECONDS)
            } finally {
                exited.countDown()
            }
            ManifestReading(null, nowMs)
        }

        val receiver = UpdateCheckReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        receiver.onReceive(app, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(1, queued.size)

        // 7_300ms gastos na fila -> sobram 200ms de SAFE_RECEIVER_BUDGET_MS (7_500ms).
        elapsedNow = 10_000L + UpdateBackgroundCheck.SAFE_RECEIVER_BUDGET_MS - 200L
        try {
            val startNanos = System.nanoTime()
            queued.removeAt(0).run()
            val wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertEquals(1, fetches.get())
            assertTrue(
                "runIfDue deve respeitar o saldo restante de 200ms sem travar (wallMs=$wallMs)",
                wallMs < 3_000L,
            )
            assertEquals("timeout", updateStore.readLastBackgroundDiagnostic())
            assertTrue("PendingResult deve ser finalizado após timeout", isPendingFinished(pending))
        } finally {
            release.countDown()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 30_000)
    fun `UpdateCheckReceiver runs normally and notifies when queue wait is 0ms`() {
        val elapsedNow = 10_000L
        val fetches = AtomicInteger(0)
        val queued = mutableListOf<Runnable>()
        val candidate = sampleUpdate()
        UpdateBackgroundCheck.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.alarmBackground = { task -> queued += task }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            fetches.incrementAndGet()
            ManifestReading(candidate, nowMs)
        }

        val receiver = UpdateCheckReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        receiver.onReceive(app, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(1, queued.size)
        assertFalse(isPendingFinished(pending))

        // 0ms de fila -> orçamento total (limitado a HARD_TIMEOUT_MS), executa e notifica normalmente.
        queued.removeAt(0).run()

        assertEquals(1, fetches.get())
        assertEquals(candidate.versionCode, updateStore.readLastNotifiedVersionCode())
        assertEquals("available:${candidate.versionCode}", updateStore.readLastBackgroundDiagnostic())
        assertNotNull("com 0ms de fila deve notificar a atualização normalmente", updateNotification())
        assertTrue("PendingResult deve ser finalizado", isPendingFinished(pending))
    }
}
