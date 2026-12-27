package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.provider.Settings
import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.conversation.ConversationMenuDao
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BarberDao
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientesDao
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessageTemplateDao
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateCheckState
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import com.barberflow.licensing.DeviceCode
import java.lang.reflect.Proxy
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Regressões de cancelamento de corrotina em `readRobotStatus` e `openPermissionSettingsFromUi` (0.5.88-Q). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoroutineCancellationFixes0588Test {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var app: Application
    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", app.packageName)
        val keys = TestKeys(temporary.newFolder("vault"))
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
        )
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(app).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        UpdateRuntime.resetForTest()
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
    }

    @After
    fun tearDown() {
        UpdateRuntime.resetForTest()
        app.getSystemService(NotificationManager::class.java)?.cancelAll()
        ActivationRuntime.resetForTest()
        MessagingSettings(app).setListenerConnected(false)
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun sampleUpdate(versionCode: Int = BuildConfig.VERSION_CODE + 1): VerifiedUpdate =
        VerifiedUpdate(
            versionCode = versionCode,
            versionName = "0.5.99",
            downloadUrl = "https://updates.example.test/v$versionCode.apk",
            sha256 = "a".repeat(64),
            expiresAt = nowMs + 86_400_000L,
        )

    private fun fakeAppDatabase(
        onSettingsValue: () -> BotSettingsEntity?,
        onCountQuery: () -> Unit,
    ): AppDatabase {
        val dao = Proxy.newProxyInstance(
            BarberDao::class.java.classLoader,
            arrayOf(BarberDao::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "settingsValue" -> onSettingsValue()
                "allMessagingBindings" -> {
                    onCountQuery()
                    emptyList<MessagingBindingEntity>()
                }
                "allConversations" -> {
                    onCountQuery()
                    emptyList<ConversationSessionEntity>()
                }
                "toString" -> "FakeBarberDao"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> throw UnsupportedOperationException("Método inesperado no fake BarberDao: ${method.name}")
            }
        } as BarberDao
        return object : AppDatabase() {
            override fun dao(): BarberDao = dao
            override fun menus(): ConversationMenuDao = throw UnsupportedOperationException("unused")
            override fun templates(): MessageTemplateDao = throw UnsupportedOperationException("unused")
            override fun clientesDao(): ClientesDao = throw UnsupportedOperationException("unused")
            override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper =
                throw UnsupportedOperationException("unused")
            override fun createInvalidationTracker(): InvalidationTracker =
                InvalidationTracker(this, "bot_settings")
            override fun clearAllTables() = Unit
        }
    }

    private fun wrapPrefsEditor(
        editor: SharedPreferences.Editor,
        onRemove: (String?) -> Unit = {},
        onBeforeApply: () -> Unit = {},
        onAfterApply: () -> Unit = {},
    ): SharedPreferences.Editor = object : SharedPreferences.Editor by editor {
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
            apply { editor.putLong(key, value) }
        override fun putString(key: String?, value: String?): SharedPreferences.Editor =
            apply { editor.putString(key, value) }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
            apply { editor.putBoolean(key, value) }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
            apply { editor.putInt(key, value) }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
            apply { editor.putFloat(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
            apply { editor.putStringSet(key, values) }
        override fun clear(): SharedPreferences.Editor =
            apply { editor.clear() }
        override fun remove(key: String?): SharedPreferences.Editor =
            apply {
                onRemove(key)
                editor.remove(key)
            }
        override fun apply() {
            onBeforeApply()
            editor.apply()
            onAfterApply()
        }
        override fun commit(): Boolean {
            onBeforeApply()
            return editor.commit().also { onAfterApply() }
        }
    }

    @Test(timeout = 30_000)
    fun `readRobotStatus rethrows CancellationException when cancelled during NonCancellable deliverSignal without querying Room`() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessagingSettings(app).pauseForGlobalHourlyLimit()

        val enteredDeliverSignal = CountDownLatch(1)
        val proceedDeliverSignal = CountDownLatch(1)
        val deliverUnblocked = AtomicBoolean(false)
        val hookFired = AtomicBoolean(false)
        val alertKindWritten = AtomicBoolean(false)
        val readsAfterAlertWrite = AtomicInteger(0)
        val roomCountQueries = AtomicInteger(0)
        val outcome = AtomicReference<Throwable?>(null)
        val completed = CountDownLatch(1)

        val realWatchPrefs = app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
        val hookedWatchPrefs = object : SharedPreferences by realWatchPrefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "alert_active_kind") {
                    if (alertKindWritten.get()) {
                        readsAfterAlertWrite.incrementAndGet()
                    }
                    if (hookFired.compareAndSet(false, true)) {
                        enteredDeliverSignal.countDown()
                        deliverUnblocked.set(proceedDeliverSignal.await(5, TimeUnit.SECONDS))
                    }
                }
                return realWatchPrefs.getString(key, defValue)
            }

            override fun edit(): SharedPreferences.Editor {
                val inner = realWatchPrefs.edit()
                var wroteKind = false
                return object : SharedPreferences.Editor by inner {
                    override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                        apply { inner.putLong(key, value) }
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                        apply {
                            if (key == "alert_active_kind" && value != null) wroteKind = true
                            inner.putString(key, value)
                        }
                    override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                        apply { inner.putBoolean(key, value) }
                    override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                        apply { inner.putInt(key, value) }
                    override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                        apply { inner.putFloat(key, value) }
                    override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                        apply { inner.putStringSet(key, values) }
                    override fun clear(): SharedPreferences.Editor = apply { inner.clear() }
                    override fun remove(key: String?): SharedPreferences.Editor = apply { inner.remove(key) }
                    override fun apply() {
                        inner.apply()
                        if (wroteKind) alertKindWritten.set(true)
                    }
                    override fun commit(): Boolean = inner.commit().also {
                        if (it && wroteKind) alertKindWritten.set(true)
                    }
                }
            }
        }
        val hookedContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == "robot_watch") hookedWatchPrefs else super.getSharedPreferences(name, mode)
        }
        val fakeDb = fakeAppDatabase(
            onSettingsValue = { BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo") },
            onCountQuery = { roomCountQueries.incrementAndGet() },
        )

        val job = CoroutineScope(Dispatchers.Default).launch {
            try {
                readRobotStatus(hookedContext, fakeDb)
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }
        job.invokeOnCompletion { completed.countDown() }

        try {
            assertTrue("deliverSignal deve entrar em NonCancellable", enteredDeliverSignal.await(5, TimeUnit.SECONDS))
            job.cancel()
            proceedDeliverSignal.countDown()
            assertTrue("readRobotStatus deve concluir após cancelamento", completed.await(5, TimeUnit.SECONDS))
        } finally {
            proceedDeliverSignal.countDown()
            job.cancel()
        }

        assertTrue("hook de deliverSignal deve ter sido liberado", deliverUnblocked.get())
        assertTrue("CancellationException deve ser relançada", outcome.get() is CancellationException)
        assertEquals(
            "deliverSignal dentro de NonCancellable deve concluir entrega antes do cancelamento",
            RobotAlertKind.PAUSA_HORA.name,
            RobotWatchState(app).activeAlertKind,
        )
        val manager = app.getSystemService(NotificationManager::class.java)
        assertNotNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
        assertEquals("clearActivationAlert/clearIfRunning não devem rodar após cancelamento", 0, readsAfterAlertWrite.get())
        assertEquals("consultas Room de contagem não devem rodar em corrotina cancelada", 0, roomCountQueries.get())
    }

    @Test(timeout = 30_000)
    fun `readRobotStatus rethrows CancellationException thrown by resolveStoreTimeZone without querying Room`() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessagingSettings(app).pauseForGlobalHourlyLimit()

        val zoneCancelled = CancellationException("zone cancelled")
        val roomCountQueries = AtomicInteger(0)
        val outcome = AtomicReference<Throwable?>(null)
        val completed = CountDownLatch(1)
        val fakeDb = fakeAppDatabase(
            onSettingsValue = { throw zoneCancelled },
            onCountQuery = { roomCountQueries.incrementAndGet() },
        )

        val job = CoroutineScope(Dispatchers.Default).launch {
            try {
                readRobotStatus(app, fakeDb)
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }
        job.invokeOnCompletion { completed.countDown() }

        try {
            assertTrue("readRobotStatus deve concluir propagando CancellationException", completed.await(5, TimeUnit.SECONDS))
        } finally {
            job.cancel()
        }

        val actual = requireNotNull(outcome.get())
        assertTrue(
            "CancellationException de resolveStoreTimeZone não pode ser engolida",
            actual is CancellationException &&
                actual.message == zoneCancelled.message &&
                (actual === zoneCancelled || actual.cause === zoneCancelled),
        )
        assertEquals("consultas Room de contagem não devem rodar após cancelamento", 0, roomCountQueries.get())
        assertNull("alerta não deve ser entregue após cancelamento na leitura de fuso", RobotWatchState(app).activeAlertKind)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
    }

    @Test(timeout = 30_000)
    fun `openPermissionSettingsFromUi preserves primary error and completes rollback when cancelled during IO rollback`() {
        val update = sampleUpdate()
        val primaryError = IllegalStateException("opener exploded")
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.permissionSettingsOpener = { throw primaryError }
        UpdateRuntime.setAvailableUpdateForTest(update)
        UpdateRuntime.startUpdate(app, update)
        assertEquals(UpdateCheckState.NeedsPermission(update), UpdateRuntime.state.value)

        val enteredRollback = CountDownLatch(1)
        val proceedRollback = CountDownLatch(1)
        val rollbackHookFired = AtomicBoolean(false)
        val rollbackUnblocked = AtomicBoolean(false)
        val rollbackApplied = AtomicBoolean(false)
        val outcome = AtomicReference<Throwable?>(null)

        val realUpdatePrefs = app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
        val hookedUpdatePrefs = object : SharedPreferences by realUpdatePrefs {
            override fun edit(): SharedPreferences.Editor {
                var removingPending = false
                val inner = realUpdatePrefs.edit()
                return wrapPrefsEditor(
                    editor = inner,
                    onRemove = { key ->
                        if (key == SharedPrefsUpdateCheckStore.KEY_PENDING_PERMISSION_VERSION_CODE) {
                            removingPending = true
                        }
                    },
                    onBeforeApply = {
                        if (removingPending && rollbackHookFired.compareAndSet(false, true)) {
                            enteredRollback.countDown()
                            rollbackUnblocked.set(proceedRollback.await(5, TimeUnit.SECONDS))
                        }
                    },
                    onAfterApply = {
                        if (removingPending) rollbackApplied.set(true)
                    },
                )
            }
        }
        val hookedContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == SharedPrefsUpdateCheckStore.PREFS_NAME) hookedUpdatePrefs else super.getSharedPreferences(name, mode)
        }

        val job = CoroutineScope(Dispatchers.Default).launch {
            try {
                UpdateRuntime.openPermissionSettingsFromUi(hookedContext)
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }

        try {
            val enterDeadline = System.currentTimeMillis() + 5_000L
            while (enteredRollback.count > 0L && System.currentTimeMillis() < enterDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                enteredRollback.await(5, TimeUnit.MILLISECONDS)
            }
            assertEquals("rollbackPermissionSettings deve ter iniciado em IO", 0L, enteredRollback.count)

            job.cancel()
            proceedRollback.countDown()

            val finishDeadline = System.currentTimeMillis() + 5_000L
            while (!job.isCompleted && System.currentTimeMillis() < finishDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
        } finally {
            proceedRollback.countDown()
            job.cancel()
        }

        assertTrue("openPermissionSettingsFromUi deve finalizar após cancelamento", job.isCompleted)
        assertTrue("hook de rollback deve ter sido liberado", rollbackUnblocked.get())
        assertTrue("rollbackPermissionSettings deve concluir apply()", rollbackApplied.get())
        val actual = requireNotNull(outcome.get())
        assertTrue(
            "erro primário não pode ser sobrescrito por CancellationException ao voltar de IO",
            actual is IllegalStateException &&
                actual.message == primaryError.message &&
                (actual === primaryError || actual.cause === primaryError),
        )
        assertTrue(
            "CancellationException do retorno de IO deve ficar registrada em suppressed",
            actual.suppressed.any { it is CancellationException },
        )
        assertNull(
            "pending_permission_return deve ser removido pelo rollback",
            SharedPrefsUpdateCheckStore(app).readPendingPermissionReturn(),
        )
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )
    }

    @Test(timeout = 30_000)
    fun `openPermissionSettingsFromUi rethrows primary error without suppressed CancellationException when not cancelled`() {
        val update = sampleUpdate()
        val primaryError = IllegalStateException("opener failed cleanly")
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.permissionSettingsOpener = { throw primaryError }
        UpdateRuntime.setAvailableUpdateForTest(update)
        UpdateRuntime.startUpdate(app, update)

        val outcome = AtomicReference<Throwable?>(null)
        val job = CoroutineScope(Dispatchers.Default).launch {
            try {
                UpdateRuntime.openPermissionSettingsFromUi(app)
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }

        try {
            val finishDeadline = System.currentTimeMillis() + 5_000L
            while (!job.isCompleted && System.currentTimeMillis() < finishDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
        } finally {
            job.cancel()
        }

        assertTrue(job.isCompleted)
        val actual = requireNotNull(outcome.get())
        assertTrue(
            "erro primário deve ser relançado preservando tipo, mensagem e causa original",
            actual is IllegalStateException &&
                actual.message == primaryError.message &&
                (actual === primaryError || actual.cause === primaryError),
        )
        assertFalse(
            "sem cancelamento externo não deve haver CancellationException suprimida",
            actual.suppressed.any { it is CancellationException },
        )
        assertNull(SharedPrefsUpdateCheckStore(app).readPendingPermissionReturn())
    }
}
