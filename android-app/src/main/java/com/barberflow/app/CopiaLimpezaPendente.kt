package com.barberflow.app

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.data.withContextExactVm
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "CopiaLimpezaPendente"
private val reconcileMutex = Mutex()

/**
 * Sentinelas atômicas sob o prefixo `copia_limpeza:` em `inbound_events` (preservado em `pruneOldInboundEvents`).
 *
 * - `copia_limpeza:pendente` (`0L` erase, `1L`/`2L`/`3L` restore) é gravada na mesma transação SQLite de
 *   `restoreValidated`/`erase` para sobreviver a SIGKILL antes de `afterPreferencesAttempt`.
 * - Após tentativa parcial (`PREFERENCES_CLEANUP_PENDING`) ou expansão na reconciliação, o trabalho é dividido
 *   em chaves independentes (`danificados`, `encaixe`, `cutoff`, `robo`) para:
 *   1) fazer retry seletivo apenas dos passos que ainda faltam (sem repetir `VACUUM`/`encaixe`/`cutoff`/`robo`);
 *   2) permitir que ações explícitas da dona (ligar robô, aceitar termo, mudar `permitir_encaixe`) dispensem
 *      apenas a pendência correspondente sem perder a limpeza das demais.
 */
internal object CopiaLimpezaPendente {
    const val PREFIXO_SENTINELA = "copia_limpeza:"
    private const val LIMITE_PREFIXO_SENTINELA = "copia_limpeza;"
    const val CHAVE_SENTINELA = "copia_limpeza:pendente"
    const val CHAVE_DANIFICADOS = "copia_limpeza:danificados"
    const val CHAVE_ENCAIXE = "copia_limpeza:encaixe"
    const val CHAVE_CUTOFF = "copia_limpeza:cutoff"
    const val CHAVE_ROBO = "copia_limpeza:robo"
    const val SENTINELA_ERASE = 0L
    const val SENTINELA_RESTORE_ENCAIXE_TRUE = 1L
    const val SENTINELA_RESTORE_ENCAIXE_FALSE = 2L
    const val SENTINELA_RESTORE_ENCAIXE_NULL = 3L

    internal val CHAVES_CONHECIDAS: List<String> = listOf(
        CHAVE_SENTINELA,
        CHAVE_DANIFICADOS,
        CHAVE_ENCAIXE,
        CHAVE_CUTOFF,
        CHAVE_ROBO,
    )
    private val CHAVES_CONHECIDAS_SET: Set<String> = CHAVES_CONHECIDAS.toSet()

    /** Ganchos mínimos para testes determinísticos de corrida; em produção ficam `null`. */
    @Volatile
    internal var afterFastPathReadForTest: (suspend (List<String>) -> Unit)? = null

    @Volatile
    internal var afterReadChaveReconciliacaoForTest: (suspend (String) -> Unit)? = null

    fun isCodigoValido(codigo: Long): Boolean =
        codigo == SENTINELA_ERASE ||
            codigo == SENTINELA_RESTORE_ENCAIXE_TRUE ||
            codigo == SENTINELA_RESTORE_ENCAIXE_FALSE ||
            codigo == SENTINELA_RESTORE_ENCAIXE_NULL

    internal fun isSaborValido(codigo: Long): Boolean =
        codigo == SENTINELA_ERASE || codigo == SENTINELA_RESTORE_ENCAIXE_TRUE

    fun codigoSentinelaRestore(permitirEncaixe: Boolean?): Long = when (permitirEncaixe) {
        true -> SENTINELA_RESTORE_ENCAIXE_TRUE
        false -> SENTINELA_RESTORE_ENCAIXE_FALSE
        null -> SENTINELA_RESTORE_ENCAIXE_NULL
    }

