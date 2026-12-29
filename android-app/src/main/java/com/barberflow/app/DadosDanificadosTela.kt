package com.barberflow.app

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.data.withContextExactVm
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberFilePickerGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Vale para o processo, não para a tela: girar o celular no meio não pode liberar "Começar do zero" sobre a cópia que está entrando. */
private object SaidaDoDano {
    private val trava = Any()
    var emCurso by mutableStateOf(false)
    var falha by mutableStateOf<Pair<DanoNoBanco, String>?>(null)
    @Volatile var saidaAtiva = false
    @Volatile var reconciliacaoAtiva = false

    fun tentarIniciarSaida(): Boolean = synchronized(trava) {
        if (saidaAtiva || reconciliacaoAtiva) return@synchronized false
        saidaAtiva = true
        true
    }

    fun finalizarSaida() = synchronized(trava) {
        saidaAtiva = false
    }

    fun tentarIniciarReconciliacao(): Boolean = synchronized(trava) {
        if (saidaAtiva || reconciliacaoAtiva) return@synchronized false
        reconciliacaoAtiva = true
        true
    }

    fun finalizarReconciliacao() = synchronized(trava) {
        reconciliacaoAtiva = false
    }
}

private val reconciliacaoMutex = Mutex()

private fun apagarSentinela(db: AppDatabase, chave: String) {
    db.openHelper.writableDatabase.execSQL(
        "DELETE FROM inbound_events WHERE eventKey = ?",
        arrayOf<Any>(chave),
    )
}

private data class ResultadoTrabalhoDano(
    val completion: RestoreCompletion,
    val origemReal: Boolean,
    val codigoEncaixe: Long,
    val encaixeOk: Boolean,
    val cutoffOk: Boolean,
    val robotPrefsOk: Boolean,
)

private fun codigoCopiaLimpezaDeSentinela(codigo: Long): Long = when (codigo) {
    BancoDanificado.SENTINELA_ERASE -> CopiaLimpezaPendente.SENTINELA_ERASE
    BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE -> CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE
    BancoDanificado.SENTINELA_RESTORE_ENCAIXE_FALSE -> CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE
    else -> CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL
}

private fun mensagemFalhaAoTirar(ehErase: Boolean): String = if (ehErase) {
    "Os dados foram apagados, mas não deu para tirar este aviso do celular. Tente de novo."
} else {
    "Os dados foram restaurados, mas não deu para tirar este aviso do celular. Tente de novo."
}

/**
 * Grava de forma atômica apenas as chaves granulares `copia_limpeza:*` que falharam (sem `CHAVE_DANIFICADOS`,
 * preservando `manterGuardados = true`). Em `reconciliarRecuperacaoConcluida`, também apaga chaves antigas
 * cujos passos agora tiveram sucesso. Devolve `false` se havia pendência nova e a gravação no banco falhou.
 */
private fun sincronizarPendenciasCopia(
    db: AppDatabase,
    codigoEncaixe: Long,
    encaixeOk: Boolean,
    cutoffOk: Boolean,
    robotPrefsOk: Boolean,
    limparSucessos: Boolean,
): Boolean {
    val temPendencia = !encaixeOk || !cutoffOk || !robotPrefsOk
    if (!temPendencia && !limparSucessos) return true
    val ehErase = codigoEncaixe == CopiaLimpezaPendente.SENTINELA_ERASE
    val sabor = if (ehErase) CopiaLimpezaPendente.SENTINELA_ERASE else CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE
    return try {
        val writable = db.openHelper.writableDatabase
        writable.beginTransaction()
        try {
            if (!encaixeOk) {
                require(CopiaLimpezaPendente.isCodigoValido(codigoEncaixe)) {
                    "Código de sentinela de encaixe inválido: $codigoEncaixe"
                }
                writable.execSQL(
                    "INSERT OR REPLACE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_ENCAIXE, codigoEncaixe),
                )
            } else if (limparSucessos) {
                writable.execSQL(
                    "DELETE FROM inbound_events WHERE eventKey = ?",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_ENCAIXE),
                )
            }
            if (!cutoffOk) {
                writable.execSQL(
                    "INSERT OR REPLACE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_CUTOFF, sabor),
                )
            } else if (limparSucessos) {
                writable.execSQL(
                    "DELETE FROM inbound_events WHERE eventKey = ?",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_CUTOFF),
                )
            }
            if (!robotPrefsOk) {
                writable.execSQL(
                    "INSERT OR REPLACE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_ROBO, sabor),
                )
            } else if (limparSucessos) {
                writable.execSQL(
                    "DELETE FROM inbound_events WHERE eventKey = ?",
                    arrayOf<Any>(CopiaLimpezaPendente.CHAVE_ROBO),
                )
            }
            writable.setTransactionSuccessful()
        } finally {
            writable.endTransaction()
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (vm: VirtualMachineError) {
        throw vm
    } catch (error: Throwable) {
        Log.w("DadosDanificadosTela", "sincronizarPendenciasCopia falhou: ${error.javaClass.simpleName.ifBlank { "Throwable" }}")
        !temPendencia
    }
}

