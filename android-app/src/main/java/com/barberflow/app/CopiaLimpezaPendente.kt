package com.barberflow.app

import android.content.Context
import android.util.Log
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "CopiaLimpezaPendente"
private val reconcileMutex = Mutex()

/**
 * Sentinela atômica gravada em `inbound_events` na mesma transação SQLite de Restaurar/Apagar da tela Cópia.
 * Se o processo morrer (SIGKILL) entre o commit e a limpeza das preferências do aparelho, a próxima abertura
 * reconcilia os passos pós-commit sem deixar o robô ou preferências antigas para trás.
 */
internal object CopiaLimpezaPendente {
    const val PREFIXO_SENTINELA = "copia_limpeza:"
    const val CHAVE_SENTINELA = "copia_limpeza:pendente"
    const val SENTINELA_ERASE = 0L
    const val SENTINELA_RESTORE_ENCAIXE_TRUE = 1L
    const val SENTINELA_RESTORE_ENCAIXE_FALSE = 2L
    const val SENTINELA_RESTORE_ENCAIXE_NULL = 3L

    fun codigoSentinelaRestore(permitirEncaixe: Boolean?): Long = when (permitirEncaixe) {
        true -> SENTINELA_RESTORE_ENCAIXE_TRUE
        false -> SENTINELA_RESTORE_ENCAIXE_FALSE
        null -> SENTINELA_RESTORE_ENCAIXE_NULL
    }

    /** Grava a sentinela na transação SQLite já aberta por `restoreValidated` ou `erase`. */
    fun gravarSentinela(db: AppDatabase, codigo: Long) {
        require(
            codigo == SENTINELA_ERASE ||
                codigo == SENTINELA_RESTORE_ENCAIXE_TRUE ||
                codigo == SENTINELA_RESTORE_ENCAIXE_FALSE ||
                codigo == SENTINELA_RESTORE_ENCAIXE_NULL,
        ) { "Código de sentinela inválido: $codigo" }
        db.openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
            arrayOf<Any>(CHAVE_SENTINELA, codigo),
        )
    }

    /** Apaga a sentinela em melhor esforço: nunca altera o resultado já concluído da operação. */
    fun apagarSentinelaBestEffort(db: AppDatabase) {
        try {
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM inbound_events WHERE eventKey = ?",
                arrayOf<Any>(CHAVE_SENTINELA),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "apagarSentinelaBestEffort falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        }
    }
}

/**
 * Conclui uma limpeza pós-commit da tela Cópia interrompida por SIGKILL.
 * No caminho normal (sem sentinela) sai rápido fora de qualquer trava e não zera a memória do robô.
 */
internal suspend fun reconciliarLimpezaPendenteCopia(
    context: Context,
    db: AppDatabase,
    now: () -> Long = System::currentTimeMillis,
): Boolean = withContext(Dispatchers.IO) {
    val appContext = context.applicationContext ?: context
    if (BancoDanificado.observar(appContext).value != null) return@withContext false
    if (DataMaintenanceLock.isMaintenanceActive) return@withContext false
    // Fast-path fora de mutex/withMaintenance: sem sentinela não bloqueia o boot nem zera a memória do robô.
    if (db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA) == null) return@withContext false
    reconcileMutex.withLock {
        if (BancoDanificado.observar(appContext).value != null) return@withLock false
        if (DataMaintenanceLock.isMaintenanceActive) return@withLock false
        val reconciledErase = DataMaintenanceLock.withMaintenance {
            if (BancoDanificado.observar(appContext).value != null) {
                DataMaintenanceLock.markDatabaseUntouched()
                return@withMaintenance null
            }
            val codigo = db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA)
            if (codigo == null) {
                DataMaintenanceLock.markDatabaseUntouched()
                return@withMaintenance null
            }
            val ehErase = codigo == CopiaLimpezaPendente.SENTINELA_ERASE
            val ehRestore = codigo == CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE ||
                codigo == CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE ||
                codigo == CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL
            if (!ehErase && !ehRestore) {
                CopiaLimpezaPendente.apagarSentinelaBestEffort(db)
                return@withMaintenance null
            }
            val sobrouGuardado = if (ehErase) {
                val nome = db.openHelper.databaseName
                val guardados = if (nome == null) emptyList() else BancoDanificado.guardados(appContext, nome)
                val file = runCatching { db.openHelper.writableDatabase }.getOrNull()
                if (file != null) runCatching { if (!file.inTransaction()) file.execSQL("VACUUM") }
                if (file != null) runCatching { file.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() } }
                if (BancoDanificado.observar(appContext).value != null) {
                    return@withMaintenance null
                }
                guardados.count { !it.delete() && it.exists() } > 0
            } else {
                false
            }
            val encaixeOk = try {
                when (codigo) {
                    CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE -> salvarPermitirEncaixe(appContext, true)
                    CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE -> salvarPermitirEncaixe(appContext, false)
                    else -> limparPermitirEncaixe(appContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            val cutoffOk = try {
                RobotWatchState(appContext).recordOwnSpeechCutoff(now().coerceAtLeast(0L))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            val robotPrefsOk = try {
                clearLocalDataAndStopRobotExtras(appContext) {
                    MessagingSettings(appContext).clearLocalData()
                }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            val tudoOk = !sobrouGuardado && encaixeOk && cutoffOk && robotPrefsOk
            val avisoPersistido = if (tudoOk) {
                AvisoLimpezaPosDano.limpar(appContext)
                true
            } else {
                val aviso = if (ehErase) ERASE_PREFERENCES_CLEANUP_NOTICE else RESTORE_PREFERENCES_CLEANUP_NOTICE
                AvisoLimpezaPosDano.guardar(appContext, aviso)
            }
            if (tudoOk || avisoPersistido) {
                CopiaLimpezaPendente.apagarSentinelaBestEffort(db)
            }
            ehErase
        }
        if (reconciledErase == null) return@withLock false
        if (reconciledErase && BancoDanificado.observar(appContext).value == null) {
            // Fora da trava de manutenção (a adoção do fuso exige estar livre).
            try {
                initializeStoreTimezoneIfEmpty(db)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "initializeStoreTimezoneIfEmpty falhou na reconciliação: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            }
        }
        true
    }
}