    /** Grava a sentinela pré-commit na transação SQLite já aberta por `restoreValidated` ou `erase`. */
    fun gravarSentinela(db: AppDatabase, codigo: Long) {
        require(isCodigoValido(codigo)) { "Código de sentinela inválido: $codigo" }
        db.openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
            arrayOf<Any>(CHAVE_SENTINELA, codigo),
        )
    }

    /** Apaga todas as chaves conhecidas de limpeza da Cópia em melhor esforço. */
    fun apagarSentinelaBestEffort(db: AppDatabase) {
        try {
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM inbound_events WHERE eventKey IN (?, ?, ?, ?, ?)",
                arrayOf<Any>(CHAVE_SENTINELA, CHAVE_DANIFICADOS, CHAVE_ENCAIXE, CHAVE_CUTOFF, CHAVE_ROBO),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (vm: VirtualMachineError) {
            throw vm
        } catch (error: Throwable) {
            Log.w(TAG, "apagarSentinelaBestEffort falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        }
    }

    internal fun apagarChaveBestEffort(db: AppDatabase, chave: String) {
        try {
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM inbound_events WHERE eventKey = ?",
                arrayOf<Any>(chave),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (vm: VirtualMachineError) {
            throw vm
        } catch (error: Throwable) {
            Log.w(TAG, "apagarChaveBestEffort($chave) falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        }
    }

    internal fun hasKnownSentinel(keys: List<String>): Boolean = keys.any { it in CHAVES_CONHECIDAS_SET }

    internal fun hasRoboOrPendenteSentinel(keys: List<String>): Boolean =
        keys.any { it == CHAVE_SENTINELA || it == CHAVE_ROBO }

    internal fun limitePrefixo(): String = LIMITE_PREFIXO_SENTINELA

    /**
     * Chamado em `afterPreferencesAttempt`: apaga tudo em `COMPLETE`, ou expande `copia_limpeza:pendente`
     * nas chaves granulares em `PREFERENCES_CLEANUP_PENDING` sem recriar `copia_limpeza:robo` se
     * `clearLocalData()` já concluiu.
     */
    fun registrarPendenciaAposTentativa(
        context: Context,
        db: AppDatabase,
        codigo: Long,
        completion: RestoreCompletion,
        robotPrefsCleared: Boolean,
    ) {
        if (completion == RestoreCompletion.COMPLETE) {
            apagarSentinelaBestEffort(db)
            return
        }
        val appContext = context.applicationContext ?: context
        val incluirDanificados = codigo == SENTINELA_ERASE &&
            db.openHelper.databaseName?.let { BancoDanificado.guardados(appContext, it).isNotEmpty() } == true
        try {
            expandirPendenteNoBanco(
                writable = db.openHelper.writableDatabase,
                incluirDanificados = incluirDanificados,
                incluirEncaixe = true,
                incluirCutoff = true,
                incluirRobo = !robotPrefsCleared,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (vm: VirtualMachineError) {
            throw vm
        } catch (error: Throwable) {
            Log.w(TAG, "registrarPendenciaAposTentativa falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        }
    }

    /**
     * A dona religou o robô ou aceitou o termo explicitamente: remove `copia_limpeza:robo` e `copia_limpeza:cutoff`
     * (expandindo antes `copia_limpeza:pendente` para preservar `danificados` e `encaixe` ainda pendentes).
     * Serializado com [reconciliarLimpezaPendenteCopiaInterno] por [reconcileMutex].
     */
    suspend fun dispensarPendenciaRobo(db: AppDatabase?) {
        if (db == null) return
        withContext(Dispatchers.IO) {
            reconcileMutex.withLock {
                dispensarPendenciaRoboLocked(db)
            }
        }
    }

    /**
     * Executa [acao] e, se [deveDispensar] devolver `true`, remove `copia_limpeza:robo` e `copia_limpeza:cutoff`
     * sob a mesma aquisição de [reconcileMutex] (e [NonCancellable] após entrar na trava), fechando a janela TOCTOU
     * entre gravar a escolha da dona e dispensar a pendência. Se [acao] lançar exceção ou [deveDispensar] devolver
     * `false`, as sentinelas permanecem intactas.
     *
     * Hierarquia estrita: [reconcileMutex] fica abaixo de `robotToggleMutex`/`toggleWriteMutex` e acima de
     * `DataMaintenanceLock.processingMutex` (que esta função nunca adquire).
     */
    suspend fun <T> dispensarPendenciaRoboApos(
        db: AppDatabase?,
        deveDispensar: (T) -> Boolean = { true },
        acao: () -> T,
    ): T = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            withContext(NonCancellable) {
                val resultado = acao()
                if (deveDispensar(resultado)) {
                    dispensarPendenciaRoboLocked(db)
                }
                resultado
            }
        }
    }

    private fun dispensarPendenciaRoboLocked(db: AppDatabase?) {
        if (db == null) return
        try {
            val writable = db.openHelper.writableDatabase
            writable.beginTransaction()
            try {
                expandirPendenteDentroDeTransacao(
                    writable = writable,
                    incluirDanificados = true,
                    incluirEncaixe = true,
                    incluirCutoff = false,
                    incluirRobo = false,
                )
                writable.execSQL(
                    "DELETE FROM inbound_events WHERE eventKey IN (?, ?)",
                    arrayOf<Any>(CHAVE_ROBO, CHAVE_CUTOFF),
                )
                writable.setTransactionSuccessful()
            } finally {
                writable.endTransaction()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (vm: VirtualMachineError) {
            throw vm
        } catch (error: Throwable) {
            Log.w(TAG, "dispensarPendenciaRobo falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        }
    }

    /**
     * A dona alterou `permitir_encaixe` explicitamente: remove `copia_limpeza:encaixe`
     * (expandindo antes `copia_limpeza:pendente` para preservar `danificados`, `cutoff` e `robo` ainda pendentes).
     * Serializado com [reconciliarLimpezaPendenteCopiaInterno] por [reconcileMutex].
     */
    suspend fun dispensarPendenciaEncaixe(db: AppDatabase?) {
        if (db == null) return
        withContext(Dispatchers.IO) {
            reconcileMutex.withLock {
                dispensarPendenciaEncaixeLocked(db)
            }
        }
    }

    /**
     * Executa [acao] e, somente se ela devolver `true` sem lançar exceção, remove `copia_limpeza:encaixe` sob a
     * mesma aquisição de [reconcileMutex] (e [NonCancellable] após entrar na trava), fechando a janela TOCTOU entre
     * salvar `permitir_encaixe` e dispensar a pendência.
     */
    suspend fun dispensarPendenciaEncaixeSe(
        db: AppDatabase?,
        acao: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            withContext(NonCancellable) {
                val salvo = acao()
                if (salvo) {
                    dispensarPendenciaEncaixeLocked(db)
                }
                salvo
            }
        }
    }

    private fun dispensarPendenciaEncaixeLocked(db: AppDatabase?) {
        if (db == null) return
        try {
            val writable = db.openHelper.writableDatabase
            writable.beginTransaction()
            try {
                expandirPendenteDentroDeTransacao(
                    writable = writable,
                    incluirDanificados = true,
                    incluirEncaixe = false,
                    incluirCutoff = true,
                    incluirRobo = true,
                )
                writable.execSQL(
                    "DELETE FROM inbound_events WHERE eventKey = ?",
                    arrayOf<Any>(CHAVE_ENCAIXE),
                )
                writable.setTransactionSuccessful()
            } finally {
                writable.endTransaction()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (vm: VirtualMachineError) {
            throw vm
        } catch (error: Throwable) {
            Log.w(TAG, "dispensarPendenciaEncaixe falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        }
    }

    internal fun expandirPendenteNoBanco(
        writable: SupportSQLiteDatabase,
        incluirDanificados: Boolean,
        incluirEncaixe: Boolean,
        incluirCutoff: Boolean,
        incluirRobo: Boolean,
    ): Boolean {
        writable.beginTransaction()
        try {
            val mudou = expandirPendenteDentroDeTransacao(
                writable = writable,
                incluirDanificados = incluirDanificados,
                incluirEncaixe = incluirEncaixe,
                incluirCutoff = incluirCutoff,
                incluirRobo = incluirRobo,
            )
            writable.setTransactionSuccessful()
            return mudou
        } finally {
            writable.endTransaction()
        }
    }

    private fun expandirPendenteDentroDeTransacao(
        writable: SupportSQLiteDatabase,
        incluirDanificados: Boolean,
        incluirEncaixe: Boolean,
        incluirCutoff: Boolean,
        incluirRobo: Boolean,
    ): Boolean {
        val codigo = writable.query(
            "SELECT receivedAt FROM inbound_events WHERE eventKey = ?",
            arrayOf<Any>(CHAVE_SENTINELA),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null } ?: return false
        if (!isCodigoValido(codigo)) {
            writable.execSQL(
                "DELETE FROM inbound_events WHERE eventKey = ?",
                arrayOf<Any>(CHAVE_SENTINELA),
            )
            return true
        }
        val ehErase = codigo == SENTINELA_ERASE
        val sabor = if (ehErase) SENTINELA_ERASE else SENTINELA_RESTORE_ENCAIXE_TRUE
        if (incluirDanificados && ehErase) {
            writable.execSQL(
                "INSERT OR IGNORE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                arrayOf<Any>(CHAVE_DANIFICADOS, SENTINELA_ERASE),
            )
        }
        if (incluirEncaixe) {
            writable.execSQL(
                "INSERT OR IGNORE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                arrayOf<Any>(CHAVE_ENCAIXE, codigo),
            )
        }
        if (incluirCutoff) {
            writable.execSQL(
                "INSERT OR IGNORE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                arrayOf<Any>(CHAVE_CUTOFF, sabor),
            )
        }
        if (incluirRobo) {
            writable.execSQL(
                "INSERT OR IGNORE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                arrayOf<Any>(CHAVE_ROBO, sabor),
            )
        }
        writable.execSQL(
            "DELETE FROM inbound_events WHERE eventKey = ?",
            arrayOf<Any>(CHAVE_SENTINELA),
        )
        return true
    }
}

private data class ResultadoReconciliacaoCopia(
    val reconciliou: Boolean,
    val pendenciaRoboRestante: Boolean,
)

private data class ResultadoInternoReconciliacao(
    val reconciliou: Boolean,
    val ranDanificados: Boolean,
    val pendenciaRoboRestante: Boolean,
)

/**
 * Conclui uma limpeza pós-commit da tela Cópia interrompida por SIGKILL ou por falha parcial de preferências.
 * No caminho normal (sem sentinelas conhecidas) sai rápido fora de qualquer trava e não zera a memória do robô.
 */
internal suspend fun reconciliarLimpezaPendenteCopia(
    context: Context,
    db: AppDatabase,
    now: () -> Long = System::currentTimeMillis,
): Boolean = reconciliarLimpezaPendenteCopiaInterno(context, db, now).reconciliou

/**
 * Reconcilia pendências da Cópia (1 query no fast-path) e devolve `true` quando `copia_limpeza:robo`
 * ou `copia_limpeza:pendente` segue presente ao final (ex.: falha transitória ao limpar `messaging_safety`),
 * para impedir que o robô volte a agir ou grave fala velha antes da limpeza.
 */
internal suspend fun reconciliarLimpezaPendenteCopiaBloqueandoRobo(
    context: Context,
    db: AppDatabase,
    now: () -> Long = System::currentTimeMillis,
): Boolean = reconciliarLimpezaPendenteCopiaInterno(context, db, now).pendenciaRoboRestante

private suspend fun lerCodigoPendenteAtual(
    db: AppDatabase,
    chave: String,
    fallbackPendente: Long?,
    ehSabor: Boolean,
): Long? {
    val direto = db.dao().inboundEventAt(chave)
    if (direto != null) {
        val valido = if (ehSabor) {
            CopiaLimpezaPendente.isSaborValido(direto)
        } else {
            CopiaLimpezaPendente.isCodigoValido(direto)
        }
        if (!valido) {
            CopiaLimpezaPendente.apagarChaveBestEffort(db, chave)
            return null
        }
        return direto
    }
    if (fallbackPendente == null) return null
    val pendente = db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA) ?: return null
    if (!CopiaLimpezaPendente.isCodigoValido(pendente)) {
        CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_SENTINELA)
        return null
    }
    return if (!ehSabor) {
        pendente
    } else if (pendente == CopiaLimpezaPendente.SENTINELA_ERASE) {
        CopiaLimpezaPendente.SENTINELA_ERASE
    } else {
        CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE
    }
}

/**
 * Restaurar/apagar interrompido ANTES do commit (processo morto): o banco voltou atrás, mas a pausa da manutenção ficou no
 * disco e ninguém avisaria. Religa o robô só com prova de que nada mudou: sem sentinela `copia_limpeza:*` e sem banco danificado.
 * Chamar depois de [reconciliarLimpezaPendenteCopia].
 */
internal suspend fun devolverRoboDeManutencaoInterrompida(context: Context, db: AppDatabase): Boolean =
    withContextExactVm(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val settings = MessagingSettings(appContext)
        if (!settings.hasMaintenancePauseMarker || DataMaintenanceLock.isMaintenanceActive) {
            return@withContextExactVm false
        }
        // Dentro da trava: uma manutenção que comece agora não tem a própria pausa desfeita.
        DataMaintenanceLock.withMaintenance {
            DataMaintenanceLock.markDatabaseUntouched()
            val chaves = db.dao().chavesDeEventos(
                CopiaLimpezaPendente.PREFIXO_SENTINELA,
                CopiaLimpezaPendente.limitePrefixo(),
            )
            // Recuperação de banco danificado usa outra marca: com ela no banco, os dados foram trocados.
            val recuperacao = db.dao().chavesDeEventos(
                BancoDanificado.PREFIXO_SENTINELA_RECUPERACAO,
                BancoDanificado.PREFIXO_SENTINELA_RECUPERACAO.dropLast(1) + ";",
            )
            val dadosTrocados = CopiaLimpezaPendente.hasKnownSentinel(chaves) || recuperacao.isNotEmpty()
            if (dadosTrocados || BancoDanificado.observar(appContext).value != null) {
                false
            } else {
                settings.releaseInterruptedMaintenancePause()
            }
        }
    }

private suspend fun reconciliarLimpezaPendenteCopiaInterno(
    context: Context,
    db: AppDatabase,
    now: () -> Long = System::currentTimeMillis,
): ResultadoReconciliacaoCopia = withContextExactVm(Dispatchers.IO) {
    val appContext = context.applicationContext ?: context
    if (BancoDanificado.observar(appContext).value != null) {
        return@withContextExactVm ResultadoReconciliacaoCopia(
            reconciliou = false,
            pendenciaRoboRestante = false,
        )
    }
    if (DataMaintenanceLock.isMaintenanceActive) {
        return@withContextExactVm ResultadoReconciliacaoCopia(
            reconciliou = false,
            pendenciaRoboRestante = false,
        )
    }
    // Fast-path fora de mutex/withMaintenance: sem sentinela conhecida não bloqueia boot nem zera a memória do robô.
    val chavesFastPath = db.dao().chavesDeEventos(
        CopiaLimpezaPendente.PREFIXO_SENTINELA,
        CopiaLimpezaPendente.limitePrefixo(),
    )
    if (!CopiaLimpezaPendente.hasKnownSentinel(chavesFastPath)) {
        return@withContextExactVm ResultadoReconciliacaoCopia(
            reconciliou = false,
            pendenciaRoboRestante = false,
        )
    }
    val bloqueiaSeInterrompido = CopiaLimpezaPendente.hasRoboOrPendenteSentinel(chavesFastPath)
    CopiaLimpezaPendente.afterFastPathReadForTest?.invoke(chavesFastPath)
    reconcileMutex.withLock {
        if (BancoDanificado.observar(appContext).value != null) {
            return@withLock ResultadoReconciliacaoCopia(reconciliou = false, pendenciaRoboRestante = bloqueiaSeInterrompido)
        }
        if (DataMaintenanceLock.isMaintenanceActive) {
            return@withLock ResultadoReconciliacaoCopia(reconciliou = false, pendenciaRoboRestante = bloqueiaSeInterrompido)
        }
        val resultadoInterno = DataMaintenanceLock.withMaintenance {
            if (BancoDanificado.observar(appContext).value != null) {
                DataMaintenanceLock.markDatabaseUntouched()
                return@withMaintenance ResultadoInternoReconciliacao(
                    reconciliou = false,
                    ranDanificados = false,
                    pendenciaRoboRestante = bloqueiaSeInterrompido,
                )
            }
            val mapa = db.dao().inboundEventsByKeys(CopiaLimpezaPendente.CHAVES_CONHECIDAS)
                .associate { it.eventKey to it.receivedAt }
                .toMutableMap()
            if (mapa.isEmpty()) {
                DataMaintenanceLock.markDatabaseUntouched()
                return@withMaintenance null
            }
            var fallbackPendente: Long? = null
            val codigoPendente = mapa.remove(CopiaLimpezaPendente.CHAVE_SENTINELA)
            if (codigoPendente != null) {
                if (!CopiaLimpezaPendente.isCodigoValido(codigoPendente)) {
                    CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_SENTINELA)
                } else {
                    val expandiu = try {
                        CopiaLimpezaPendente.expandirPendenteNoBanco(
                            writable = db.openHelper.writableDatabase,
                            incluirDanificados = codigoPendente == CopiaLimpezaPendente.SENTINELA_ERASE,
                            incluirEncaixe = true,
                            incluirCutoff = true,
                            incluirRobo = true,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (error: Throwable) {
                        Log.w(TAG, "expandirPendenteNoBanco falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
                        false
                    }
                    if (expandiu) {
                        mapa.clear()
                        db.dao().inboundEventsByKeys(CopiaLimpezaPendente.CHAVES_CONHECIDAS).forEach { row ->
                            if (row.eventKey != CopiaLimpezaPendente.CHAVE_SENTINELA) {
                                mapa[row.eventKey] = row.receivedAt
                            }
                        }
                    } else {
                        fallbackPendente = codigoPendente
                        val ehErasePendente = codigoPendente == CopiaLimpezaPendente.SENTINELA_ERASE
                        val sabor = if (ehErasePendente) {
                            CopiaLimpezaPendente.SENTINELA_ERASE
                        } else {
                            CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE
                        }
                        if (ehErasePendente) mapa.putIfAbsent(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE)
                        mapa.putIfAbsent(CopiaLimpezaPendente.CHAVE_ENCAIXE, codigoPendente)
                        mapa.putIfAbsent(CopiaLimpezaPendente.CHAVE_CUTOFF, sabor)
                        mapa.putIfAbsent(CopiaLimpezaPendente.CHAVE_ROBO, sabor)
                    }
                }
            }

            // Descarta eventuais códigos desconhecidos em chaves filhas sem disparar ações nem reset de memória.
            var codigoDanificados = mapa[CopiaLimpezaPendente.CHAVE_DANIFICADOS]
            if (codigoDanificados != null && codigoDanificados != CopiaLimpezaPendente.SENTINELA_ERASE) {
                CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_DANIFICADOS)
                codigoDanificados = null
            }
            var codigoEncaixe = mapa[CopiaLimpezaPendente.CHAVE_ENCAIXE]
            if (codigoEncaixe != null && !CopiaLimpezaPendente.isCodigoValido(codigoEncaixe)) {
                CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_ENCAIXE)
                codigoEncaixe = null
            }
            var codigoCutoff = mapa[CopiaLimpezaPendente.CHAVE_CUTOFF]
            if (codigoCutoff != null && !CopiaLimpezaPendente.isSaborValido(codigoCutoff)) {
                CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_CUTOFF)
                codigoCutoff = null
            }
            var codigoRobo = mapa[CopiaLimpezaPendente.CHAVE_ROBO]
            if (codigoRobo != null && !CopiaLimpezaPendente.isSaborValido(codigoRobo)) {
                CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_ROBO)
                codigoRobo = null
            }

            if (codigoDanificados == null && codigoEncaixe == null && codigoCutoff == null && codigoRobo == null) {
                DataMaintenanceLock.markDatabaseUntouched()
                return@withMaintenance null
            }

            var ehErase = codigoDanificados != null ||
                codigoEncaixe == CopiaLimpezaPendente.SENTINELA_ERASE ||
                codigoCutoff == CopiaLimpezaPendente.SENTINELA_ERASE ||
                codigoRobo == CopiaLimpezaPendente.SENTINELA_ERASE

            var executouAlgo = false
            var ranDanificados = false
            var algumPassoFalhou = false
            var roboAindaPendente = false

            if (codigoDanificados != null) {
                executouAlgo = true
                ranDanificados = true
                val nome = db.openHelper.databaseName
                val guardados = if (nome == null) emptyList() else BancoDanificado.guardados(appContext, nome)
                val file = try {
                    db.openHelper.writableDatabase
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (vm: VirtualMachineError) {
                    throw vm
                } catch (_: Throwable) {
                    null
                }
                if (file != null) {
                    try {
                        if (!file.inTransaction()) file.execSQL("VACUUM")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (_: Throwable) {
                        // Melhor esforço: segue para o checkpoint e limpeza da pendência.
                    }
                    try {
                        file.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (_: Throwable) {
                        // Melhor esforço: segue para a limpeza da pendência mesmo se o checkpoint falhar.
                    }
                }
                if (BancoDanificado.observar(appContext).value != null) {
                    return@withMaintenance ResultadoInternoReconciliacao(
                        reconciliou = false,
                        ranDanificados = false,
                        pendenciaRoboRestante = codigoRobo != null || fallbackPendente != null,
                    )
                }
                val sobrouGuardado = guardados.count { !it.delete() && it.exists() } > 0
                // Apaga copia_limpeza:danificados mesmo se um diretório ficar preso, evitando VACUUM em loop.
                CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_DANIFICADOS)
                if (sobrouGuardado) algumPassoFalhou = true
            }

            if (codigoEncaixe != null) {
                val encaixeAtual = lerCodigoPendenteAtual(
                    db = db,
                    chave = CopiaLimpezaPendente.CHAVE_ENCAIXE,
                    fallbackPendente = fallbackPendente,
                    ehSabor = false,
                )
                if (encaixeAtual != null) {
                    if (encaixeAtual == CopiaLimpezaPendente.SENTINELA_ERASE) ehErase = true
                    CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest?.invoke(CopiaLimpezaPendente.CHAVE_ENCAIXE)
                    executouAlgo = true
                    val encaixeOk = try {
                        when (encaixeAtual) {
                            CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE -> salvarPermitirEncaixe(appContext, true)
                            CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE -> salvarPermitirEncaixe(appContext, false)
                            else -> limparPermitirEncaixe(appContext)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (_: Throwable) {
                        false
                    }
                    if (encaixeOk) {
                        CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_ENCAIXE)
                    } else {
                        algumPassoFalhou = true
                    }
                }
            }

            if (codigoCutoff != null) {
                val cutoffAtual = lerCodigoPendenteAtual(
                    db = db,
                    chave = CopiaLimpezaPendente.CHAVE_CUTOFF,
                    fallbackPendente = fallbackPendente,
                    ehSabor = true,
                )
                if (cutoffAtual != null) {
                    if (cutoffAtual == CopiaLimpezaPendente.SENTINELA_ERASE) ehErase = true
                    CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest?.invoke(CopiaLimpezaPendente.CHAVE_CUTOFF)
                    executouAlgo = true
                    val cutoffOk = try {
                        RobotWatchState(appContext).recordOwnSpeechCutoff(now().coerceAtLeast(0L))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (_: Throwable) {
                        false
                    }
                    if (cutoffOk) {
                        CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_CUTOFF)
                    } else {
                        algumPassoFalhou = true
                    }
                }
            }

            if (codigoRobo != null) {
                val roboAtual = lerCodigoPendenteAtual(
                    db = db,
                    chave = CopiaLimpezaPendente.CHAVE_ROBO,
                    fallbackPendente = fallbackPendente,
                    ehSabor = true,
                )
                if (roboAtual != null) {
                    if (roboAtual == CopiaLimpezaPendente.SENTINELA_ERASE) ehErase = true
                    CopiaLimpezaPendente.afterReadChaveReconciliacaoForTest?.invoke(CopiaLimpezaPendente.CHAVE_ROBO)
                    executouAlgo = true
                    val robotPrefsOk = try {
                        clearLocalDataAndStopRobotExtras(appContext) {
                            MessagingSettings(appContext).clearLocalData()
                        }
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (_: Throwable) {
                        false
                    }
                    if (robotPrefsOk) {
                        CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_ROBO)
                    } else {
                        algumPassoFalhou = true
                        roboAindaPendente = true
                    }
                }
            }

            if (!executouAlgo) {
                DataMaintenanceLock.markDatabaseUntouched()
                return@withMaintenance null
            }

            if (fallbackPendente != null) {
                if (!algumPassoFalhou) {
                    CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_SENTINELA)
                } else {
                    roboAindaPendente = true
                }
            }

            if (algumPassoFalhou) {
                val aviso = if (ehErase) ERASE_PREFERENCES_CLEANUP_NOTICE else RESTORE_PREFERENCES_CLEANUP_NOTICE
                AvisoLimpezaPosDano.guardar(appContext, aviso)
            } else {
                AvisoLimpezaPosDano.limpar(appContext)
            }
            // Só encaixe/arquivos guardados: o robô pode já estar atendendo de novo, e a fila dele em memória continua valendo.
            if (codigoCutoff == null && codigoRobo == null) DataMaintenanceLock.markDatabaseUntouched()
            ResultadoInternoReconciliacao(
                reconciliou = true,
                ranDanificados = ranDanificados,
                pendenciaRoboRestante = roboAindaPendente,
            )
        }
        if (resultadoInterno == null) {
            return@withLock ResultadoReconciliacaoCopia(reconciliou = false, pendenciaRoboRestante = false)
        }
        if (resultadoInterno.reconciliou &&
            resultadoInterno.ranDanificados &&
            BancoDanificado.observar(appContext).value == null
        ) {
            // Fora da trava de manutenção (a adoção do fuso exige estar livre).
            try {
                initializeStoreTimezoneIfEmpty(db)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "initializeStoreTimezoneIfEmpty falhou na reconciliação: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            }
        }
        ResultadoReconciliacaoCopia(
            reconciliou = resultadoInterno.reconciliou,
            pendenciaRoboRestante = resultadoInterno.pendenciaRoboRestante,
        )
    }
}