/**
 * Guarda o aviso de limpeza de preferências pendente fora de "banco_danificado" (que é limpo ao sair da tela):
 * sobrevive à reabertura do processo (`commit`) e, se o disco recusar, também em memória quando não há restart.
 */
internal object AvisoLimpezaPosDano {
    private const val PREFERENCIAS = "dados_danificados_aviso"
    private const val CHAVE_AVISO = "aviso"

    @Volatile
    private var avisoEmMemoria: String? = null
    private val _versao = MutableStateFlow(0L)
    val versao: StateFlow<Long> = _versao

    private fun preferencias(context: Context) = context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE)

    private inline fun <T> tentarPrefs(padrao: T, bloco: () -> T): T = try {
        bloco()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (vm: VirtualMachineError) {
        throw vm
    } catch (_: Throwable) {
        padrao
    }

    fun guardar(context: Context, mensagem: String): Boolean {
        avisoEmMemoria = mensagem
        val gravou = tentarPrefs(false) { preferencias(context).edit().putString(CHAVE_AVISO, mensagem).commit() }
        _versao.update { it + 1L }
        return gravou
    }

    fun ler(context: Context): String? =
        avisoEmMemoria ?: tentarPrefs<String?>(null) { preferencias(context).getString(CHAVE_AVISO, null) }

    fun limpar(context: Context): Boolean {
        avisoEmMemoria = null
        return tentarPrefs(false) { preferencias(context).edit().remove(CHAVE_AVISO).commit() }
    }

    internal fun resetMemoryForTest() {
        avisoEmMemoria = null
    }
}

