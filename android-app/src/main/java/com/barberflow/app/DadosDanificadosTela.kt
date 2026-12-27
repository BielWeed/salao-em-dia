package com.barberflow.app

import android.content.Context
import android.net.Uri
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras
import com.barberflow.app.ui.ladosLivres
import com.barberflow.app.ui.rememberFilePickerGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Vale para o processo, não para a tela: girar o celular no meio não pode liberar "Começar do zero" sobre a cópia que está entrando. */
private object SaidaDoDano {
    var emCurso by mutableStateOf(false)
    var falha by mutableStateOf<Pair<DanoNoBanco, String>?>(null)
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

    private fun preferencias(context: Context) = context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE)

    fun guardar(context: Context, mensagem: String) {
        avisoEmMemoria = mensagem
        runCatching { preferencias(context).edit().putString(CHAVE_AVISO, mensagem).commit() }
    }

    fun ler(context: Context): String? =
        avisoEmMemoria ?: runCatching { preferencias(context).getString(CHAVE_AVISO, null) }.getOrNull()

    fun limpar(context: Context) {
        avisoEmMemoria = null
        runCatching { preferencias(context).edit().remove(CHAVE_AVISO).commit() }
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
    restaurar: suspend (Context, Uri) -> RestoreCompletion = { context, uri -> restaurarCopia(context, db, uri) },
    zerar: suspend (Context) -> RestoreCompletion = { context -> comecarDoZero(context, db) },
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val ocupado = SaidaDoDano.emCurso
    val aviso = SaidaDoDano.falha?.takeIf { it.first == dano }?.second.orEmpty()
    var confirmar by rememberSaveable { mutableStateOf(false) }
    // A marca só sai se ainda for a da tentativa (atualizada se prepararRecuperacao concluiu uma guarda pendente).
    fun sair(
        trabalho: suspend () -> RestoreCompletion,
        avisoLimpezaPendente: String,
        falha: (Throwable?) -> String,
        falhaAoTirarMarca: String,
    ) {
        if (SaidaDoDano.emCurso) return
        SaidaDoDano.emCurso = true
        SaidaDoDano.falha = null
        val vista = dano
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var novaFalha: Pair<DanoNoBanco, String>? = null
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)
                    try {
                        val resultado = trabalho()
                        // Grava antes de tirar(): se trocadoEmUso == true, tirar() reabre e encerra o processo.
                        if (resultado == RestoreCompletion.PREFERENCES_CLEANUP_PENDING) {
                            AvisoLimpezaPosDano.guardar(context, avisoLimpezaPendente)
                        } else {
                            AvisoLimpezaPosDano.limpar(context)
                        }
                        if (!BancoDanificado.tirar(context, vistaAtual) && BancoDanificado.observar(context).value == vistaAtual) {
                            novaFalha = vistaAtual to falhaAoTirarMarca
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (erro: Exception) {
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
                    }
                }
            }
        }
    }
    val filePickerGuard = rememberFilePickerGuard()
    val escolherCopia = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        try {
            if (uri != null) {
                sair(
                    trabalho = { restaurar(context, uri) },
                    avisoLimpezaPendente = RESTORE_PREFERENCES_CLEANUP_NOTICE,
                    falha = ::falhaAoRestaurar,
                    falhaAoTirarMarca = "Os dados foram restaurados, mas não deu para tirar este aviso do celular. Tente de novo.",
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
            if (ocupado) LinearProgressIndicator(Modifier.fillMaxWidth())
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
                onClick = { confirmar = true },
                enabled = !ocupado,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("Começar do zero") }
        }
    }
    if (confirmar) {
        AlertDialog(
            onDismissRequest = { confirmar = false },
            title = { Text("Começar do zero?") },
            text = {
                Text(
                    text = "A agenda, os clientes e os serviços começam vazios. O arquivo danificado continua guardado.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmar = false
                    // Como em restaurar: se zerar voltou sem lançar (inclusive PREFERENCES_CLEANUP_PENDING), as tabelas já sumiram.
                    sair(
                        trabalho = { zerar(context) },
                        avisoLimpezaPendente = ERASE_PREFERENCES_CLEANUP_NOTICE,
                        falha = { "Não deu para começar do zero. Tente de novo." },
                        falhaAoTirarMarca = "Os dados foram apagados, mas não deu para tirar este aviso do celular. Tente de novo.",
                    )
                }) { Text("Sim, começar do zero") }
            },
            dismissButton = { TextButton(onClick = { confirmar = false }) { Text("Voltar") } },
        )
    }
}

/** Sem falar em dados preservados (não há o que preservar aqui) nem em termo técnico. */
private fun falhaAoRestaurar(erro: Throwable?): String =
    (erro as? BackupValidationException)?.takeIf { it.error != BackupValidationError.CORRUPTED_DATA }?.userMessage
        ?: "Não deu para restaurar essa cópia. Tente de novo ou escolha outra."

private suspend fun restaurarCopia(context: Context, db: AppDatabase, uri: Uri): RestoreCompletion =
    restoreBackupFromUri(context, db, uri, clearPreferences = {
        clearLocalDataAndStopRobotExtras(context) { MessagingSettings(context).clearLocalData() }
    })

private suspend fun comecarDoZero(context: Context, db: AppDatabase): RestoreCompletion {
    val robo = MessagingSettings(context)
    val pausa = MaintenancePause(robo)
    return eraseAllLocalData(
        pauseBeforeWrite = pausa::pause,
        undoPauseOnFailure = pausa::undo,
        erase = { LocalDataTransfer(db).erase(context, manterGuardados = true) },
        clearPreferences = { clearLocalDataAndStopRobotExtras(context) { robo.clearLocalData() } },
        afterErase = { initializeStoreTimezoneIfEmpty(db) },
    )
}
