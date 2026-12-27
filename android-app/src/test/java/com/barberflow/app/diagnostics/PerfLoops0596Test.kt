package com.barberflow.app.diagnostics

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import androidx.room.Room
import androidx.room.invalidationTrackerFlow
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.lerEstadoRoboGuia
import com.barberflow.app.instalacao.readInstallationHealth
import com.barberflow.app.messaging.MessagingSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PerfLoops0596Test {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val safety = DiagnosticSafetySnapshot(true, false, false, true, true, false, 28, 1)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, false)
    }

    @After
    fun tearDown() {
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            clearLocalData()
            setListenerConnected(false)
        }
        db.close()
    }

    @Test
    fun `captureOutboxCounts matches capture on empty database`() = runBlocking {
        val counts = DiagnosticReport.captureOutboxCounts(db)
        val snapshot = DiagnosticReport.capture(db, safety)
        assertEquals(DiagnosticOutboxCounts(0, 0, 0, 0, 0, 0), counts)
        assertEquals(snapshot.outbox, counts)
        assertFalse(db.inTransaction())
    }

    @Test
    fun `captureOutboxCounts matches capture across allowlist and multiple unknown states`() = runBlocking {
        db.dao().saveClient(ClientEntity("c-1", "Cliente", "+5511999999999"))
        db.dao().insertAppointment(AppointmentEntity("a-1", "c-1", "p-1", "s-1", 1_000L, 2_000L, "CONFIRMED"))
        val states = listOf(
            "PENDING", "PENDING",
            "SENT", "SENT", "SENT",
            "FAILED",
            "UNCERTAIN", "UNCERTAIN", "UNCERTAIN", "UNCERTAIN",
            "CANCELLED", "CANCELLED",
            "",
            "pending",
            "PENDING ",
            "SENT\"},\"token\":\"injected",
            "token=unknown_secret_state",
        )
        states.forEachIndexed { index, state ->
            db.dao().enqueue(
                OutboxEntity(
                    id = "o-$index",
                    conversationId = "chat-secret",
                    body = "body-secret-$index",
                    deduplicationKey = "dedupe-$index",
                    state = state,
                ),
            )
        }

        val counts = DiagnosticReport.captureOutboxCounts(db)
        val snapshot = DiagnosticReport.capture(db, safety)

        assertEquals(
            DiagnosticOutboxCounts(pending = 2, sent = 3, failed = 1, uncertain = 4, cancelled = 2, unknown = 5),
            counts,
        )
        assertEquals(snapshot.outbox, counts)
        assertFalse(snapshot.toJson().contains("unknown_secret_state"))
        assertFalse(snapshot.toJson().contains("injected"))
        assertFalse(db.inTransaction())
    }

    @Test
    fun `captureOutboxCounts query plan uses index_outbox_state without table scan`() {
        val details = mutableListOf<String>()
        db.openHelper.readableDatabase
            .query("EXPLAIN QUERY PLAN SELECT state, COUNT(*) FROM outbox GROUP BY state")
            .use { cursor ->
                val detailColumn = cursor.getColumnIndex("detail").takeIf { it >= 0 } ?: 3
                while (cursor.moveToNext()) {
                    details += cursor.getString(detailColumn)
                }
            }
        assertTrue(
            "esperava uso de index_outbox_state no plano da query, mas veio: $details",
            details.any { it.contains("index_outbox_state") },
        )
    }

    @Test
    fun `readInstallationHealth returns outbox counts battery and dismissed warnings without activation init`() = runBlocking {
        db.dao().enqueue(OutboxEntity("u-1", "chat-1", "msg", "k-1", "UNCERTAIN"))
        db.dao().enqueue(OutboxEntity("p-1", "chat-1", "msg", "k-2", "PENDING"))
        db.dao().enqueue(OutboxEntity("x-1", "chat-1", "msg", "k-3", "CUSTOM_UNKNOWN"))
        MessagingSettings(context).recordDismissedConfirmationWarning(
            "A resposta para Ana já foi gravada na agenda, mas não foi enviada.",
            System.currentTimeMillis(),
        )
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)

        val health = readInstallationHealth(context, db)
        assertFalse(health.failed)
        assertEquals(false, health.batteryRestricted)
        assertEquals(1, health.dismissedConfirmations)
        assertEquals(
            DiagnosticOutboxCounts(pending = 1, sent = 0, failed = 0, uncertain = 1, cancelled = 0, unknown = 1),
            health.outbox,
        )
    }

    @Test
    fun `outbox invalidationTrackerFlow emits initial state and reacts to enqueue`() = runBlocking {
        val emitted = Collections.synchronizedList(mutableListOf<Set<String>>())
        val firstArrived = CompletableDeferred<Unit>()
        val secondArrived = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.IO) {
            db.invalidationTrackerFlow("outbox", emitInitialState = true).collect { tables ->
                emitted += tables
                if (emitted.size == 1) firstArrived.complete(Unit)
                if (emitted.size >= 2) secondArrived.complete(Unit)
            }
        }
        try {
            withTimeout(5_000L) {
                firstArrived.await()
                db.dao().enqueue(OutboxEntity("inv-1", "chat-1", "msg", "dedupe-inv-1", "UNCERTAIN"))
                secondArrived.await()
            }
            assertTrue("deve emitir estado inicial", emitted.isNotEmpty())
            assertTrue(
                "invalidação deve citar tabela outbox: $emitted",
                emitted.last().any { it.equals("outbox", ignoreCase = true) },
            )
        } finally {
            collector.cancel()
            collector.join()
        }
    }

    @Test
    fun `lerEstadoRoboGuia runs all IPC and preference reads off the caller thread and propagates cancellation`() = runBlocking {
        val caller = Thread.currentThread()
        val recorded = Collections.synchronizedList(mutableListOf<Pair<String, Thread>>())
        val spyContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSystemService(name: String): Any? {
                recorded += "systemService:$name" to Thread.currentThread()
                return super.getSystemService(name)
            }

            override fun getContentResolver(): ContentResolver {
                recorded += "contentResolver" to Thread.currentThread()
                return super.getContentResolver()
            }

            override fun getPackageManager(): PackageManager {
                recorded += "packageManager" to Thread.currentThread()
                return super.getPackageManager()
            }

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                recorded += "prefs:$name" to Thread.currentThread()
                return super.getSharedPreferences(name, mode)
            }
        }

        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = true
            }
        }
        shadowOf(context.packageManager).installPackage(info)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val settings = MessagingSettings(spyContext).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }

        recorded.clear()
        val snapshot = lerEstadoRoboGuia(spyContext, settings)

        assertTrue(snapshot.termoAceito)
        assertTrue(snapshot.notificacoesLiberadas)
        assertTrue(snapshot.servicoConectado)
        assertFalse(snapshot.pausado)
        assertTrue(snapshot.whatsappBusinessInstalado)
        assertTrue(snapshot.avisosLigados)

        val sources = recorded.map { it.first }.toSet()
        assertTrue("esperava chamada de NotificationManager: $sources", sources.any { it == "systemService:${Context.NOTIFICATION_SERVICE}" })
        assertTrue("esperava chamada de ContentResolver: $sources", sources.contains("contentResolver"))
        assertTrue("esperava chamada de PackageManager: $sources", sources.contains("packageManager"))
        assertTrue("esperava chamada de robot_watch prefs: $sources", sources.contains("prefs:robot_watch"))
        recorded.forEach { (source, thread) ->
            assertNotEquals("$source não pode rodar na thread chamadora", caller, thread)
            assertTrue("$source deve rodar em Dispatchers.IO, mas rodou em ${thread.name}", thread.name.contains("DefaultDispatcher"))
        }

        val cancelledJob = Job().apply { cancel() }
        try {
            withContext(cancelledJob) {
                lerEstadoRoboGuia(spyContext, settings)
            }
            fail("esperava CancellationException com job cancelado")
        } catch (_: CancellationException) {
            // esperado
        }
    }

    @Test
    fun `perf-d source contracts remove blind polling and use lifecycle-aware root collection`() {
        val moduleDir = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val operational = File(moduleDir, "src/main/java/com/barberflow/app/OperationalApp.kt").readText().replace("\r\n", "\n")
        val funcionamento = File(moduleDir, "src/main/java/com/barberflow/app/instalacao/FuncionamentoScreen.kt").readText().replace("\r\n", "\n")
        val instalacaoComponents = File(moduleDir, "src/main/java/com/barberflow/app/instalacao/InstalacaoComponents.kt").readText().replace("\r\n", "\n")
        val diagnostic = File(moduleDir, "src/main/java/com/barberflow/app/diagnostics/DiagnosticReport.kt").readText().replace("\r\n", "\n")

        assertFalse("OperationalApp não deve manter onboardingStatusTick", operational.contains("onboardingStatusTick"))
        assertFalse("OperationalApp não deve manter polling de 1500ms no onboarding", operational.contains("delay(1500)"))
        assertEquals(
            "os 10 flows raiz do Room devem usar collectAsStateWithLifecycle STARTED",
            10,
            Regex("""\.collectAsStateWithLifecycle\(.*?minActiveState = Lifecycle\.State\.STARTED\)""").findAll(operational).count(),
        )
        assertFalse("FuncionamentoScreen não deve manter polling de 3s", funcionamento.contains("delay(3_000L)"))
        assertTrue(
            "FuncionamentoScreen deve observar outbox via invalidationTrackerFlow",
            funcionamento.contains("""db.invalidationTrackerFlow("outbox", emitInitialState = true)"""),
        )
        assertTrue(
            "readInstallationHealth deve usar DiagnosticReport.captureOutboxCounts(db)",
            instalacaoComponents.substringAfter("internal suspend fun readInstallationHealth(")
                .substringBefore("internal suspend fun readEtapasPendentes(")
                .contains("DiagnosticReport.captureOutboxCounts(db)"),
        )
        assertFalse(
            "captureOutboxCounts não deve abrir withTransaction",
            diagnostic.substringAfter("suspend fun captureOutboxCounts(")
                .substringBefore("suspend fun capture(")
                .contains("withTransaction"),
        )
    }
}