/** Toma o lugar do app enquanto a marca de dano existir: só sai restaurando uma cópia ou começando do zero. */
@Composable
internal fun DadosDanificadosTela(
    db: AppDatabase,
    dano: DanoNoBanco,
    restaurar: (suspend (Context, Uri) -> RestoreCompletion)? = null,
    zerar: (suspend (Context) -> RestoreCompletion)? = null,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var reconciliando by remember(dano) {
        mutableStateOf(
            !SaidaDoDano.emCurso &&
                !SaidaDoDano.saidaAtiva &&
                BancoDanificado.temRecuperacaoEmCurso(context, dano),
        )
    }
    val ocupado = SaidaDoDano.emCurso || reconciliando
    BackHandler(enabled = ocupado) {}
    val aviso = SaidaDoDano.falha?.takeIf { it.first == dano }?.second.orEmpty()
    var confirmarParaArquivo by rememberSaveable { mutableStateOf<String?>(null) }
    val confirmar = confirmarParaArquivo == dano.arquivo
    LaunchedEffect(ocupado) { if (ocupado && confirmarParaArquivo != null) confirmarParaArquivo = null }
    LaunchedEffect(dano) {
        if (!reconciliando || SaidaDoDano.emCurso || SaidaDoDano.saidaAtiva) {
            reconciliando = false
            return@LaunchedEffect
        }
        try {
            val erroAoTirar = withContextExactVm(NonCancellable + Dispatchers.IO) {
                reconciliarRecuperacaoConcluida(context, db, dano)
            }
            if (erroAoTirar != null && BancoDanificado.observar(context).value == dano) {
                SaidaDoDano.falha = dano to erroAoTirar
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Mantém a marca de dano e libera os botões para nova tentativa.
        } finally {
            reconciliando = false
        }
    }
    // A marca só sai se ainda for a da tentativa (atualizada se prepararRecuperacao concluiu uma guarda pendente).
    fun sair(
        trabalho: suspend (DanoNoBanco) -> ResultadoTrabalhoDano,
        avisoLimpezaPendente: String,
        falha: (Throwable?) -> String,
        falhaAoTirarMarca: String,
    ) {
        if (SaidaDoDano.emCurso || reconciliando || !SaidaDoDano.tentarIniciarSaida()) return
        SaidaDoDano.emCurso = true
        SaidaDoDano.falha = null
        val vista = dano
        var entrou = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            entrou = true
            var novaFalha: Pair<DanoNoBanco, String>? = null
            try {
                withContextExactVm(NonCancellable + Dispatchers.IO) {
                    val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)
                    if (!BancoDanificado.marcarRecuperacaoEmCurso(context, vistaAtual)) {
                        if (BancoDanificado.observar(context).value == vistaAtual) {
                            novaFalha = vistaAtual to falha(null)
                        }
                        return@withContextExactVm
                    }
                    try {
                        val resultadoTrabalho = trabalho(vistaAtual)
                        val temPendencia = resultadoTrabalho.completion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING
                        val aindaEmRecuperacao = BancoDanificado.temRecuperacaoEmCurso(context, vistaAtual)
                        val pendenciasPersistidas = if (temPendencia && resultadoTrabalho.origemReal && aindaEmRecuperacao) {
                            sincronizarPendenciasCopia(
                                db = db,
                                codigoEncaixe = resultadoTrabalho.codigoEncaixe,
                                encaixeOk = resultadoTrabalho.encaixeOk,
                                cutoffOk = resultadoTrabalho.cutoffOk,
                                robotPrefsOk = resultadoTrabalho.robotPrefsOk,
                                limparSucessos = false,
                            )
                        } else {
                            true
                        }
                        // Grava antes de tirar(): se trocadoEmUso == true, tirar() reabre e encerra o processo.
                        val avisoPersistido = if (temPendencia) {
                            AvisoLimpezaPosDano.guardar(context, avisoLimpezaPendente)
                        } else {
                            AvisoLimpezaPosDano.limpar(context)
                        }
                        val precisaReabrir = BancoDanificado.precisaReabrirAoTirar()
                        if (!pendenciasPersistidas || (precisaReabrir && temPendencia && !avisoPersistido)) {
                            if (BancoDanificado.observar(context).value == vistaAtual) {
                                novaFalha = vistaAtual to falhaAoTirarMarca
                            }
                            return@withContextExactVm
                        }
                        if (avisoPersistido) {
                            BancoDanificado.marcarPosTrabalhoConcluido(context, vistaAtual)
                        }
                        val chave = BancoDanificado.chaveSentinelaRecuperacao(vistaAtual)
                        val tirou = BancoDanificado.tirar(context, vistaAtual) {
                            apagarSentinela(db, chave)
                        }
                        if (!tirou && BancoDanificado.observar(context).value == vistaAtual) {
                            novaFalha = vistaAtual to falhaAoTirarMarca
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (erro: Exception) {
                        BancoDanificado.limparRecuperacaoEmCurso(context, vistaAtual)
                        novaFalha = vistaAtual to falha(erro)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (erro: Exception) {
                val atual = BancoDanificado.observar(context).value ?: vista
                novaFalha = atual to falha(erro)
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try {
                        if (novaFalha != null) SaidaDoDano.falha = novaFalha
                    } finally {
                        SaidaDoDano.emCurso = false
                        SaidaDoDano.finalizarSaida()
                    }
                }
            }
        }
        if (!entrou) {
            SaidaDoDano.emCurso = false
            SaidaDoDano.finalizarSaida()
        }
    }
    val filePickerGuard = rememberFilePickerGuard()
    val escolherCopia = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        try {
            if (uri != null) {
                sair(
                    trabalho = { vistaAtual ->
                        if (restaurar != null) {
                            ResultadoTrabalhoDano(
                                completion = restaurar(context, uri),
                                origemReal = false,
                                codigoEncaixe = CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL,
                                encaixeOk = true,
                                cutoffOk = true,
                                robotPrefsOk = true,
                            )
                        } else {
                            restaurarCopia(context, db, uri, vistaAtual)
                        }
                    },
                    avisoLimpezaPendente = RESTORE_PREFERENCES_CLEANUP_NOTICE,
                    falha = ::falhaAoRestaurar,
                    falhaAoTirarMarca = mensagemFalhaAoTirar(ehErase = false),
                )
            }
        } finally {
            filePickerGuard.release()
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().ladosLivres().navigationBarsPadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "Os dados deste celular se danificaram",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "O arquivo danificado foi guardado neste celular e o robô do WhatsApp foi desligado, " +
                    "para não oferecer horário que já está marcado.\n\n" +
                    "Se você tem uma cópia salva, toque em Restaurar uma cópia. Se não tem, toque em Começar do zero. " +
                    "Depois ligue o robô de novo em Instalação.",
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            if (ocupado) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            liveRegion = LiveRegionMode.Polite
                            contentDescription = "Em andamento…"
                        },
                )
            }
            if (aviso.isNotEmpty()) {
                Text(
                    aviso,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
            }
            GuiaPrimaryStepButton(
                label = "Restaurar uma cópia",
                onClick = {
                    if (!ocupado) {
                        filePickerGuard.launch(
                            onFailure = {
                                SaidaDoDano.falha = dano to "Não deu para abrir os arquivos deste celular. Tente de novo."
                            },
                        ) {
                            escolherCopia.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                        }
                    }
                },
                enabled = !ocupado,
            )
            OutlinedButton(
                onClick = { if (!ocupado && !filePickerGuard.isInFlight) confirmarParaArquivo = dano.arquivo },
                enabled = !ocupado,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("Começar do zero") }
        }
    }
    if (confirmar && !ocupado) {
        AlertDialog(
            onDismissRequest = { if (!ocupado) confirmarParaArquivo = null },
            title = { DadosDanificadosDialogTitle("Começar do zero?") },
            text = {
                Text(
                    text = "A agenda, os clientes e os serviços começam vazios. O arquivo danificado continua guardado.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !ocupado,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        if (ocupado || confirmarParaArquivo != dano.arquivo) return@TextButton
                        confirmarParaArquivo = null
                        // Como em restaurar: se zerar voltou sem lançar (inclusive PREFERENCES_CLEANUP_PENDING), as tabelas já sumiram.
                        sair(
                            trabalho = { vistaAtual ->
                                if (zerar != null) {
                                    ResultadoTrabalhoDano(
                                        completion = zerar(context),
                                        origemReal = false,
                                        codigoEncaixe = CopiaLimpezaPendente.SENTINELA_ERASE,
                                        encaixeOk = true,
                                        cutoffOk = true,
                                        robotPrefsOk = true,
                                    )
                                } else {
                                    comecarDoZero(context, db, vistaAtual)
                                }
                            },
                            avisoLimpezaPendente = ERASE_PREFERENCES_CLEANUP_NOTICE,
                            falha = { "Não deu para começar do zero. Tente de novo." },
                            falhaAoTirarMarca = mensagemFalhaAoTirar(ehErase = true),
                        )
                    },
                ) { DadosDanificadosDialogButtonText("Sim, começar do zero") }
            },
            dismissButton = {
                TextButton(
                    enabled = !ocupado,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { if (!ocupado) confirmarParaArquivo = null },
                ) { DadosDanificadosDialogButtonText("Voltar") }
            },
        )
    }
}

