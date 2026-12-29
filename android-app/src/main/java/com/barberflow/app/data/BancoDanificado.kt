package com.barberflow.app.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.clearLocalDataAndStopRobotExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

/** A marca durável: quando o arquivo se danificou e com que nome foi guardado. */
internal data class DanoNoBanco(val hora: Long, val arquivo: String)

/**
 * O padrão do Android, quando o arquivo do banco está danificado, APAGA tudo em silêncio. Aqui ele é guardado ao lado,
 * o robô é desligado e fica uma marca para a tela avisar. Só o `onCorruption` muda: a abertura normal é a do framework.
 */
internal object BancoDanificado {
    private const val PREFERENCIAS = "banco_danificado"
    private const val CHAVE_RECUPERACAO_EM_CURSO = "recuperacao_em_curso"
    private const val CHAVE_POS_TRABALHO_CONCLUIDO = "pos_trabalho_concluido"
    const val PREFIXO_SENTINELA_RECUPERACAO = "dano_recuperado:"
    internal const val SENTINELA_ERASE = 0L
    internal const val SENTINELA_RESTORE_ENCAIXE_TRUE = 1L
    internal const val SENTINELA_RESTORE_ENCAIXE_FALSE = 2L
    internal const val SENTINELA_RESTORE_ENCAIXE_NULL = 3L
    private const val SUFIXO = ".danificado-"
    private val LADOS = listOf("-wal", "-shm", "-journal")
    private const val CONJUNTOS_GUARDADOS = 2
    private const val MAX_FECHAMENTOS_PREPARO = 3
    private val trava = Any()
    private val estado = MutableStateFlow<DanoNoBanco?>(null)
    @Volatile private var inicializado = false
    // Conexões já guardadas: um segundo aviso atrasado da mesma conexão não pode levar embora o arquivo novo.
    private val tratadas = Collections.newSetFromMap(WeakHashMap<SupportSQLiteDatabase, Boolean>())

    /** Costura de teste: a troca de nome que pode falhar. */
    @Volatile internal var renomear: (File, File) -> Boolean = { de, para -> de.renameTo(para) }

    /** O arquivo foi trocado com uma conexão aberta: o Room não religa nela o aviso de mudança, e as listas parariam de atualizar. */
    private var trocadoEmUso = false

    /** Costura de teste: encerra o processo atual após trocar o arquivo em uso. */
    @Volatile internal var encerrarProcesso: () -> Unit = {
        Runtime.getRuntime().exit(0)
    }

    /** Costura de teste: descobre a Activity inicial para reabrir o app. */
    @Volatile internal var resolverTelaInicial: (Context) -> ComponentName? = { context ->
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.component
    }

