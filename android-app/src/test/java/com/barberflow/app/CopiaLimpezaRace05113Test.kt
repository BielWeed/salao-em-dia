package com.barberflow.app

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.room.Room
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
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.ResultadoRobo
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.ligarRobo
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Regressões de corrida TOCTOU (ALTA #1) entre `reconciliarLimpezaPendenteCopiaInterno` e a
 * escrita + dispensa de pendência da dona (`ligarRobo`, aceitar termo, `permitir_encaixe`).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class CopiaLimpezaRace05113Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var vaultDir: File? = null

    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso
    private val keepAliveEnabledOriginal = KeepAlive.enabled
    private val keepAliveStarterOriginal = KeepAlive.starter

    @Before
    fun setUp() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        AvisoLimpezaPosDano.resetMemoryForTest()
        CopiaLimpezaPendente.afterFastPathReadForTest = null
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = null
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        limparPermitirEncaixe(context)
    }

    @After
    fun tearDown() {
        CopiaLimpezaPendente.afterFastPathReadForTest = null
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = null
        db?.close()
        db = null
        ActivationRuntime.resetForTest()
        KeepAlive.enabled = keepAliveEnabledOriginal
        KeepAlive.starter = keepAliveStarterOriginal
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)
        MessagingSettings(context).setListenerConnected(false)
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        AvisoLimpezaPosDano.resetMemoryForTest()
        vaultDir?.deleteRecursively()
        vaultDir = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private suspend fun prepararAmbienteParaLigarRobo(starts: CopyOnWriteArrayList<Intent>) {
        val nowInstant = Instant.parse("2026-03-18T15:00:00Z")
        val dir = File(context.cacheDir, "vault-copia-race-${System.nanoTime()}").apply { mkdirs() }
        vaultDir = dir
        val keys = TestKeys(dir)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { nowInstant }
        controller.initialize()
        ActivationRuntime.setForTest(controller)
        val issued = keys.issuer(issuedAt = nowInstant).issuePaid(device, 1, null)
        assertEquals(ActivationResult.ACTIVATED, controller.activate(issued.token))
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
        KeepAlive.starter = { _, intent -> starts += intent }
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.setListenerConnected(true)
        settings.paused = true
        RobotWatchdog.cancel(context)
        KeepAlive.resetPendingForTest()
    }

    @Test(timeout = 30_000)
    fun `fast path pausado apos ler CHAVE_ROBO preserva robo ligado quando ligarRobo conclui antes da trava`() = runBlocking {
        val database = openInMemoryDb()
        val starts = CopyOnWriteArrayList<Intent>()
        prepararAmbienteParaLigarRobo(starts)
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE))

        val leuFastPath = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        CopiaLimpezaPendente.afterFastPathReadForTest = { chaves ->
            if (CopiaLimpezaPendente.CHAVE_ROBO in chaves) {
                leuFastPath.complete(Unit)
                liberar.await()
            }
        }

        try {
            val reconcileJob = async(Dispatchers.IO) {
                reconciliarLimpezaPendenteCopiaBloqueandoRobo(context, database)
            }
            withTimeout(10_000) { leuFastPath.await() }

            val res = withTimeout(10_000) { ligarRobo(context, database) }
            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), res)
            assertTrue(MessagingSettings(context).operationalEnabled)
            assertFalse(MessagingSettings(context).paused)
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))

            liberar.complete(Unit)
            assertFalse(withTimeout(10_000) { reconcileJob.await() })

            assertTrue("robo ligado antes da trava nao pode ser apagado", MessagingSettings(context).operationalEnabled)
            assertFalse("robo ligado antes da trava nao pode ser pausado", MessagingSettings(context).paused)
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `ligarRobo aguarda reconcileMutex apos leitura de CHAVE_ROBO e recheca termo sem falso sucesso`() = runBlocking {
        val database = openInMemoryDb()
        val starts = CopyOnWriteArrayList<Intent>()
        prepararAmbienteParaLigarRobo(starts)
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE))

        val leuChaveRobo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val ligarIniciou = CompletableDeferred<Unit>()
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = { chave ->
            if (chave == CopiaLimpezaPendente.CHAVE_ROBO) {
                leuChaveRobo.complete(Unit)
                liberar.await()
            }
        }

        try {
            val reconcileJob = async(Dispatchers.IO) {
                reconciliarLimpezaPendenteCopiaBloqueandoRobo(context, database)
            }
            withTimeout(10_000) { leuChaveRobo.await() }

            val ligarJob = async(Dispatchers.IO) {
                ligarIniciou.complete(Unit)
                ligarRobo(context, database)
            }
            withTimeout(10_000) { ligarIniciou.await() }
            delay(200)
            assertFalse("ligarRobo deve aguardar reconcileMutex enquanto reconciliacao limpa CHAVE_ROBO", ligarJob.isCompleted)

            liberar.complete(Unit)
            assertFalse(withTimeout(10_000) { reconcileJob.await() })
            val res = withTimeout(10_000) { ligarJob.await() }

            assertEquals(ResultadoRobo("Termine o passo a passo “Ligar o robô”.", aviso = true), res)
            assertFalse("apos clearLocalData, operationalEnabled deve ficar false", MessagingSettings(context).operationalEnabled)
            assertTrue("sem termo aceito, robo nao pode ficar despausado", MessagingSettings(context).paused)
            assertTrue("sem termo aceito, KeepAlive nao pode iniciar", starts.isEmpty())
            assertTrue(
                "sem termo aceito, vigia nao pode ficar armado",
                shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms.isEmpty(),
            )
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `aceitar termo e dispensarPendenciaRobo aguardam reconcileMutex e preservam operationalEnabled true`() = runBlocking {
        val database = openInMemoryDb()
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.paused = true
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE))

        val leuChaveRobo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val aceitoIniciou = CompletableDeferred<Unit>()
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = { chave ->
            if (chave == CopiaLimpezaPendente.CHAVE_ROBO) {
                leuChaveRobo.complete(Unit)
                liberar.await()
            }
        }

        try {
            val reconcileJob = async(Dispatchers.IO) {
                reconciliarLimpezaPendenteCopiaBloqueandoRobo(context, database)
            }
            withTimeout(10_000) { leuChaveRobo.await() }

            val aceitoJob = async(Dispatchers.IO) {
                aceitoIniciou.complete(Unit)
                CopiaLimpezaPendente.dispensarPendenciaRoboApos(database) {
                    settings.operationalEnabled = true
                    settings.operationalEnabled to settings.paused
                }
            }
            withTimeout(10_000) { aceitoIniciou.await() }
            delay(200)
            assertFalse("aceitar termo deve aguardar reconcileMutex antes de gravar e dispensar", aceitoJob.isCompleted)

            liberar.complete(Unit)
            assertFalse(withTimeout(10_000) { reconcileJob.await() })
            val (atualizado, pausadoAgora) = withTimeout(10_000) { aceitoJob.await() }

            assertTrue(atualizado)
            assertTrue(pausadoAgora)
            assertTrue("operationalEnabled gravado pela dona nao pode ser apagado pela reconciliacao", MessagingSettings(context).operationalEnabled)
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `dispensarPendenciaRobo direto aguarda reconcileMutex enquanto reconciliacao segura CHAVE_ROBO`() = runBlocking {
        val database = openInMemoryDb()
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE))

        val leuChaveRobo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val dispensaIniciou = CompletableDeferred<Unit>()
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = { chave ->
            if (chave == CopiaLimpezaPendente.CHAVE_ROBO) {
                leuChaveRobo.complete(Unit)
                liberar.await()
            }
        }

        try {
            val reconcileJob = async(Dispatchers.IO) {
                reconciliarLimpezaPendenteCopiaBloqueandoRobo(context, database)
            }
            withTimeout(10_000) { leuChaveRobo.await() }

            val dispensaJob = async(Dispatchers.IO) {
                dispensaIniciou.complete(Unit)
                CopiaLimpezaPendente.dispensarPendenciaRobo(database)
            }
            withTimeout(10_000) { dispensaIniciou.await() }
            delay(200)
            assertFalse("dispensarPendenciaRobo deve aguardar reconcileMutex", dispensaJob.isCompleted)

            liberar.complete(Unit)
            assertFalse(withTimeout(10_000) { reconcileJob.await() })
            withTimeout(10_000) { dispensaJob.await() }
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `salvarPermitirEncaixe com dispensa aguarda reconcileMutex apos leitura de CHAVE_ENCAIXE e preserva valor novo`() = runBlocking {
        val database = openInMemoryDb()
        val valorAntigoCopia = false
        val valorNovoDona = !valorAntigoCopia
        assertTrue(salvarPermitirEncaixe(context, valorAntigoCopia))
        database.dao().insertEvent(
            InboundEventEntity(CopiaLimpezaPendente.CHAVE_ENCAIXE, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE),
        )

        val leuChaveEncaixe = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val encaixeIniciou = CompletableDeferred<Unit>()
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = { chave ->
            if (chave == CopiaLimpezaPendente.CHAVE_ENCAIXE) {
                leuChaveEncaixe.complete(Unit)
                liberar.await()
            }
        }

        try {
            val reconcileJob = async(Dispatchers.IO) {
                reconciliarLimpezaPendenteCopia(context, database)
            }
            withTimeout(10_000) { leuChaveEncaixe.await() }

            val encaixeJob = async(Dispatchers.IO) {
                encaixeIniciou.complete(Unit)
                CopiaLimpezaPendente.dispensarPendenciaEncaixeSe(database) {
                    salvarPermitirEncaixe(context, valorNovoDona)
                }
            }
            withTimeout(10_000) { encaixeIniciou.await() }
            delay(200)
            assertFalse("dispensarPendenciaEncaixeSe deve aguardar reconcileMutex", encaixeJob.isCompleted)

            liberar.complete(Unit)
            assertTrue(withTimeout(10_000) { reconcileJob.await() })
            assertTrue(withTimeout(10_000) { encaixeJob.await() })

            assertEquals("valor novo da dona deve ser preservado", valorNovoDona, permitirEncaixe(context))
            assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
        } finally {
            liberar.complete(Unit)
        }
    }

    @Test(timeout = 30_000)
    fun `fallbackPendente recheca CHAVE_SENTINELA antes de cutoff e robo e nao apaga estado se ela sumir`() = runBlocking {
        val database = openInMemoryDb()
        val writable = database.openHelper.writableDatabase
        val previousCutoff = 1_700_000_000_000L
        val fixedNow = previousCutoff + 60_000L
        assertTrue(salvarPermitirEncaixe(context, true))
        assertTrue(RobotWatchState(context).recordOwnSpeechCutoff(previousCutoff))
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.paused = false

        database.dao().insertEvent(
            InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE),
        )
        writable.execSQL(
            "CREATE TRIGGER trg_falha_expansao_encaixe BEFORE INSERT ON inbound_events " +
                "WHEN NEW.eventKey = '${CopiaLimpezaPendente.CHAVE_ENCAIXE}' " +
                "BEGIN SELECT RAISE(ABORT, 'falha expansao'); END",
        )

        var viuEncaixe = false
        CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest = { chave ->
            if (chave == CopiaLimpezaPendente.CHAVE_ENCAIXE) {
                viuEncaixe = true
                writable.execSQL(
                    "DELETE FROM inbound_events WHERE eventKey = ?",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_SENTINELA),
                )
            }
        }

        val reconciliou = reconciliarLimpezaPendenteCopia(context, database) { fixedNow }

        assertTrue(reconciliou)
        assertTrue("deve ter caido no fallbackPendente e lido CHAVE_ENCAIXE a partir de CHAVE_SENTINELA", viuEncaixe)
        assertFalse("encaixe lido de CHAVE_SENTINELA ainda ativa deve aplicar false", permitirEncaixe(context))
        assertEquals(
            "cutoff nao deve rodar quando CHAVE_SENTINELA ja sumiu no fallbackPendente",
            previousCutoff,
            RobotWatchState(context).activeOwnSpeechCutoff(fixedNow),
        )
        assertTrue(
            "robo nao deve ser apagado quando CHAVE_SENTINELA ja sumiu no fallbackPendente",
            MessagingSettings(context).operationalEnabled,
        )
        assertFalse(MessagingSettings(context).paused)
        assertNull(database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
    }

    @Test(timeout = 30_000)
    fun `dispensa nao apaga sentinelas quando escrita da dona falha ou devolve false`() = runBlocking {
        val database = openInMemoryDb()
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ENCAIXE, CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE))
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE))
        database.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_CUTOFF, CopiaLimpezaPendente.SENTINELA_ERASE))

        assertFalse(CopiaLimpezaPendente.dispensarPendenciaEncaixeSe(database) { false })
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))

        val erroEncaixe = runCatching {
            CopiaLimpezaPendente.dispensarPendenciaEncaixeSe(database) { throw IllegalStateException("falha commit") }
        }.exceptionOrNull()
        assertTrue(erroEncaixe is IllegalStateException)
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))

        assertFalse(CopiaLimpezaPendente.dispensarPendenciaRoboApos(database, deveDispensar = { it }) { false })
        assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))

        val erroRobo = runCatching {
            CopiaLimpezaPendente.dispensarPendenciaRoboApos(database) { throw IllegalStateException("falha termo") }
        }.exceptionOrNull()
        assertTrue(erroRobo is IllegalStateException)
        assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
    }
}