@Composable
private fun DadosDanificadosDialogTitle(title: String) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = LocalTextStyle.current
        val availablePx = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val titleStyle = remember(title, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(title, baseStyle, availablePx, measurer)
        }
        Text(
            text = title,
            style = titleStyle,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.semantics { heading() },
        )
    }
}

@Composable
private fun DadosDanificadosDialogButtonText(label: String) {
    BoxWithConstraints {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val baseStyle = MaterialTheme.typography.labelLarge
        val availablePx = constraints.maxWidth
        val buttonStyle = remember(label, baseStyle, availablePx, density, measurer) {
            estiloSemPartirPalavra(label, baseStyle, availablePx, measurer)
        }
        Text(
            text = label,
            style = buttonStyle,
        )
    }
}

/** Sem falar em dados preservados (não há o que preservar aqui) nem em termo técnico. */
private fun falhaAoRestaurar(erro: Throwable?): String =
    (erro as? BackupValidationException)?.takeIf { it.error != BackupValidationError.CORRUPTED_DATA }?.userMessage
        ?: "Não deu para restaurar essa cópia. Tente de novo ou escolha outra."

/**
 * Reconcilia no boot uma recuperação interrompida por SIGKILL entre o commit SQLite e `tirar()`.
 * Só atua quando `ler(context) == dano` e `recuperacao_em_curso == true`; nunca limpa um dano mais novo.
 */
