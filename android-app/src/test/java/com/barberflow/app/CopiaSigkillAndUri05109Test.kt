package com.barberflow.app

import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.messaging.BrokenDisk
import com.barberflow.app.messaging.FileDispatcherCacheStore
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.OperationalNotificationParser
import com.barberflow.app.messaging.ResultadoRobo
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.WhatsAppNotificationService
import com.barberflow.app.messaging.diskBoolean
import com.barberflow.app.messaging.ligarRobo
import com.barberflow.app.messaging.robotLicenseProvider
import com.barberflow.app.messaging.sharedPrefsDiskText
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.InstalacaoItemScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FilePickerGuard
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.fakeAppData
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.licensing.DeviceCode
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regressões do lote 0.5.109 (Cópia de segurança: SIGKILL pós-commit, reconciliação no boot e no
 * ouvinte/processador, descarte de URI ao sair da tela e bloqueio de Voltar com seletor aberto).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class CopiaSigkillAndUri05109Test : ClientesHarness() {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val encaixePrefs get() = context.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
    private val robotPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val avisoPrefs get() = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)
    private val marcaPrefs get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private var db: AppDatabase? = null

    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso

    @Before
    fun prepararCopiaTest() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("completed", true)
            .commit()
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        AvisoLimpezaPosDano.resetMemoryForTest()
    }

    @After
    fun limparCopiaTest() {
        // Destrói a Activity antes de fechar o banco para encerrar coletas de Flow sem corrida.
        fechaHarness()
        db?.close()
        db = null
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        AvisoLimpezaPosDano.resetMemoryForTest()
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun openFileDb(): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
            .openHelperFactory(BancoDanificado.fabrica)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun installSentinelAuditTrigger(target: AppDatabase) {
        val writable = target.openHelper.writableDatabase
        writable.execSQL("CREATE TABLE auditoria_sentinela (eventKey TEXT NOT NULL, receivedAt INTEGER NOT NULL)")
        writable.execSQL(
            "CREATE TRIGGER trg_auditoria_sentinela AFTER INSERT ON inbound_events " +
                "BEGIN INSERT INTO auditoria_sentinela(eventKey, receivedAt) VALUES (NEW.eventKey, NEW.receivedAt); END",
        )
    }

    private fun auditedSentinelCode(target: AppDatabase): Long? =
        target.openHelper.writableDatabase
            .query(
                "SELECT receivedAt FROM auditoria_sentinela WHERE eventKey = ? ORDER BY rowid DESC LIMIT 1",
                arrayOf<Any>(CopiaLimpezaPendente.CHAVE_SENTINELA),
            )
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun seedMinimalData(target: AppDatabase, clientName: String = "Cliente Teste") = runBlocking {
        target.dao().saveService(ServiceEntity("svc-1", "Corte", 30, 5_000L))
        target.dao().saveProfessional(ProfessionalEntity("pro-1", "Ana"))
        target.dao().saveClient(ClientEntity("cli-1", clientName, "(11) 90000-0001"))
        target.dao().saveSettings(BotSettingsEntity(paused = true, timezone = "America/Sao_Paulo"))
    }

    private fun exportBackupFile(target: AppDatabase, encaixe: Boolean?, fileName: String = "copia.json"): Uri = runBlocking {
        when (encaixe) {
            true -> salvarPermitirEncaixe(context, true)
            false -> salvarPermitirEncaixe(context, false)
            null -> limparPermitirEncaixe(context)
        }
        val json = LocalDataTransfer(target).exportJson(context)
        val file = File(context.cacheDir, fileName)
        file.writeText(json, Charsets.UTF_8)
        Uri.fromFile(file)
    }

    private fun ligarRobo() {
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.paused = false
    }

    private fun findBackButton(): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar")
                }
        } ?: error("nenhum botão 'Voltar' encontrado; textos: ${texts()}")

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("$description; textos: ${texts()}", condition())
    }

    // 1. pruneOldInboundEvents preserva apenas o intervalo [copia_limpeza:, copia_limpeza;).
    @Test(timeout = 30_000)
    fun `pruneOldInboundEvents preserva prefixo copia_limpeza e remove limites fora da faixa`() = runBlocking {
        val database = openInMemoryDb()
        val dao = database.dao()
        val cutoff = 10L * 86_400_000L

        dao.insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, 0L))
        dao.insertEvent(InboundEventEntity("copia_limpeza:outra", 1L))
        dao.insertEvent(InboundEventEntity("copia_limpeza;fora", 0L))
        dao.insertEvent(InboundEventEntity("Copia_limpeza:pendente", 0L))
        dao.insertEvent(InboundEventEntity("evento-antigo", cutoff - 1L))
        dao.insertEvent(InboundEventEntity("evento-novo", cutoff))

        val deleted = dao.pruneOldInboundEvents(cutoff)

        assertEquals(3, deleted)
        assertEquals(0L, dao.inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
        assertEquals(1L, dao.inboundEventAt("copia_limpeza:outra"))
        assertNull(dao.inboundEventAt("copia_limpeza;fora"))
        assertNull(dao.inboundEventAt("Copia_limpeza:pendente"))
        assertNull(dao.inboundEventAt("evento-antigo"))
        assertEquals(cutoff, dao.inboundEventAt("evento-novo"))
        assertEquals(0, dao.pruneOldInboundEvents(cutoff))
    }

    // 2. Contrato de afterPreferencesAttempt em RestoreCompletion e eraseAllLocalData.
    @Test(timeout = 30_000)
    fun `afterPreferencesAttempt roda sob withMaintenance fora de undoPause sem alterar resultado e relanca cancelamento`() = runBlocking {
        val order = mutableListOf<String>()
        var activeInsideAfter: Boolean? = null
        var receivedCompletion: RestoreCompletion? = null
        var undoCalls = 0

        val ok = validateAndRestoreWithCompletion(
            prepare = { "ok" },
            pauseBeforeWrite = { order += "pause" },
            restore = {
                order += "restore"
                RestoreCompletion.COMPLETE
            },
            clearPreferences = { order += "clear" },
            undoPauseOnFailure = { undoCalls++ },
            afterPreferencesAttempt = { completion ->
                order += "after"
                activeInsideAfter = DataMaintenanceLock.isMaintenanceActive
                receivedCompletion = completion
                throw IllegalStateException("falha pos-preferencias")
            },
        )
        assertEquals(RestoreCompletion.COMPLETE, ok)
        assertEquals(listOf("pause", "restore", "clear", "after"), order)
        assertEquals(true, activeInsideAfter)
        assertEquals(RestoreCompletion.COMPLETE, receivedCompletion)
        assertEquals(0, undoCalls)

        val pending = eraseAllLocalData(
            pauseBeforeWrite = {},
            erase = { RestoreCompletion.COMPLETE },
            clearPreferences = { throw RuntimeException("disco cheio") },
            undoPauseOnFailure = { undoCalls++ },
            afterPreferencesAttempt = { completion ->
                receivedCompletion = completion
                activeInsideAfter = DataMaintenanceLock.isMaintenanceActive
                throw AssertionError("erro no pos-passo")
            },
        )
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, pending)
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, receivedCompletion)
        assertEquals(true, activeInsideAfter)
        assertEquals(0, undoCalls)

        var afterRanOnPreCommitFailure = false
        val preCommitFailure = runCatching {
            validateAndRestoreWithCompletion(
                prepare = { "ok" },
                pauseBeforeWrite = {},
                restore = { throw IllegalStateException("falha antes do commit") },
                clearPreferences = {},
                undoPauseOnFailure = { undoCalls++ },
                afterPreferencesAttempt = { afterRanOnPreCommitFailure = true },
            )
        }.exceptionOrNull()
        assertTrue(preCommitFailure is IllegalStateException)
        assertFalse(afterRanOnPreCommitFailure)
        assertEquals(1, undoCalls)

        val cancel = CancellationException("cancelado no after")
        val rethrown = runCatching {
            eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { RestoreCompletion.COMPLETE },
                clearPreferences = {},
                afterPreferencesAttempt = { throw cancel },
            )
        }.exceptionOrNull()
        assertTrue(rethrown is CancellationException)
        assertEquals(cancel.message, rethrown?.message)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    // 3. Ciclo completo da sentinela em restoreBackupFromCopia e eraseAllLocalDataFromCopia.
    @Test(timeout = 30_000)
    fun `restoreBackupFromCopia e eraseAllLocalDataFromCopia gravam sentinela atomicamente e apagam ao concluir`() = runBlocking {
        val database = openInMemoryDb()
        seedMinimalData(database, "Cliente Inicial")
        val backupTrue = exportBackupFile(database, encaixe = true, fileName = "restore-true.json")
        installSentinelAuditTrigger(database)
        ligarRobo()

        val restoreResult = restoreBackupFromCopia(context, database, backupTrue)
        assertEquals(RestoreCompletion.COMPLETE, restoreResult)
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE, auditedSentinelCode(database))
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
        assertFalse(MessagingSettings(context).operationalEnabled)

        val invalidFile = File(context.cacheDir, "invalido.json").apply { writeText("nao-e-json") }
        ligarRobo()
        val failed = runCatching { restoreBackupFromCopia(context, database, Uri.fromFile(invalidFile)) }
        assertTrue(failed.exceptionOrNull() is BackupValidationException)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
        assertTrue("falha antes do commit deve desfazer pausa do robô", MessagingSettings(context).operationalEnabled)
        assertFalse(MessagingSettings(context).paused)

        val eraseResult = eraseAllLocalDataFromCopia(context, database)
        assertEquals(RestoreCompletion.COMPLETE, eraseResult)
        assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, auditedSentinelCode(database))
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
        assertFalse(MessagingSettings(context).operationalEnabled)
    }

    // 4. Expandida em chaves granulares quando preferencias pos-commit falham (PREFERENCES_CLEANUP_PENDING).
    @Test(timeout = 30_000)
    fun `restoreBackupFromCopia expande apenas pendencias restantes quando permitirEncaixe falha pos-commit`() = runBlocking {
        val database = openInMemoryDb()
        seedMinimalData(database, "Cliente Encaixe")
        val backupFalse = exportBackupFile(database, encaixe = false, fileName = "restore-false.json")
        salvarPermitirEncaixe(context, true)
        val discoEncaixe = BrokenDisk(encaixePrefs)
        discoEncaixe.breakIt()

        val result = try {
            restoreBackupFromCopia(context, database, backupFalse)
        } finally {
            discoEncaixe.heal()
        }

        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
        assertEquals(
            CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE,
            database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE),
        )
        assertNull(
            "clearLocalData() concluiu, entao copia_limpeza:robo nao pode ser criada",
            database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO),
        )
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
    }

    // 5. Reconciliacao de SIGKILL pos-commit de restore para codigos 1L (true), 2L (false) e 3L (null).
    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia aplica encaixe cutoff e limpeza do robo nos 3 codigos de restore`() = runBlocking {
        val database = openInMemoryDb()
        val fixedNow = 1_700_000_123_000L

        // TRUE (1L)
        limparPermitirEncaixe(context)
        ligarRobo()
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE))
        assertTrue(reconciliarLimpezaPendenteCopia(context, database) { fixedNow })
        assertTrue(encaixePrefs.contains("permitir_encaixe"))
        assertTrue(permitirEncaixe(context))
        assertEquals(fixedNow, RobotWatchState(context).activeOwnSpeechCutoff(fixedNow))
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
        assertNull(database.dao().settingsValue())

        // FALSE (2L)
        salvarPermitirEncaixe(context, true)
        ligarRobo()
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE))
        assertTrue(reconciliarLimpezaPendenteCopia(context, database) { fixedNow + 1_000L })
        assertTrue(encaixePrefs.contains("permitir_encaixe"))
        assertFalse(permitirEncaixe(context))
        assertEquals(fixedNow + 1_000L, RobotWatchState(context).activeOwnSpeechCutoff(fixedNow + 1_000L))
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))

        // NULL (3L)
        salvarPermitirEncaixe(context, false)
        ligarRobo()
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL))
        assertTrue(reconciliarLimpezaPendenteCopia(context, database) { fixedNow + 2_000L })
        assertFalse("sentinela null deve remover chave de permitir_encaixe", encaixePrefs.contains("permitir_encaixe"))
        assertTrue(permitirEncaixe(context))
        assertEquals(fixedNow + 2_000L, RobotWatchState(context).activeOwnSpeechCutoff(fixedNow + 2_000L))
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))

        // Idempotencia: segunda chamada nao refaz manutencao.
        val resets = AtomicInteger(0)
        val hook: () -> Unit = { resets.incrementAndGet() }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            assertFalse(reconciliarLimpezaPendenteCopia(context, database) { fixedNow + 3_000L })
            assertEquals(0, resets.get())
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }

    // 6. Reconciliacao de SIGKILL pos-commit de erase: apaga .danificado-*, limpa prefs, adota fuso fora do lock e sinaliza se arquivo ficar preso.
    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia de erase remove arquivos danificados e adota fuso fora de withMaintenance`() = runBlocking {
        val database = openFileDb()
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
        try {
            val savedFile = File(principal.parentFile, "barber-flow.db.danificado-1000").apply {
                parentFile!!.mkdirs()
                writeText("danificado")
            }
            val savedWal = File(principal.parentFile, "barber-flow.db.danificado-1000-wal").apply {
                writeText("danificado-wal")
            }
            salvarPermitirEncaixe(context, false)
            ligarRobo()
            val fixedNow = 1_700_000_500_000L
            database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))

            assertTrue(reconciliarLimpezaPendenteCopia(context, database) { fixedNow })

            assertFalse(savedFile.exists())
            assertFalse(savedWal.exists())
            assertFalse(encaixePrefs.contains("permitir_encaixe"))
            assertEquals(fixedNow, RobotWatchState(context).activeOwnSpeechCutoff(fixedNow))
            assertFalse(MessagingSettings(context).operationalEnabled)
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
            assertEquals("America/Manaus", database.dao().settingsValue()?.timezone)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // Pasta nao vazia com prefixo .danificado-* falha em delete() e gera aviso pendente.
            val presoDir = File(principal.parentFile, "barber-flow.db.danificado-2000")
            File(presoDir, "preso.txt").apply {
                parentFile!!.mkdirs()
                writeText("ocupado")
            }
            try {
                database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))
                assertTrue(reconciliarLimpezaPendenteCopia(context, database) { fixedNow + 1_000L })
                assertTrue(presoDir.exists())
                assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, AvisoLimpezaPosDano.ler(context))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
                assertNull(
                    "copia_limpeza:danificados deve sair mesmo com diretorio preso para evitar VACUUM em loop",
                    database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
                )
            } finally {
                presoDir.deleteRecursively()
            }
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    // 7. Guardas: sem sentinela (fast-path), BancoDanificado ativo, manutencao ativa, codigo desconhecido e corrida.
    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia respeita guardas de dano manutencao fast-path e codigo desconhecido`() = runBlocking {
        val database = openInMemoryDb()
        val resets = AtomicInteger(0)
        val hook: () -> Unit = { resets.incrementAndGet() }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            // BancoDanificado ativo (antes da 1a chamada a observar(), que faz cache em memoria): nao atua nem apaga a sentinela.
            val dano = DanoNoBanco(1234L, "barber-flow.db.danificado-1234")
            database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))
            assertTrue(marcaPrefs.edit().clear().putLong("hora", dano.hora).putString("arquivo", dano.arquivo).commit())
            assertEquals(dano, BancoDanificado.observar(context).value)
            assertFalse(reconciliarLimpezaPendenteCopia(context, database))
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
            assertTrue(BancoDanificado.tirar(context, dano))
            database.dao().deleteInboundEvent(CopiaLimpezaPendente.CHAVE_SENTINELA)

            // Fast-path sem sentinela: nao dispara maintenance hook.
            assertFalse(reconciliarLimpezaPendenteCopia(context, database))
            assertEquals(0, resets.get())

            // Sentinela presente durante manutencao ativa: nao atua nem apaga.
            database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = async(Dispatchers.IO) {
                DataMaintenanceLock.withMaintenance {
                    entered.complete(Unit)
                    release.await()
                }
            }
            entered.await()
            assertFalse(reconciliarLimpezaPendenteCopia(context, database))
            release.complete(Unit)
            holder.await()
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))

            // Codigo desconhecido: remove a sentinela sem limpar preferencias do robo nem disparar maintenanceReset.
            resets.set(0)
            ligarRobo()
            database.dao().deleteInboundEvent(CopiaLimpezaPendente.CHAVE_SENTINELA)
            database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, 99L))
            assertFalse(reconciliarLimpezaPendenteCopia(context, database))
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
            assertEquals("codigo desconhecido deve marcar banco intocado sem disparar reset", 0, resets.get())
            assertTrue(MessagingSettings(context).operationalEnabled)

            // Corrida: duas chamadas simultaneas executam a reconciliacao uma unica vez.
            database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE))
            val r1 = async(Dispatchers.IO) { reconciliarLimpezaPendenteCopia(context, database) }
            val r2 = async(Dispatchers.IO) { reconciliarLimpezaPendenteCopia(context, database) }
            val results = listOf(r1.await(), r2.await())
            assertEquals(1, results.count { it })
            assertEquals(1, results.count { !it })
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }

    // 8. AvisoLimpezaPosDano.versao incrementa apos commit() + OperationalApp exibe aviso com BrokenDisk(messaging_safety)
    //    e mantem sentinela quando ate dados_danificados_aviso falha ao gravar.
    @Test(timeout = 30_000)
    fun `AvisoLimpezaPosDano versao acorda OperationalApp apos commit e preserva sentinela quando aviso tambem falha`() {
        val database = openInMemoryDb()
        val initialVersion = AvisoLimpezaPosDano.versao.value
        val diskSawNoticeOnEmit = AtomicBoolean(false)
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                AvisoLimpezaPosDano.versao.first { it > initialVersion }
                diskSawNoticeOnEmit.set(sharedPrefsDiskText(avisoPrefs).contains(ERASE_PREFERENCES_CLEANUP_NOTICE))
            }
            assertTrue(AvisoLimpezaPosDano.guardar(context, ERASE_PREFERENCES_CLEANUP_NOTICE))
            job.join()
        }
        assertTrue("versao deve incrementar somente apos commit() no disco", diskSawNoticeOnEmit.get())
        assertTrue(AvisoLimpezaPosDano.limpar(context))

        // Falha ao limpar messaging_safety + aviso duravel gravado: OperationalApp observa versao, mostra banner e
        // mantem apenas copia_limpeza:robo para retry seletivo no proximo boot/recriacao.
        val discoRobot = BrokenDisk(robotPrefs)
        ligarRobo()
        runBlocking {
            database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))
        }
        discoRobot.breakIt()
        try {
            mostrar { OperationalApp(db = database) }
            awaitCondition("esperava OperationalApp exibir aviso de limpeza pendente") {
                texts().contains(ERASE_PREFERENCES_CLEANUP_NOTICE)
            }
            awaitCondition("esperava aviso consumido e apenas copia_limpeza:robo mantida") {
                !avisoPrefs.contains("aviso") &&
                    runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA) } == null &&
                    runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS) } == null &&
                    runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) } == null &&
                    runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF) } == null &&
                    runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) } == CopiaLimpezaPendente.SENTINELA_ERASE
            }
        } finally {
            discoRobot.heal()
            fechaHarness()
        }

        // Quando ate dados_danificados_aviso falha, apenas copia_limpeza:robo fica para retry no proximo boot.
        val discoAviso = BrokenDisk(avisoPrefs)
        discoRobot.breakIt()
        discoAviso.breakIt()
        try {
            runBlocking {
                database.dao().deleteInboundEvent(CopiaLimpezaPendente.CHAVE_ROBO)
                database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE))
                assertTrue(reconciliarLimpezaPendenteCopia(context, database))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
                assertEquals(
                    CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE,
                    database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO),
                )
            }
            assertEquals(RESTORE_PREFERENCES_CLEANUP_NOTICE, AvisoLimpezaPosDano.ler(context))
        } finally {
            discoAviso.heal()
            discoRobot.heal()
        }
    }

    // 8b. Regressao BLOQUEIA: apos PREFERENCES_CLEANUP_PENDING ou pendente pre-commit, religar robo e mudar encaixe
    //     nao sao revertidos pela proxima reconciliacao, e copia_limpeza:danificados segue sendo limpa.
    @Test(timeout = 30_000)
    fun `religar robo e mudar encaixe apos pendencia preservam estado vivo e ainda limpam danificados`() {
        val database = openFileDb()
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousCutoff = 1_700_000_000_000L
        val nowInstant = Instant.parse("2026-03-18T15:00:00Z")
        val vaultDir = File(context.cacheDir, "vault-copia-bloqueia").apply { mkdirs() }
        val keys = TestKeys(vaultDir)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { nowInstant }
        try {
            runBlocking { controller.initialize() }
            ActivationRuntime.setForTest(controller)
            val issued = keys.issuer(issuedAt = nowInstant).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            val waInfo = PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
            }
            shadowOf(context.packageManager).installPackage(waInfo)
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, _ -> }

            // Caso A: copia_limpeza:pendente (erase 0L) ainda nao expandida quando a dona aceita termo, liga robo e muda encaixe.
            val danificado1 = File(principal.parentFile, "barber-flow.db.danificado-1000").apply {
                parentFile!!.mkdirs()
                writeText("danificado-1")
            }
            runBlocking {
                salvarPermitirEncaixe(context, false)
                database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))
                val settings = MessagingSettings(context)
                settings.operationalEnabled = true
                settings.setListenerConnected(true)
                CopiaLimpezaPendente.dispensarPendenciaRobo(database)
                val res = ligarRobo(context, database)
                assertEquals(ResultadoRobo("Robô ligado.", aviso = false), res)
                assertTrue(RobotWatchState(context).recordOwnSpeechCutoff(previousCutoff))
                assertTrue(salvarPermitirEncaixe(context, true))
                CopiaLimpezaPendente.dispensarPendenciaEncaixe(database)

                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
                assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))

                assertTrue(reconciliarLimpezaPendenteCopia(context, database) { previousCutoff + 60_000L })

                assertTrue("robo religado pela dona nao pode ser apagado", MessagingSettings(context).operationalEnabled)
                assertFalse("robo religado pela dona nao pode ser pausado", MessagingSettings(context).paused)
                assertTrue("permitirEncaixe alterado pela dona deve ser preservado", permitirEncaixe(context))
                assertEquals(
                    "own_speech_cutoff_at nao pode avancar a forca apos religar robo",
                    previousCutoff,
                    RobotWatchState(context).activeOwnSpeechCutoff(previousCutoff + 60_000L),
                )
                assertFalse("arquivo .danificado-* pendente deve seguir sendo limpo", danificado1.exists())
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
            }

            // Caso B: eraseAllLocalDataFromCopia termina em PREFERENCES_CLEANUP_PENDING por falha em encaixe (clearLocalData OK)
            // mantendo o diretorio danificado2 preso durante erase() para garantir copia_limpeza:danificados pendente.
            val danificado2 = File(principal.parentFile, "barber-flow.db.danificado-2000")
            val danificado2Preso = File(danificado2, "preso.txt").apply {
                parentFile!!.mkdirs()
                writeText("preso")
            }
            seedMinimalData(database, "Cliente Erase")
            val discoEncaixe = BrokenDisk(encaixePrefs)
            discoEncaixe.breakIt()
            val eraseOutcome = try {
                runBlocking { eraseAllLocalDataFromCopia(context, database) }
            } finally {
                discoEncaixe.heal()
            }
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, eraseOutcome)
            runBlocking {
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
                assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
                assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))

                val settings = MessagingSettings(context)
                settings.operationalEnabled = true
                settings.setListenerConnected(true)
                assertEquals(ResultadoRobo("Robô ligado.", aviso = false), ligarRobo(context, database))
                assertTrue(salvarPermitirEncaixe(context, true))
                CopiaLimpezaPendente.dispensarPendenciaEncaixe(database)

                // Libera o arquivo interno para que a reconciliacao consiga remover o diretorio danificado2.
                assertTrue(danificado2Preso.delete())
                assertTrue(reconciliarLimpezaPendenteCopia(context, database) { previousCutoff + 120_000L })
                assertTrue(MessagingSettings(context).operationalEnabled)
                assertFalse(MessagingSettings(context).paused)
                assertTrue(permitirEncaixe(context))
                assertFalse(danificado2.exists())
                assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
            }
        } finally {
            ActivationRuntime.resetForTest()
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            MessagingSettings(context).setListenerConnected(false)
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
        }
    }

    // 8c. ANTES DE CRESCER: falha transitoria em messaging_safety mantem apenas copia_limpeza:robo e nao repete os demais passos.
    @Test(timeout = 30_000)
    fun `retry seletivo apos falha transitoria de messaging_safety executa apenas copia_limpeza_robo`() = runBlocking {
        val database = openFileDb()
        val t1 = 1_700_000_100_000L
        val t2 = t1 + 5_000L
        val danificado1 = File(principal.parentFile, "barber-flow.db.danificado-1000").apply {
            parentFile!!.mkdirs()
            writeText("antigo")
        }
        salvarPermitirEncaixe(context, false)
        ligarRobo()
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))

        val discoRobot = BrokenDisk(robotPrefs)
        discoRobot.breakIt()
        try {
            assertTrue(reconciliarLimpezaPendenteCopia(context, database) { t1 })
            assertFalse(danificado1.exists())
            assertFalse(encaixePrefs.contains("permitir_encaixe"))
            assertEquals(t1, RobotWatchState(context).activeOwnSpeechCutoff(t1))
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, AvisoLimpezaPosDano.ler(context))
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        } finally {
            discoRobot.heal()
        }

        // Marca para provar que danificados, encaixe e cutoff nao reexecutam no retry.
        val danificadoNovo = File(principal.parentFile, "barber-flow.db.danificado-9999").apply {
            parentFile!!.mkdirs()
            writeText("novo")
        }
        salvarPermitirEncaixe(context, true)
        assertTrue(reconciliarLimpezaPendenteCopia(context, database) { t2 })

        assertFalse(MessagingSettings(context).operationalEnabled)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        assertNull(AvisoLimpezaPosDano.ler(context))
        assertTrue("retry de copia_limpeza:robo nao pode rodar limpeza de danificados", danificadoNovo.exists())
        assertTrue("retry de copia_limpeza:robo nao pode reverter permitir_encaixe", permitirEncaixe(context))
        assertEquals(
            "retry de copia_limpeza:robo nao pode avancar own_speech_cutoff_at",
            t1,
            RobotWatchState(context).activeOwnSpeechCutoff(t2),
        )
    }

    // 9a. runAppBootSteps(appContext, db) reconcilia limpeza pendente ANTES de reconcileRobotExtras.
    @Test(timeout = 30_000)
    fun `runAppBootSteps reconcilia sentinela pendente antes de reconcileRobotExtras`() {
        val database = openInMemoryDb()
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousLicense = robotLicenseProvider
        val starts = CopyOnWriteArrayList<Intent>()
        fun alarms() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        try {
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent -> starts += intent }
            robotLicenseProvider = { true }
            ligarRobo()
            MessagingSettings(context).setListenerConnected(false)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            runBlocking {
                database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE))
                runAppBootSteps(context, database)
            }
            assertFalse(MessagingSettings(context).operationalEnabled)
            assertTrue("sentinela deve ter sido apagada antes de reconcileRobotExtras", runBlocking {
                database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA)
            } == null)
            assertTrue("reconcileRobotExtras nao pode subir o servico apos erase pendente", starts.isEmpty())
            assertTrue("reconcileRobotExtras nao pode armar alarme do vigia apos erase pendente", alarms().isEmpty())
        } finally {
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            robotLicenseProvider = previousLicense
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
        }
    }

    // 9b. FilePickerGuard callbacks, isOnCopiaScreen, bloqueio de Voltar com seletor aberto e descarte de URI atrasada.
    @Test(timeout = 30_000)
    fun `FilePickerGuard notifica transicoes e InstalacaoItemScreen bloqueia Voltar enquanto seletor esta aberto`() {
        // Construtor sem args continua compativel (JUnit puro).
        val plain = FilePickerGuard()
        assertFalse(plain.isInFlight)
        assertTrue(plain.launch {})
        assertTrue(plain.isInFlight)
        plain.release()
        assertFalse(plain.isInFlight)

        val changes = mutableListOf<Boolean>()
        var reads = 0
        val guard = FilePickerGuard(
            onInFlightChange = { changes += it },
            onReadState = { reads++ },
        )
        assertFalse(guard.isInFlight)
        assertEquals(1, reads)
        assertTrue(guard.launch {})
        guard.release()
        guard.release()
        assertEquals(listOf(true, false), changes)
        val boom = IllegalStateException("falha")
        assertFalse(guard.launch { throw boom })
        assertEquals(listOf(true, false, true, false), changes)
        val fatal = AssertionError("erro fatal")
        var caughtFatal: Throwable? = null
        try {
            guard.launch { throw fatal }
        } catch (error: Throwable) {
            caughtFatal = error
        }
        assertSame(fatal, caughtFatal)
        assertEquals(listOf(true, false, true, false, true, false), changes)

        assertTrue(isOnCopiaScreen(AppNavigationState(destination = Destination.InstalacaoItem(InstallItem.COPIA))))
        assertFalse(isOnCopiaScreen(AppNavigationState(destination = Destination.InstalacaoItem(InstallItem.COPIA), showOnboarding = true)))
        assertFalse(isOnCopiaScreen(AppNavigationState(destination = Destination.Instalacao)))
        assertFalse(isOnCopiaScreen(AppNavigationState(destination = Destination.Tab(MainTab.HOJE))))

        val database = openInMemoryDb()
        var inFlight by mutableStateOf(false)
        var backCalls = 0
        mostrar {
            InstalacaoItemScreen(
                item = InstallItem.COPIA,
                db = database,
                data = fakeAppData(),
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                copia = CopiaActions(
                    restoreUri = null,
                    onExport = {},
                    onPickBackup = {},
                    onRestoreDismiss = {},
                    onRestoreConfirm = {},
                    onEraseConfirmed = {},
                    isFilePickerInFlight = { inFlight },
                ),
                onBack = { backCalls++ },
                onboardingNavigate = {},
                onOpenBarbearia = {},
                onboardingFinish = {},
                backBlocked = false,
            )
        }
        awaitCondition("esperava tela Cópia de segurança") { texts().contains("Restaurar cópia") }
        assertTrue(findBackButton().isEnabled())

        inFlight = true
        // Mesmo frame, antes de settle()/recomposicao: o clique sincrono tambem precisa ser bloqueado.
        findBackButton().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        assertEquals("clique antes de recompor nao pode sair enquanto seletor esta aberto", 0, backCalls)
        settle()
        val blockedBack = findBackButton()
        assertFalse("seta Voltar deve desabilitar enquanto seletor está aberto", blockedBack.isEnabled())
        blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(0, backCalls)

        inFlight = false
        settle()
        val enabledBack = findBackButton()
        assertTrue("seta Voltar deve reabilitar ao fechar seletor", enabledBack.isEnabled())
        enabledBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(1, backCalls)
    }

    @Test(timeout = 30_000)
    fun `OperationalApp bloqueia Voltar com seletor aberto e descarta URI recebida apos sair da tela Copia`() {
        val database = openInMemoryDb()
        val fakeUri = Uri.parse("content://com.barberflow.test/copia.json")
        var pendingPickRequestCode: Int? = null
        var openDocumentLaunches = 0
        var openTabRequest by mutableIntStateOf(0)
        var openTab by mutableStateOf<MainTab?>(null)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.OpenDocument) {
                    openDocumentLaunches++
                    pendingPickRequestCode = requestCode
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }

        val launched = mostrar {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                OperationalApp(
                    db = database,
                    initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
                    openTabRequest = openTabRequest,
                    openTab = openTab,
                )
            }
        }
        awaitCondition("esperava Cópia de segurança aberta") { texts().contains("Restaurar cópia") }
        assertTrue(findBackButton().isEnabled())

        // Enquanto o seletor está aberto, seta e Voltar do sistema ficam bloqueados.
        clicar("Restaurar cópia")
        assertEquals(1, openDocumentLaunches)
        val firstRequest = requireNotNull(pendingPickRequestCode)
        assertFalse("seta Voltar deve ficar desabilitada com seletor aberto", findBackButton().isEnabled())
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Restaurar cópia")
        naoMostra("Para o robô funcionar")

        // Com o seletor aberto, a notificação fica retida em Cópia até o resultado liberar filePickerGuard;
        // ao navegar em seguida, a URI recebida nesse instante é limpa e nenhum diálogo fantasma abre ao voltar.
        openTab = MainTab.HOJE
        openTabRequest++
        settle()
        mostra("Restaurar cópia")
        naoMostra("PREVISTO NO DIA")
        assertFalse("seta Voltar deve seguir desabilitada com seletor aberto", findBackButton().isEnabled())

        registry.dispatchResult(firstRequest, Activity.RESULT_OK, Intent().setData(fakeUri))
        settle()
        awaitCondition("esperava navegar para Hoje após fechar o seletor") { texts().contains("PREVISTO NO DIA") }

        // Voltando para Cópia, nenhum diálogo fantasma abre; ao escolher URI na tela Cópia, o diálogo abre normalmente.
        clicar("Instalação")
        awaitCondition("esperava Instalação") { texts().contains("Para o robô funcionar") }
        clicar("Cópia de segurança")
        awaitCondition("esperava Cópia de segurança reaberta") { texts().contains("Restaurar cópia") }
        naoMostra("Restaurar substitui a agenda atual. Continuar?")

        clicar("Restaurar cópia")
        assertEquals(2, openDocumentLaunches)
        val secondRequest = requireNotNull(pendingPickRequestCode)
        registry.dispatchResult(secondRequest, Activity.RESULT_OK, Intent().setData(fakeUri))
        settle()
        mostra("Restaurar substitui a agenda atual. Continuar?")
        assertTrue("seta Voltar deve voltar a habilitar apos retorno do seletor", findBackButton().isEnabled())

        // Sair da Cópia enquanto o diálogo está aberto limpa restoreUriText.
        openTab = MainTab.HOJE
        openTabRequest++
        settle()
        awaitCondition("esperava navegar para Hoje com dialogo aberto") { texts().contains("Hoje") }
        clicar("Instalação")
        awaitCondition("esperava Instalação") { texts().contains("Para o robô funcionar") }
        clicar("Cópia de segurança")
        awaitCondition("esperava Cópia de segurança") { texts().contains("Restaurar cópia") }
        naoMostra("Restaurar substitui a agenda atual. Continuar?")
    }

    // 10. WhatsAppNotificationService reconcilia copia_limpeza:pendente antes de robotIsBack() e de recordOwnerSpeechOfStaleWork().
    @Test(timeout = 30_000)
    fun `WhatsAppNotificationService reconcilia copia_limpeza pendente sem marcador de manutencao antes de religar ou gravar fala velha`() {
        val database = openInMemoryDb()
        val previousBackground = WhatsAppNotificationService.background
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousLicense = robotLicenseProvider
        val previousListeners = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        val watchPrefs = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
        val starts = CopyOnWriteArrayList<Intent>()
        fun alarms() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        fun waitUntil(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000L
            while (!condition()) {
                check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
                Thread.sleep(10)
            }
        }

        WhatsAppNotificationService.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, intent -> starts += intent }
        robotLicenseProvider = { true }
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )

        var controllerA: org.robolectric.android.controller.ServiceController<WhatsAppNotificationService>? = null
        var controllerB: org.robolectric.android.controller.ServiceController<WhatsAppNotificationService>? = null
        try {
            val settings = MessagingSettings(context)
            // Parte A: onListenerConnected() reconcilia antes de robotIsBack() mesmo com hasMaintenancePauseMarker == false.
            watchPrefs.edit().clear().commit()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            settings.operationalEnabled = true
            settings.paused = false
            assertFalse("pre-condicao: hasMaintenancePauseMarker deve ser false", settings.hasMaintenancePauseMarker)
            salvarPermitirEncaixe(context, false)
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            val fixedNowA = 1_700_000_800_000L
            runBlocking {
                database.dao().insertEvent(
                    InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE),
                )
            }

            controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
            val serviceA = controllerA!!.get().apply {
                databaseProvider = { database }
                clock = { fixedNowA }
                activeNotificationsProvider = { emptyArray() }
                rebindRequester = {}
                listenerAccessReader = { true }
            }
            serviceA.onListenerConnected()

            assertNull(runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA) })
            assertFalse(settings.operationalEnabled)
            assertFalse("hasMaintenancePauseMarker segue false apos clearLocalData", settings.hasMaintenancePauseMarker)
            assertTrue("sentinela restore true deve restaurar permitir_encaixe", permitirEncaixe(context))
            assertEquals(fixedNowA, RobotWatchState(context).activeOwnSpeechCutoff(fixedNowA))
            assertTrue("onListenerConnected deve reconciliar antes de robotIsBack (zero KeepAlive.starter)", starts.isEmpty())
            assertTrue("onListenerConnected deve reconciliar antes de robotIsBack (zero alarme RobotWatchdog)", alarms().isEmpty())

            controllerA!!.destroy()
            controllerA = null

            // Parte B: processOperationalAttemptCore() reconcilia antes de recordOwnerSpeechOfStaleWork() com ouvinte caido.
            watchPrefs.edit().clear().commit()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            settings.operationalEnabled = true
            settings.paused = false
            assertFalse("pre-condicao parte B: hasMaintenancePauseMarker deve ser false", settings.hasMaintenancePauseMarker)
            salvarPermitirEncaixe(context, true)
            val fixedNowB = 1_700_000_900_000L
            assertEquals(0L, RobotWatchState(context).activeOwnSpeechCutoff(fixedNowB))
            val at = fixedNowB - 1_000L
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Cliente").setKey("peer-copia-10").build()
            val style = Notification.MessagingStyle(self)
                .setGroupConversation(false)
                .addMessage(Notification.MessagingStyle.Message("Quero 15h", at - 2_000L, peer))
                .addMessage(Notification.MessagingStyle.Message("Pode vir", at, self))
            val notification = Notification.Builder(context, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setShortcutId("chat-copia-10")
                .setStyle(style)
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                notification,
                Process.myUserHandle(),
                at,
            )
            val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val ownEvent = requireNotNull(batch.events.firstOrNull { it.own })

            runBlocking {
                database.dao().saveMessagingBinding(
                    MessagingBindingEntity(
                        conversationId = batch.identityHash,
                        displayLabel = "Cliente",
                        clientId = null,
                        paused = false,
                        lastSeenAt = fixedNowB - 10_000L,
                        automationSince = fixedNowB - 20_000L,
                    ),
                )
                database.dao().insertEvent(
                    InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE),
                )
            }

            controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
            val serviceB = controllerB!!.get().apply {
                databaseProvider = { database }
                clock = { fixedNowB }
                profileSerialProvider = { 7L }
                activeNotificationsProvider = { arrayOf(sbn) }
            }
            serviceB.onNotificationPosted(sbn)

            waitUntil("processOperationalAttemptCore reconciliar copia_limpeza:pendente") {
                runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA) } == null &&
                    !MessagingSettings(context).operationalEnabled &&
                    !DataMaintenanceLock.isMaintenanceActive
            }
            Thread.sleep(200)

            assertFalse(MessagingSettings(context).operationalEnabled)
            assertFalse(MessagingSettings(context).hasMaintenancePauseMarker)
            assertFalse(MessagingSettings(context).listenerConnected)
            assertFalse("sentinela restore false deve gravar permitir_encaixe = false", permitirEncaixe(context))
            assertEquals(fixedNowB, RobotWatchState(context).activeOwnSpeechCutoff(fixedNowB))
            assertFalse(serviceB.operationalDispatcherFatalHandled)
            val bindingAfter = requireNotNull(runBlocking { database.dao().messagingBinding(batch.identityHash) })
            assertFalse("fala velha nao pode pausar binding quando reconciliacao roda antes", bindingAfter.paused)
            assertNull(
                "fala velha nao pode ser gravada em inbound_events quando reconciliacao roda antes",
                runBlocking { database.dao().inboundEventAt(ownEvent.eventKey) },
            )
        } finally {
            controllerA?.destroy()
            controllerB?.destroy()
            WhatsAppNotificationService.background = previousBackground
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            robotLicenseProvider = previousLicense
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", previousListeners ?: "")
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            MessagingSettings(context).setListenerConnected(false)
            MessagingSettings(context).clearLocalData()
            watchPrefs.edit().clear().commit()
            FileDispatcherCacheStore.clear(context)
        }
    }

    // 11. Falha transitória em messaging_safety (BrokenDisk) mantém copia_limpeza:robo e bloqueia ouvinte/processador.
    @Test(timeout = 30_000)
    fun `WhatsAppNotificationService aborta ouvinte e processador quando copia_limpeza robo falha ao limpar messaging_safety`() {
        val database = openInMemoryDb()
        val previousBackground = WhatsAppNotificationService.background
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousLicense = robotLicenseProvider
        val previousListeners = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        val watchPrefs = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
        val discoRobot = BrokenDisk(robotPrefs)
        val starts = CopyOnWriteArrayList<Intent>()
        fun alarms() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        fun waitUntil(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000L
            while (!condition()) {
                check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
                Thread.sleep(10)
            }
        }

        WhatsAppNotificationService.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, intent -> starts += intent }
        robotLicenseProvider = { true }
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )

        var controllerA: org.robolectric.android.controller.ServiceController<WhatsAppNotificationService>? = null
        var controllerB: org.robolectric.android.controller.ServiceController<WhatsAppNotificationService>? = null
        try {
            val settings = MessagingSettings(context)
            // Parte A: onListenerConnected() aborta antes de robotIsBack() quando clearLocalData() falha.
            watchPrefs.edit().clear().commit()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            settings.operationalEnabled = true
            settings.paused = false
            assertFalse(settings.hasMaintenancePauseMarker)
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            ShadowLog.clear()
            val fixedNowA = 1_700_001_000_000L
            runBlocking {
                database.dao().insertEvent(
                    InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE),
                )
            }

            controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
            val serviceA = controllerA!!.get().apply {
                databaseProvider = { database }
                clock = { fixedNowA }
                activeNotificationsProvider = { emptyArray() }
                rebindRequester = {}
                listenerAccessReader = { true }
            }
            discoRobot.breakIt()
            try {
                serviceA.onListenerConnected()
            } finally {
                discoRobot.heal()
            }

            assertTrue(
                "onListenerConnected deve registrar aborto por copia_limpeza:robo pendente",
                ShadowLog.getLogsForTag("BarberFlow").any {
                    it.msg.orEmpty().contains("Limpeza pendente do robô não concluída; ouvinte em espera.")
                },
            )
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE,
                runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) },
            )
            // SharedPreferencesImpl real limpa mMap na memoria antes de falhar no disco; no disco operational segue true.
            assertEquals(true, diskBoolean(discoRobot.diskText(), "operational"))
            assertTrue("onListenerConnected abortado nao pode chamar KeepAlive.starter", starts.isEmpty())
            assertTrue("onListenerConnected abortado nao pode armar alarme RobotWatchdog", alarms().isEmpty())

            controllerA!!.destroy()
            controllerA = null

            // Parte B: processOperationalAttemptCore() aborta antes de recordOwnerSpeechOfStaleWork().
            watchPrefs.edit().clear().commit()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            settings.operationalEnabled = true
            settings.paused = false
            assertFalse(settings.hasMaintenancePauseMarker)
            val fixedNowB = 1_700_001_100_000L
            assertEquals(0L, RobotWatchState(context).activeOwnSpeechCutoff(fixedNowB))
            val at = fixedNowB - 1_000L
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Cliente").setKey("peer-copia-11").build()
            val style = Notification.MessagingStyle(self)
                .setGroupConversation(false)
                .addMessage(Notification.MessagingStyle.Message("Quero 15h", at - 2_000L, peer))
                .addMessage(Notification.MessagingStyle.Message("Pode vir", at, self))
            val notification = Notification.Builder(context, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setShortcutId("chat-copia-11")
                .setStyle(style)
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                notification,
                Process.myUserHandle(),
                at,
            )
            val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val ownEvent = requireNotNull(batch.events.firstOrNull { it.own })

            runBlocking {
                database.dao().saveMessagingBinding(
                    MessagingBindingEntity(
                        conversationId = batch.identityHash,
                        displayLabel = "Cliente",
                        clientId = null,
                        paused = false,
                        lastSeenAt = fixedNowB - 10_000L,
                        automationSince = fixedNowB - 20_000L,
                    ),
                )
            }
            ShadowLog.clear()

            controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
            val serviceB = controllerB!!.get().apply {
                databaseProvider = { database }
                clock = { fixedNowB }
                profileSerialProvider = { 7L }
                activeNotificationsProvider = { arrayOf(sbn) }
            }
            discoRobot.breakIt()
            try {
                serviceB.onNotificationPosted(sbn)
                waitUntil("processOperationalAttemptCore abortar por copia_limpeza:robo pendente") {
                    ShadowLog.getLogsForTag("BarberFlow").any {
                        it.msg.orEmpty().contains("Limpeza pendente do robô não concluída; tentativa ignorada.")
                    } && !DataMaintenanceLock.isMaintenanceActive
                }
                Thread.sleep(200)
            } finally {
                discoRobot.heal()
            }

            assertEquals(
                CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE,
                runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) },
            )
            assertEquals(true, diskBoolean(discoRobot.diskText(), "operational"))
            assertFalse(serviceB.operationalDispatcherFatalHandled)
            val bindingAfter = requireNotNull(runBlocking { database.dao().messagingBinding(batch.identityHash) })
            assertFalse("fala velha nao pode pausar binding quando copia_limpeza:robo segue pendente", bindingAfter.paused)
            assertNull(
                "fala velha nao pode entrar em inbound_events quando copia_limpeza:robo segue pendente",
                runBlocking { database.dao().inboundEventAt(ownEvent.eventKey) },
            )
        } finally {
            discoRobot.heal()
            controllerA?.destroy()
            controllerB?.destroy()
            WhatsAppNotificationService.background = previousBackground
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            robotLicenseProvider = previousLicense
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", previousListeners ?: "")
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            MessagingSettings(context).setListenerConnected(false)
            MessagingSettings(context).clearLocalData()
            AvisoLimpezaPosDano.limpar(context)
            watchPrefs.edit().clear().commit()
            FileDispatcherCacheStore.clear(context)
        }
    }

    private fun invokeDelegate(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia relanca CancellationException no VACUUM sem apagar copia_limpeza danificados`() = runBlocking {
        val vacuumFailure = AtomicReference<RuntimeException?>(null)
        val checkpointCalled = AtomicBoolean(false)
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            val delegateHelper = delegateFactory.create(config)
            val lock = Any()
            var cachedRaw: SupportSQLiteDatabase? = null
            var cachedWrapped: SupportSQLiteDatabase? = null
            fun wrapDb(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
                if (cachedRaw === raw && cachedWrapped != null) {
                    cachedWrapped!!
                } else {
                    val created = Proxy.newProxyInstance(
                        SupportSQLiteDatabase::class.java.classLoader,
                        arrayOf(SupportSQLiteDatabase::class.java),
                    ) { proxy, method, args ->
                        when {
                            method.name == "execSQL" && args != null && args.size == 1 && args[0] == "VACUUM" -> {
                                val failure = vacuumFailure.get()
                                if (failure != null) throw failure
                                invokeDelegate(raw, method, args)
                            }
                            method.name == "query" && args != null && args.size == 1 && args[0] == "PRAGMA wal_checkpoint(TRUNCATE)" -> {
                                checkpointCalled.set(true)
                                invokeDelegate(raw, method, args)
                            }
                            method.name == "toString" -> "CopiaCancelHookedDatabase"
                            method.name == "hashCode" -> System.identityHashCode(proxy)
                            method.name == "equals" -> args?.firstOrNull() === proxy
                            else -> invokeDelegate(raw, method, args)
                        }
                    } as SupportSQLiteDatabase
                    cachedRaw = raw
                    cachedWrapped = created
                    created
                }
            }
            Proxy.newProxyInstance(
                SupportSQLiteOpenHelper::class.java.classLoader,
                arrayOf(SupportSQLiteOpenHelper::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "getWritableDatabase" -> wrapDb(delegateHelper.writableDatabase)
                    "getReadableDatabase" -> wrapDb(delegateHelper.readableDatabase)
                    "toString" -> "CopiaCancelHookedOpenHelper"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> args?.firstOrNull() === proxy
                    else -> invokeDelegate(delegateHelper, method, args)
                }
            } as SupportSQLiteOpenHelper
        }
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(factory)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

        database.dao().insertEvent(
            InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE),
        )
        vacuumFailure.set(CancellationException("cancelado no vacuum"))
        var caught: CancellationException? = null
        try {
            reconciliarLimpezaPendenteCopia(context, database)
        } catch (cancelled: CancellationException) {
            caught = cancelled
        } finally {
            vacuumFailure.set(null)
        }

        assertEquals("cancelado no vacuum", caught?.message)
        assertFalse("checkpoint nao deve rodar apos cancelamento no VACUUM", checkpointCalled.get())
        assertEquals(
            CopiaLimpezaPendente.SENTINELA_ERASE,
            database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
        )

        // Excecao comum continua tratada em melhor esforco e conclui a limpeza da chave.
        vacuumFailure.set(IllegalStateException("falha comum no vacuum"))
        try {
            assertTrue(reconciliarLimpezaPendenteCopia(context, database))
        } finally {
            vacuumFailure.set(null)
        }
        assertTrue(checkpointCalled.get())
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
    }
}