    private inline fun <T> tentarMelhorEsforco(padrao: T, bloco: () -> T): T = try {
        bloco()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (vm: VirtualMachineError) {
        throw vm
    } catch (_: Throwable) {
        padrao
    }

    /** Costura de teste: reabre o app num processo novo (não volta). */
    @Volatile internal var reabrirApp: (Context) -> Unit = { context ->
        try {
            val tela = resolverTelaInicial(context)
            Thread.sleep(300) // O que foi gravado com apply() ainda pode estar a caminho do disco.
            if (tela != null) {
                context.startActivity(Intent.makeRestartActivityTask(tela))
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (vm: VirtualMachineError) {
            throw vm
        } catch (_: Throwable) {
            // O processo precisa morrer de qualquer forma para não ficar numa conexão Room invalidada.
        } finally {
            encerrarProcesso()
        }
    }

    val fabrica = SupportSQLiteOpenHelper.Factory { c ->
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(c.context)
                .name(c.name)
                .callback(Guarda(c.context, c.name, c.callback))
                .noBackupDirectory(c.useNoBackupDirectory)
                .allowDataLossOnRecovery(c.allowDataLossOnRecovery)
                .build(),
        )
    }

    internal class Guarda(
        private val context: Context,
        private val nome: String?,
        private val dono: SupportSQLiteOpenHelper.Callback,
    ) : SupportSQLiteOpenHelper.Callback(dono.version) {
        // Um aviso atrasado da conexão velha chega num invólucro novo, já fechado, e não pode levar embora o arquivo novo em uso.
        private var ultimaAberta: SupportSQLiteDatabase? = null

        override fun onConfigure(db: SupportSQLiteDatabase) {
            synchronized(trava) { ultimaAberta = db }
            dono.onConfigure(db)
        }
        override fun onCreate(db: SupportSQLiteDatabase) = dono.onCreate(db)
        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = dono.onUpgrade(db, oldVersion, newVersion)
        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = dono.onDowngrade(db, oldVersion, newVersion)
        override fun onOpen(db: SupportSQLiteDatabase) = dono.onOpen(db)
        override fun onCorruption(db: SupportSQLiteDatabase) {
            if (nome == null || nome == ":memory:") dono.onCorruption(db) else guardar(context, db) { ultimaAberta }
        }
    }

    /** A marca para a tela: acende também se o dano aparecer com o app aberto. */
    fun observar(context: Context): StateFlow<DanoNoBanco?> {
        if (inicializado) return estado
        return synchronized(trava) {
            if (!inicializado) {
                estado.compareAndSet(null, ler(context))
                inicializado = true
            }
            estado
        }
    }

    internal fun chaveSentinelaRecuperacao(vista: DanoNoBanco): String =
        "$PREFIXO_SENTINELA_RECUPERACAO${vista.hora}:${vista.arquivo}"

    internal fun codigoSentinelaRestore(permitirEncaixe: Boolean?): Long = when (permitirEncaixe) {
        true -> SENTINELA_RESTORE_ENCAIXE_TRUE
        false -> SENTINELA_RESTORE_ENCAIXE_FALSE
        null -> SENTINELA_RESTORE_ENCAIXE_NULL
    }

    /** Marca a intenção de recuperação em disco antes de `trabalho()`, preservando `hora`/`arquivo`/`mover_falhou = false`. */
    internal fun marcarRecuperacaoEmCurso(context: Context, vista: DanoNoBanco): Boolean {
        return synchronized(trava) {
            if (ler(context) != vista) return@synchronized false
            gravar(context, vista, moverFalhou = false, recuperacaoEmCurso = true, posTrabalhoConcluido = false)
        }
    }

    /** Limpa apenas `recuperacao_em_curso` quando a tentativa falhou antes do commit, mantendo [vista]. */
    internal fun limparRecuperacaoEmCurso(context: Context, vista: DanoNoBanco): Boolean {
        return synchronized(trava) {
            if (ler(context) != vista) return@synchronized false
            gravar(context, vista, moverFalhou = false, recuperacaoEmCurso = false, posTrabalhoConcluido = false)
        }
    }

    /** Registra que o pós-trabalho (incluindo `AvisoLimpezaPosDano`) terminou antes de chamar [tirar]. */
    internal fun marcarPosTrabalhoConcluido(context: Context, vista: DanoNoBanco): Boolean {
        return synchronized(trava) {
            if (ler(context) != vista || !lerRecuperacaoEmCurso(context)) return@synchronized false
            gravar(context, vista, moverFalhou = false, recuperacaoEmCurso = true, posTrabalhoConcluido = true)
        }
    }

    internal fun temRecuperacaoEmCurso(context: Context, vista: DanoNoBanco): Boolean {
        val dados = preferencias(context).all
        return (dados["arquivo"] as? String) == vista.arquivo &&
            ((dados["hora"] as? Long) ?: 0L) == vista.hora &&
            dados[CHAVE_RECUPERACAO_EM_CURSO] == true
    }

    internal fun recuperacaoEmCurso(context: Context): DanoNoBanco? {
        return synchronized(trava) {
            ler(context)?.takeIf { lerRecuperacaoEmCurso(context) }
        }
    }

    internal fun posTrabalhoConcluido(context: Context, vista: DanoNoBanco): Boolean {
        return synchronized(trava) {
            ler(context) == vista && lerRecuperacaoEmCurso(context) && lerPosTrabalhoConcluido(context)
        }
    }

    /** Indica se a conexão Room foi trocada em uso e [tirar] precisará reabrir e encerrar o processo. */
    internal fun precisaReabrirAoTirar(): Boolean = synchronized(trava) { trocadoEmUso }

    /** Grava a sentinela na mesma transação SQLite já aberta apenas se [vista] ainda estiver em recuperação. */
    internal fun gravarSentinelaSeRecuperando(context: Context, db: AppDatabase, vista: DanoNoBanco, codigo: Long) {
        if (recuperacaoEmCurso(context) != vista) return
        db.openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO inbound_events(eventKey, receivedAt) VALUES (?, ?)",
            arrayOf<Any>(chaveSentinelaRecuperacao(vista), codigo),
        )
    }

    /** Tira a marca só se ainda for a que a dona viu: um dano novo no meio do caminho fica. */
    fun tirar(context: Context, vista: DanoNoBanco, aposLimpar: () -> Unit = {}): Boolean {
        val precisaReabrir: Boolean
        synchronized(trava) {
            if (ler(context) != vista || !gravar(context, null)) return false
            RobotAlerts(context).cancelDataDamaged()
            precisaReabrir = trocadoEmUso
            // Com troca em uso, mantém a tela de dano durante o reinício para não consumir AvisoLimpezaPosDano.
            if (!precisaReabrir) estado.value = null
        }
        try {
            try {
                aposLimpar()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                // Melhor esforço: a marca já saiu do disco; segue para eventual reabertura.
            }
            if (precisaReabrir) {
                try {
                    reabrirApp(context)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (vm: VirtualMachineError) {
                    throw vm
                } catch (_: Throwable) {
                    // Se reabrirApp falhar sem matar o processo, o finally sincroniza estado.value se ler == null.
                }
            }
        } finally {
            // Se reabrirApp retornar ou aposLimpar/reabrirApp relançar erro fatal, só limpa se nenhum dano novo surgiu.
            if (precisaReabrir) {
                synchronized(trava) {
                    if (ler(context) == null) estado.value = null
                }
            }
        }
        return true
    }

    /**
     * Se a guarda anterior deixou arquivos residuais em [principal] (ou `mover` falhou e ficou pendente), conclui a guarda
     * antes de restaurar/zerar. Não mexe em banco saudável cuja marca já foi guardada com sucesso.
     * Devolve a marca corrente (atualizada se precisou escolher um nome livre).
     */
    internal fun prepararRecuperacao(context: Context, db: AppDatabase, vista: DanoNoBanco): DanoNoBanco {
        var fechamentos = 0
        var fechadaAposUltimoClose = false
        var marcarTrocadoEmUso = false
        while (true) {
            var estavaAberta = false
            val resultado: DanoNoBanco? = synchronized(trava) {
                if (marcarTrocadoEmUso) {
                    // Fechar o openHelper quebra o InvalidationTracker do Room 2.6.1; força reabrir o processo ao sair.
                    trocadoEmUso = true
                    marcarTrocadoEmUso = false
                }
                if (ler(context) != vista) return@synchronized vista
                val nome = db.openHelper.databaseName?.takeUnless { it == ":memory:" } ?: return@synchronized vista
                val principal = context.getDatabasePath(nome)
                val destinoOriginal = File(principal.parentFile, vista.arquivo)
                val moverFalhou = lerMoverFalhou(context)
                val ladosExistentes = LADOS.filter { File(principal.path + it).exists() }
                val ladosOrfaos = !principal.exists() && ladosExistentes.isNotEmpty()
                val pendentePrincipal = (moverFalhou || !destinoOriginal.isFile) && (principal.exists() || ladosExistentes.isNotEmpty())
                val abertaAgora = db.isOpen
                val podeFechar = fechamentos == 0 || (abertaAgora && fechadaAposUltimoClose && fechamentos < MAX_FECHAMENTOS_PREPARO)
                if (!ladosOrfaos && !pendentePrincipal) {
                    if (podeFechar && (trocadoEmUso || (abertaAgora && !principal.exists()))) {
                        estavaAberta = abertaAgora
                        // Fechar o openHelper quebra o InvalidationTracker do Room 2.6.1; força reabrir o processo ao sair.
                        trocadoEmUso = true
                        return@synchronized null
                    }
                    if (moverFalhou && !gravar(context, vista, moverFalhou = false)) {
                        throw SQLiteException("Não deu para atualizar o registro do arquivo danificado")
                    }
                    return@synchronized vista
                }
                if (podeFechar) {
                    estavaAberta = abertaAgora
                    if (abertaAgora) {
                        // Fechar o openHelper quebra o InvalidationTracker do Room 2.6.1; força reabrir o processo ao sair.
                        trocadoEmUso = true
                    }
                    return@synchronized null
                }
                val destinoLivre = if (ladosOrfaos) {
                    ladosExistentes.none { File(destinoOriginal.path + it).exists() }
                } else {
                    !destinoOriginal.exists() && LADOS.none { File(destinoOriginal.path + it).exists() }
                }
                val danoAtual: DanoNoBanco
                val destino: File
                if (destinoLivre) {
                    danoAtual = vista
                    destino = destinoOriginal
                } else {
                    val hora = proximaHoraLivre(principal)
                    destino = File(principal.path + SUFIXO + hora)
                    danoAtual = DanoNoBanco(hora, destino.name)
                    if (!gravar(context, danoAtual, moverFalhou = true)) {
                        throw SQLiteException("Não deu para registrar o arquivo danificado")
                    }
                    estado.value = danoAtual
                }
                try {
                    mover(principal, destino) { gravar(context, danoAtual, moverFalhou = true) }
                } catch (falha: Throwable) {
                    if (danoAtual != vista && tentarMelhorEsforco(false) { gravar(context, vista, moverFalhou = true) }) {
                        estado.value = vista
                    }
                    throw falha
                }
                if (!gravar(context, danoAtual, moverFalhou = false)) {
                    throw SQLiteException("Não deu para atualizar o registro do arquivo danificado")
                }
                estado.value = danoAtual
                podarGuardados(principal, danoAtual.hora)
                danoAtual
            }
            if (resultado != null) return resultado
            // Fecha o openHelper fora de trava para não inverter a ordem com OpenHelper.lock -> onCorruption -> guardar().
            val abertaAntesDeFechar = estavaAberta || tentarMelhorEsforco(false) { db.isOpen }
            val fechouOk = tentarMelhorEsforco(false) {
                db.openHelper.close()
                true
            }
            fechadaAposUltimoClose = fechouOk && !tentarMelhorEsforco(true) { db.isOpen }
            marcarTrocadoEmUso = abertaAntesDeFechar
            fechamentos++
        }
    }

    /** Arquivos já guardados ao lado do banco [nome]. */
    fun guardados(context: Context, nome: String): List<File> = aoLado(context.getDatabasePath(nome))

    private fun aoLado(principal: File): List<File> =
        principal.parentFile?.listFiles { f -> f.name.startsWith(principal.name + SUFIXO) }.orEmpty().toList()

    private fun preferencias(context: Context) = context.getSharedPreferences(PREFERENCIAS, Context.MODE_PRIVATE)

    private fun existeConjunto(principal: File, hora: Long): Boolean {
        val base = principal.path + SUFIXO + hora
        return (listOf("") + LADOS).any { File(base + it).exists() }
    }

    private fun proximaHoraLivre(principal: File): Long {
        var hora = System.currentTimeMillis()
        while (existeConjunto(principal, hora)) hora++
        return hora
    }

    private fun ler(context: Context): DanoNoBanco? {
        val p = preferencias(context)
        return p.getString("arquivo", null)?.let { DanoNoBanco(p.getLong("hora", 0L), it) }
    }

    private fun lerMoverFalhou(context: Context): Boolean =
        preferencias(context).getBoolean("mover_falhou", false)

    private fun lerRecuperacaoEmCurso(context: Context): Boolean =
        preferencias(context).getBoolean(CHAVE_RECUPERACAO_EM_CURSO, false)

    private fun lerPosTrabalhoConcluido(context: Context): Boolean =
        preferencias(context).getBoolean(CHAVE_POS_TRABALHO_CONCLUIDO, false)

    private fun gravar(
        context: Context,
        dano: DanoNoBanco?,
        moverFalhou: Boolean = false,
        recuperacaoEmCurso: Boolean = false,
        posTrabalhoConcluido: Boolean = false,
    ): Boolean {
        val anterior = ler(context)
        val anteriorMoverFalhou = lerMoverFalhou(context)
        val anteriorRecuperacaoEmCurso = lerRecuperacaoEmCurso(context)
        val anteriorPosTrabalhoConcluido = lerPosTrabalhoConcluido(context)
        fun montar(
            valor: DanoNoBanco?,
            pendente: Boolean,
            emCurso: Boolean,
            posConcluido: Boolean,
        ) = preferencias(context).edit().clear().apply {
            if (valor != null) {
                putLong("hora", valor.hora).putString("arquivo", valor.arquivo)
                if (pendente) putBoolean("mover_falhou", true)
                if (emCurso) putBoolean(CHAVE_RECUPERACAO_EM_CURSO, true)
                if (posConcluido) putBoolean(CHAVE_POS_TRABALHO_CONCLUIDO, true)
            }
        }
        if (montar(dano, moverFalhou, recuperacaoEmCurso, posTrabalhoConcluido).commit()) return true
        // O commit que falha muda a memória e não desfaz: sem repor, a segunda tentativa da dona não faria nada.
        montar(anterior, anteriorMoverFalhou, anteriorRecuperacaoEmCurso, anteriorPosTrabalhoConcluido).commit()
        return false
    }

    internal fun guardar(
        context: Context,
        db: SupportSQLiteDatabase,
        ultimaAberta: () -> SupportSQLiteDatabase? = { null },
    ): Unit = synchronized(trava) {
        if (db in tratadas) return
        if (!db.isOpen && ultimaAberta()?.isOpen == true) return
        val principal = File(requireNotNull(db.path))
        val hora = proximaHoraLivre(principal)
        val destino = File(principal.path + SUFIXO + hora)
        val anterior = ler(context)
        val anteriorMoverFalhou = lerMoverFalhou(context)
        val anteriorRecuperacaoEmCurso = lerRecuperacaoEmCurso(context)
        val anteriorPosTrabalhoConcluido = lerPosTrabalhoConcluido(context)
        val dano = DanoNoBanco(hora, destino.name)
        var efeitoIrreversivel = false
        var fechouAberta = false
        var moveu = false
        var copiaMarcada = false
        try {
            // Ordem que importa: marca durável, robô desligado e só então mexer no arquivo.
            if (!gravar(context, dano)) throw SQLiteException("Não deu para registrar o dano; nada foi movido")
            efeitoIrreversivel = true
            clearLocalDataAndStopRobotExtras(context) {
                MessagingSettings(context).run {
                    clearLocalData()
                    operationalEnabled = false
                }
            }
            val aberta = db.isOpen
            try {
                db.close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                // Mesmo se fechar a conexão falhar, segue guardando os arquivos danificados.
            } finally {
                fechouAberta = aberta
            }
            // O SQLite pode já ter consumido o -wal ao fechar a conexão com defeito (as páginas válidas vão para o
            // arquivo principal). Guarda o que existir neste momento.
            mover(principal, destino) {
                copiaMarcada = true
                gravar(context, dano, moverFalhou = true)
            }
            moveu = true
            if (aberta) {
                tratadas.add(db)
                trocadoEmUso = true
            }
            if (copiaMarcada && !gravar(context, dano, moverFalhou = false)) {
                throw SQLiteException("Não deu para atualizar o registro do arquivo danificado")
            }
        } catch (falha: Throwable) {
            if (efeitoIrreversivel) {
                // Depois de desligar/apagar o robô ou fechar a conexão, não pode esconder o dano revertendo a marca.
                if (fechouAberta) {
                    tratadas.add(db)
                    trocadoEmUso = true
                }
                estado.value = dano
                inicializado = true
                if (!moveu) {
                    try {
                        gravar(context, dano, moverFalhou = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (vm: VirtualMachineError) {
                        throw vm
                    } catch (_: Throwable) {
                        // Melhor esforço: não esconde `falha` nem reverte o dano já marcado.
                    }
                }
                try {
                    RobotAlerts(context).raiseDataDamaged()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (vm: VirtualMachineError) {
                    throw vm
                } catch (_: Throwable) {
                    // Melhor esforço: não esconde `falha` quando só o alerta falhou.
                }
            } else {
                gravar(
                    context,
                    anterior,
                    anteriorMoverFalhou,
                    anteriorRecuperacaoEmCurso,
                    anteriorPosTrabalhoConcluido,
                )
                estado.value = anterior
            }
            throw falha
        }
        estado.value = dano
        inicializado = true
        RobotAlerts(context).raiseDataDamaged()
        podarGuardados(principal, hora)
    }

    private fun podarGuardados(principal: File, preservarHora: Long) {
        // Fica o de agora e, dos outros, o maior: num dano atrás do outro, os novos nascem quase vazios.
        aoLado(principal).groupBy { it.name.removePrefix(principal.name + SUFIXO).substringBefore('-') }
            .filterKeys { it != preservarHora.toString() }
            .entries.sortedWith(compareByDescending<Map.Entry<String, List<File>>> { c -> c.value.sumOf { it.length() } }.thenByDescending { it.key.toLongOrNull() })
            .drop(CONJUNTOS_GUARDADOS - 1)
            .forEach { conjunto -> conjunto.value.forEach { it.delete() } }
    }

    /** Tudo ou nada: renomeia; o que não renomear é copiado e só some depois de TODAS as cópias darem certo. */
    private fun mover(de: File, para: File, aoIniciarCopia: () -> Boolean = { true }) {
        val renomeados = mutableListOf<Pair<File, File>>()
        val copiados = mutableListOf<Pair<File, File>>()
        var copiaMarcada = false
        try {
            for (lado in listOf("") + LADOS) {
                val par = File(de.path + lado) to File(para.path + lado)
                if (!par.first.exists()) continue
                if (renomear(par.first, par.second)) {
                    renomeados += par
                } else {
                    if (!copiaMarcada) {
                        if (!aoIniciarCopia()) {
                            throw SQLiteException("Não deu para registrar início da cópia do arquivo danificado")
                        }
                        copiaMarcada = true
                    }
                    copiados += par
                    par.first.copyTo(par.second)
                }
            }
            copiados.forEach {
                if (!it.first.delete() && it.first.exists()) throw SQLiteException("Arquivo copiado, mas o original não saiu")
            }
        } catch (falha: Exception) {
            fun restaurarArquivo(guardado: File, original: File) {
                val voltou = try {
                    renomear(guardado, original)
                } catch (_: Exception) {
                    false
                }
                if (!voltou && guardado.isFile) {
                    try {
                        guardado.copyTo(original, overwrite = true)
                        if (original.isFile && original.length() == guardado.length()) {
                            guardado.delete()
                        }
                    } catch (error: Exception) {
                        // Mantém o arquivo guardado intacto se a cópia de volta falhar.
                        Log.w("BancoDanificado", "não consegui restaurar arquivo do banco no rollback: ${error.javaClass.simpleName}")
                    }
                }
            }
            // Um original que já saiu volta da cópia; só se apaga a cópia de quem continua no lugar.
            copiados.forEach { (original, copia) ->
                if (original.exists()) copia.delete() else restaurarArquivo(copia, original)
            }
            renomeados.forEach { (original, destino) ->
                restaurarArquivo(destino, original)
            }
            if (falha is CancellationException) throw falha
            throw SQLiteException("Não deu para guardar o arquivo danificado; nada foi apagado", falha)
        }
    }
}