internal suspend fun reconciliarRecuperacaoConcluida(
    context: Context,
    db: AppDatabase,
    dano: DanoNoBanco,
): String? = reconciliacaoMutex.withLock {
    if (!SaidaDoDano.tentarIniciarReconciliacao()) return@withLock null
    try {
        if (!BancoDanificado.temRecuperacaoEmCurso(context, dano)) return@withLock null
        val chave = BancoDanificado.chaveSentinelaRecuperacao(dano)
        val codigo = db.dao().inboundEventAt(chave)
        if (!BancoDanificado.temRecuperacaoEmCurso(context, dano)) return@withLock null
        if (codigo == null) {
            BancoDanificado.limparRecuperacaoEmCurso(context, dano)
            return@withLock null
        }
        val ehErase = codigo == BancoDanificado.SENTINELA_ERASE
        val ehRestore = codigo == BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE ||
            codigo == BancoDanificado.SENTINELA_RESTORE_ENCAIXE_FALSE ||
            codigo == BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL
        if (!ehErase && !ehRestore) {
            BancoDanificado.limparRecuperacaoEmCurso(context, dano)
            return@withLock null
        }
        if (!BancoDanificado.posTrabalhoConcluido(context, dano)) {
            val encaixeOk = try {
                when (codigo) {
                    BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE -> salvarPermitirEncaixe(context, true)
                    BancoDanificado.SENTINELA_RESTORE_ENCAIXE_FALSE -> salvarPermitirEncaixe(context, false)
                    else -> limparPermitirEncaixe(context)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                false
            }
            val cutoffOk = try {
                RobotWatchState(context).recordOwnSpeechCutoff(System.currentTimeMillis().coerceAtLeast(0L))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                false
            }
            val robotPrefsOk = try {
                clearLocalDataAndStopRobotExtras(context) { MessagingSettings(context).clearLocalData() }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                false
            }
            if (ehErase) {
                try {
                    initializeStoreTimezoneIfEmpty(db)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("DadosDanificadosTela", "initializeStoreTimezoneIfEmpty falhou na reconciliação: ${error.javaClass.simpleName}")
                }
            }
            if (!BancoDanificado.temRecuperacaoEmCurso(context, dano)) return@withLock null
            val temPendencia = !(encaixeOk && cutoffOk && robotPrefsOk)
            val pendenciasPersistidas = sincronizarPendenciasCopia(
                db = db,
                codigoEncaixe = codigoCopiaLimpezaDeSentinela(codigo),
                encaixeOk = encaixeOk,
                cutoffOk = cutoffOk,
                robotPrefsOk = robotPrefsOk,
                limparSucessos = true,
            )
            val avisoPendente = if (ehErase) ERASE_PREFERENCES_CLEANUP_NOTICE else RESTORE_PREFERENCES_CLEANUP_NOTICE
            val avisoPersistido = if (!temPendencia) {
                AvisoLimpezaPosDano.limpar(context)
            } else {
                AvisoLimpezaPosDano.guardar(context, avisoPendente)
            }
            val precisaReabrir = BancoDanificado.precisaReabrirAoTirar()
            if (!pendenciasPersistidas || (precisaReabrir && temPendencia && !avisoPersistido)) {
                return@withLock if (BancoDanificado.observar(context).value == dano) {
                    mensagemFalhaAoTirar(ehErase)
                } else {
                    null
                }
            }
            if (avisoPersistido) {
                BancoDanificado.marcarPosTrabalhoConcluido(context, dano)
            }
        }
        if (!BancoDanificado.temRecuperacaoEmCurso(context, dano)) return@withLock null
        val tirou = BancoDanificado.tirar(context, dano) {
            apagarSentinela(db, chave)
        }
        if (tirou) {
            null
        } else if (BancoDanificado.observar(context).value == dano) {
            mensagemFalhaAoTirar(ehErase)
        } else {
            null
        }
    } finally {
        SaidaDoDano.finalizarReconciliacao()
    }
}

private suspend fun restaurarCopia(
    context: Context,
    db: AppDatabase,
    uri: Uri,
    vistaAtual: DanoNoBanco,
): ResultadoTrabalhoDano {
    val codigoEncaixe = AtomicLong(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL)
    val encaixeOk = AtomicBoolean(true)
    val cutoffOk = AtomicBoolean(true)
    val robotPrefsOk = AtomicBoolean(true)
    val completion = restoreBackupFromUri(
        context = context,
        db = db,
        uri = uri,
        restoreValidated = { validated ->
            val codigoBanco = BancoDanificado.codigoSentinelaRestore(validated.permitirEncaixe)
            codigoEncaixe.set(codigoCopiaLimpezaDeSentinela(codigoBanco))
            LocalDataTransfer(db, context = context.applicationContext ?: context).restoreValidated(
                validated = validated,
                beforeTransactionCommit = {
                    BancoDanificado.gravarSentinelaSeRecuperando(
                        context = context,
                        db = db,
                        vista = vistaAtual,
                        codigo = codigoBanco,
                    )
                },
                onCleanupOutcome = { encaixe, cutoff ->
                    encaixeOk.set(encaixe)
                    cutoffOk.set(cutoff)
                },
            )
        },
        clearPreferences = {
            try {
                clearLocalDataAndStopRobotExtras(context) { MessagingSettings(context).clearLocalData() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                robotPrefsOk.set(false)
                throw error
            }
        },
    )
    return ResultadoTrabalhoDano(
        completion = completion,
        origemReal = true,
        codigoEncaixe = codigoEncaixe.get(),
        encaixeOk = encaixeOk.get(),
        cutoffOk = cutoffOk.get(),
        robotPrefsOk = robotPrefsOk.get(),
    )
}

private suspend fun comecarDoZero(
    context: Context,
    db: AppDatabase,
    vistaAtual: DanoNoBanco,
): ResultadoTrabalhoDano {
    val robo = MessagingSettings(context)
    val pausa = MaintenancePause(robo)
    val encaixeOk = AtomicBoolean(true)
    val cutoffOk = AtomicBoolean(true)
    val robotPrefsOk = AtomicBoolean(true)
    val completion = eraseAllLocalData(
        pauseBeforeWrite = pausa::pause,
        undoPauseOnFailure = pausa::undo,
        erase = {
            LocalDataTransfer(db).erase(
                context = context,
                manterGuardados = true,
                beforeTransactionCommit = {
                    BancoDanificado.gravarSentinelaSeRecuperando(
                        context = context,
                        db = db,
                        vista = vistaAtual,
                        codigo = BancoDanificado.SENTINELA_ERASE,
                    )
                },
                onCleanupOutcome = { encaixe, cutoff ->
                    encaixeOk.set(encaixe)
                    cutoffOk.set(cutoff)
                },
            )
        },
        clearPreferences = {
            try {
                clearLocalDataAndStopRobotExtras(context) { robo.clearLocalData() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                robotPrefsOk.set(false)
                throw error
            }
        },
        afterErase = { initializeStoreTimezoneIfEmpty(db) },
    )
    return ResultadoTrabalhoDano(
        completion = completion,
        origemReal = true,
        codigoEncaixe = CopiaLimpezaPendente.SENTINELA_ERASE,
        encaixeOk = encaixeOk.get(),
        cutoffOk = cutoffOk.get(),
        robotPrefsOk = robotPrefsOk.get(),
    )
}
