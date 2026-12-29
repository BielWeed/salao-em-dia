package com.barberflow.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.messaging.BrokenDisk
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.diskBoolean
import com.barberflow.app.messaging.sharedPrefsDiskText
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BancoDanificadoSigkillTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(conteudo)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var conteudo: (@Composable () -> Unit)? = null
    }
}

private const val TITULO_DANO = "Os dados deste celular se danificaram"

/** Cobertura de SIGKILL nos fluxos de guarda (`copyTo`) e pós-commit SQLite (`tirar()`). */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BancoDanificadoSigkill0595Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val avisoPrefs get() = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)
    private var controller: ActivityController<BancoDanificadoSigkillTestActivity>? = null
    private var aberto: AppDatabase? = null

    private val renomearOriginal = BancoDanificado.renomear
    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso

    private data class CommitSnapshot(
        val ok: Boolean,
        val moverFalhouNoDisco: Boolean,
        val principalExistia: Boolean,
        val guardadosNoDisco: Int,
        val walOrfaoExistia: Boolean = false,
        val walGuardadoExistia: Boolean = false,
    )

    @Before fun preparar() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        AvisoLimpezaPosDano.resetMemoryForTest()
    }

    @After fun encerrar() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        BancoDanificadoSigkillTestActivity.conteudo = null
        BancoDanificado.renomear = renomearOriginal
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        AvisoLimpezaPosDano.resetMemoryForTest()
        aberto?.close()
    }

    private fun abrir() = AppDatabase.open(context).also { aberto = it }

    private fun semear(): Unit = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        try {
            db.dao().saveClient(ClientEntity("antigo", "Cliente Antigo", "(11) 90000-1001"))
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        } finally {
            db.close()
        }
    }

    private fun estragarCabecalho(): ByteArray {
        val bytes = principal.readBytes()
        val lixo = "ISTO-NAO-E-UM-BANCO ".toByteArray()
        for (i in 0 until 100) bytes[i] = lixo[i % lixo.size]
        principal.writeBytes(bytes)
        return bytes
    }

    private fun nomesGuardados(): List<String> =
        principal.parentFile?.listFiles { f -> f.name.startsWith("barber-flow.db.danificado-") }.orEmpty().map { it.name }.sorted()

    private fun clientes(db: AppDatabase) = runBlocking { db.dao().clients().first().map { it.name } }

    private fun garantirDanoNaAbertura(db: AppDatabase) {
        val erro = try {
            clientes(db)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        assertNotNull(
            "onCorruption deve popular BancoDanificado; erro=$erro",
            BancoDanificado.observar(context).value,
        )
    }

    private fun spyMarcaContext(
        walOrfao: File? = null,
        walGuardado: File? = null,
        commits: MutableList<CommitSnapshot>,
    ): Context {
        val realContext = context
        return object : ContextWrapper(realContext) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = realContext.getSharedPreferences(name, mode)
                if (name != "banco_danificado") return delegate
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun commit(): Boolean {
                                val ok = editor.commit()
                                val texto = sharedPrefsDiskText(delegate)
                                commits += CommitSnapshot(
                                    ok = ok,
                                    moverFalhouNoDisco = diskBoolean(texto, "mover_falhou") == true,
                                    principalExistia = principal.exists(),
                                    guardadosNoDisco = nomesGuardados().size,
                                    walOrfaoExistia = walOrfao?.exists() == true,
                                    walGuardadoExistia = walGuardado?.exists() == true,
                                )
                                return ok
                            }
                        }
                    }
                }
            }
        }
    }

    private fun gravarMarca(
        dano: DanoNoBanco,
        moverFalhou: Boolean = false,
        recuperacaoEmCurso: Boolean = false,
        posTrabalhoConcluido: Boolean = false,
    ) {
        val ok = marca.edit().clear()
            .putLong("hora", dano.hora)
            .putString("arquivo", dano.arquivo)
            .apply {
                if (moverFalhou) putBoolean("mover_falhou", true)
                if (recuperacaoEmCurso) putBoolean("recuperacao_em_curso", true)
                if (posTrabalhoConcluido) putBoolean("pos_trabalho_concluido", true)
            }
            .commit()
        assertTrue("falha ao plantar marca de teste", ok)
    }

    private fun montar(content: @Composable () -> Unit): BancoDanificadoSigkillTestActivity {
        BancoDanificadoSigkillTestActivity.conteudo = content
        val started = Robolectric.buildActivity(BancoDanificadoSigkillTestActivity::class.java).setup()
        controller = started
        assentar()
        return started.get()
    }

    private fun assentar() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            medir()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun medir() {
        raizes().forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun raizes(): List<RootForTest> {
        val activity = controller?.get() ?: return emptyList()
        val janelas = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return janelas.filter { it.isAttachedToWindow }.mapNotNull { achar(it) }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun achar(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) achar(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun SemanticsNode.arvore(): Sequence<SemanticsNode> = sequence {
        yield(this@arvore)
        children.forEach { yieldAll(it.arvore()) }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun nos(): List<SemanticsNode> = raizes().flatMap { it.semanticsOwner.rootSemanticsNode.arvore().toList() }

    private fun textos(): List<String> =
        nos().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    private fun desligado(rotulo: String) = nos().any { no ->
        no.config.contains(SemanticsProperties.Disabled) &&
            no.arvore().any { f -> f.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
    }

    private fun esperar(oQue: () -> String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 120) {
            Thread.sleep(25)
            assentar()
        }
        assertTrue(oQue(), condicao())
    }

    private fun BancoDanificadoSigkillTestActivity.mostra(texto: String) =
        esperar({ "esperava '$texto'; tem: ${textos()}; dano=${BancoDanificado.observar(context).value}; marca=${marca.all}" }) {
            textos().any { it.contains(texto) }
        }

    private fun BancoDanificadoSigkillTestActivity.tocar(rotulo: String) {
        fun botao() = nos().asReversed().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.arvore().any { f -> f.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
        }
        esperar({ "sem botão '$rotulo'; tem: ${textos()}" }) { botao() != null }
        botao()!!.config[SemanticsActions.OnClick].action!!.invoke()
        assentar()
    }

    private fun BancoDanificadoSigkillTestActivity.escolherArquivo(bytes: ByteArray) {
        val uri = Uri.parse("content://teste/copia-${bytes.size}.json")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))
        tocar("Restaurar uma cópia")
        val pedido = shadowOf(this).nextStartedActivityForResult
        shadowOf(this).receiveResult(pedido.intent, Activity.RESULT_OK, Intent().setData(uri))
        assentar()
    }

    private fun copiaBoa(): ByteArray = runBlocking {
        val origem = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            origem.dao().saveSettings(BotSettingsEntity())
            origem.dao().saveClient(ClientEntity("da-copia", "Cliente Da Copia", "(11) 90000-2002"))
            val saida = ByteArrayOutputStream()
            LocalDataTransfer(origem).exportToStream(saida, context)
            saida.toByteArray()
        } finally {
            origem.close()
        }
    }

    @Test(timeout = 30_000) fun `guardar grava mover_falhou antes de copyTo e limpa apos remover original`() {
        semear()
        val commits = mutableListOf<CommitSnapshot>()
        val spy = spyMarcaContext(commits = commits)
        BancoDanificado.renomear = { _, _ -> false }
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        val esperado = principal.readBytes()

        BancoDanificado.guardar(spy, conexao)

        assertEquals("esperava commit inicial, mover_falhou antes do copyTo e limpeza final", 3, commits.size)
        assertFalse(commits[0].moverFalhouNoDisco)
        assertTrue("mover_falhou precisa estar no disco antes do copyTo", commits[1].ok && commits[1].moverFalhouNoDisco)
        assertTrue(commits[1].principalExistia)
        assertEquals("nenhuma copia pode existir antes de gravar mover_falhou", 0, commits[1].guardadosNoDisco)
        assertTrue(commits[2].ok && !commits[2].moverFalhouNoDisco)
        assertFalse(commits[2].principalExistia)
        assertTrue("arquivo principal guardado deve existir apos remover original", commits[2].guardadosNoDisco >= 1)
        val arquivoSalvo = requireNotNull(marca.getString("arquivo", null))
        assertArrayEquals(esperado, File(principal.parentFile, arquivoSalvo).readBytes())
        assertFalse(marca.getBoolean("mover_falhou", false))
    }

    @Test(timeout = 30_000) fun `guardar aborta antes de copyTo quando gravar mover_falhou falha`() {
        semear()
        val disco = BrokenDisk(marca)
        var quebrou = false
        BancoDanificado.renomear = { _, _ ->
            if (!quebrou) {
                quebrou = true
                disco.breakIt()
            }
            false
        }
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        val esperado = principal.readBytes()

        val tentativa = try {
            runCatching { BancoDanificado.guardar(context, conexao) }
        } finally {
            disco.heal()
        }

        assertTrue(quebrou)
        assertTrue("falha ao marcar inicio da copia precisa subir", tentativa.exceptionOrNull() is SQLiteException)
        assertTrue("sem gravar mover_falhou, nenhuma copia pode nascer", nomesGuardados().isEmpty())
        assertArrayEquals(esperado, principal.readBytes())
    }

    @Test(timeout = 30_000) fun `prepararRecuperacao grava mover_falhou antes de copyTo e move principal corrompido sem tocar em banco saudavel`() {
        semear()
        val estragado = estragarCabecalho()
        val horaOriginal = 1_000L
        val arquivoOriginal = "barber-flow.db.danificado-$horaOriginal"
        File(principal.parentFile, arquivoOriginal).writeBytes(estragado)
        val vistaOriginal = DanoNoBanco(horaOriginal, arquivoOriginal)
        gravarMarca(vistaOriginal, moverFalhou = true)
        val db = abrir()

        // Simula SIGKILL apos copyTo e antes de delete: destinoOriginal ja existe e principal corrompido tambem.
        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vistaOriginal)

        assertTrue("precisa escolher novo destino livre sem sobrescrever a copia parcial", vistaAtual != vistaOriginal)
        assertFalse(principal.exists())
        assertFalse(marca.getBoolean("mover_falhou", false))
        assertArrayEquals(estragado, File(principal.parentFile, vistaAtual.arquivo).readBytes())
        assertArrayEquals(estragado, File(principal.parentFile, arquivoOriginal).readBytes())

        // Banco saudavel recriado apos a guarda concluida nao pode ser tocado em nova preparacao.
        runBlocking { db.dao().saveClient(ClientEntity("saudavel", "Cliente Saudavel", "(11) 91111-2222")) }
        val aposSaudavel = BancoDanificado.prepararRecuperacao(context, db, vistaAtual)
        assertEquals(vistaAtual, aposSaudavel)
        assertEquals(listOf("Cliente Saudavel"), clientes(db))

        // Lados orfaos no fallback copyTo tambem gravam mover_falhou antes de copiar.
        db.openHelper.close()
        listOf("", "-wal", "-shm", "-journal").forEach { File(principal.path + it).delete() }
        val walOrfao = File(principal.path + "-wal").apply { writeText("wal-orfao") }
        val walGuardado = File(principal.parentFile, vistaAtual.arquivo + "-wal")
        val commits = mutableListOf<CommitSnapshot>()
        val spy = spyMarcaContext(walOrfao = walOrfao, walGuardado = walGuardado, commits = commits)
        BancoDanificado.renomear = { _, _ -> false }

        val vistaFinal = BancoDanificado.prepararRecuperacao(spy, db, vistaAtual)

        assertEquals(vistaAtual, vistaFinal)
        assertEquals(2, commits.size)
        assertTrue(commits[0].ok && commits[0].moverFalhouNoDisco && commits[0].walOrfaoExistia && !commits[0].walGuardadoExistia)
        assertTrue(commits[1].ok && !commits[1].moverFalhouNoDisco && !commits[1].walOrfaoExistia && commits[1].walGuardadoExistia)
        assertEquals("wal-orfao", walGuardado.readText())
    }

    @Test(timeout = 30_000) fun `mover_falhou true com principal ja apagado limpa flag sem apagar novo banco`() {
        val db = abrir()
        val hora = 2_000L
        val arquivo = "barber-flow.db.danificado-$hora"
        val guardado = File(principal.parentFile, arquivo).apply {
            parentFile!!.mkdirs()
            writeText("antigo-corrompido")
        }
        assertFalse(principal.exists())
        val vista = DanoNoBanco(hora, arquivo)
        gravarMarca(vista, moverFalhou = true)

        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)

        assertEquals(vista, vistaAtual)
        assertFalse(marca.getBoolean("mover_falhou", false))
        assertFalse(diskBoolean(sharedPrefsDiskText(marca), "mover_falhou") == true)
        assertEquals("antigo-corrompido", guardado.readText())

        runBlocking { db.dao().saveClient(ClientEntity("novo", "Novo Banco", "(11) 92222-3333")) }
        val repetida = BancoDanificado.prepararRecuperacao(context, db, vista)
        assertEquals(vista, repetida)
        assertEquals(listOf("Novo Banco"), clientes(db))
    }

    @Test(timeout = 30_000) fun `SIGKILL pos-commit de restaurar antes de tirar destrava app no boot e preserva dados`() {
        val db = abrir()
        val vista = DanoNoBanco(3_000L, "barber-flow.db.danificado-3000")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        runBlocking {
            db.dao().saveClient(ClientEntity("da-copia", "Cliente Da Copia", "(11) 90000-2002"))
            db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE))
        }
        salvarPermitirEncaixe(context, false)
        MessagingSettings(context).operationalEnabled = true
        gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = false)

        val tela = montar { OperationalApp(db) }

        tela.mostra("Hoje")
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
        assertEquals(listOf("Cliente Da Copia"), clientes(db))
        assertTrue("permitirEncaixe deve ser restaurado para true", permitirEncaixe(context))
        assertFalse("robo deve permanecer desligado", MessagingSettings(context).operationalEnabled)
        esperar({ "sentinela deve ser apagada apos tirar()" }) { runBlocking { db.dao().inboundEventAt(chave) } == null }
        assertTrue(RobotWatchState(context).activeOwnSpeechCutoff() > 0L)
    }

    @Test(timeout = 30_000) fun `reconciliar restaurar aplica codigos false e null de permitirEncaixe`() {
        val db = abrir()
        val vistaFalse = DanoNoBanco(3_100L, "barber-flow.db.danificado-3100")
        val chaveFalse = BancoDanificado.chaveSentinelaRecuperacao(vistaFalse)
        salvarPermitirEncaixe(context, true)
        gravarMarca(vistaFalse, recuperacaoEmCurso = true, posTrabalhoConcluido = false)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chaveFalse, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_FALSE)) }

        assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vistaFalse) })
        assertFalse(permitirEncaixe(context))
        assertTrue(marca.all.isEmpty())
        assertNull(runBlocking { db.dao().inboundEventAt(chaveFalse) })

        val vistaNull = DanoNoBanco(3_200L, "barber-flow.db.danificado-3200")
        val chaveNull = BancoDanificado.chaveSentinelaRecuperacao(vistaNull)
        val encaixePrefs = context.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        salvarPermitirEncaixe(context, false)
        assertTrue(encaixePrefs.contains("permitir_encaixe"))
        gravarMarca(vistaNull, recuperacaoEmCurso = true, posTrabalhoConcluido = false)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chaveNull, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL)) }

        assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vistaNull) })
        assertFalse("sentinela null deve limpar chave de permitir_encaixe", encaixePrefs.contains("permitir_encaixe"))
        assertTrue(permitirEncaixe(context))
        assertTrue(marca.all.isEmpty())
        assertNull(runBlocking { db.dao().inboundEventAt(chaveNull) })
    }

    @Test(timeout = 30_000) fun `SIGKILL pos-commit de comecarDoZero preserva AvisoLimpezaPosDano com pos_trabalho_concluido true`() {
        val db = abrir()
        val vista = DanoNoBanco(4_000L, "barber-flow.db.danificado-4000")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE)) }
        assertTrue(avisoPrefs.edit().putString("aviso", ERASE_PREFERENCES_CLEANUP_NOTICE).commit())
        AvisoLimpezaPosDano.resetMemoryForTest()
        gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = true)

        val tela = montar { OperationalApp(db) }

        tela.mostra("Hoje")
        tela.mostra(ERASE_PREFERENCES_CLEANUP_NOTICE)
        esperar({ "aviso duravel deveria ser consumido apos exibir" }) { !avisoPrefs.contains("aviso") }
        assertTrue(marca.all.isEmpty())
        esperar({ "sentinela deve ser apagada apos tirar()" }) { runBlocking { db.dao().inboundEventAt(chave) } == null }
    }

    @Test(timeout = 30_000) fun `SIGKILL pos-commit de comecarDoZero preserva AvisoLimpezaPosDano com pos_trabalho_concluido false e BrokenDisk`() {
        val db = abrir()
        val vista = DanoNoBanco(4_100L, "barber-flow.db.danificado-4100")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE)) }
        val robotPrefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        MessagingSettings(context).operationalEnabled = true
        val disco = BrokenDisk(robotPrefs)
        disco.breakIt()
        try {
            AvisoLimpezaPosDano.resetMemoryForTest()
            gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = false)

            val tela = montar { OperationalApp(db) }

            tela.mostra("Hoje")
            tela.mostra(ERASE_PREFERENCES_CLEANUP_NOTICE)
            esperar({ "aviso duravel deveria ser limpo apos exibicao" }) { !avisoPrefs.contains("aviso") }
            assertTrue(marca.all.isEmpty())
            esperar({ "sentinela deve ser apagada apos tirar()" }) { runBlocking { db.dao().inboundEventAt(chave) } == null }
        } finally {
            disco.heal()
        }
    }

    @Test(timeout = 30_000) fun `SIGKILL antes do commit SQLite mantem tela de dano e libera botoes`() {
        val db = abrir()
        runBlocking { db.dao().saveClient(ClientEntity("preservado", "Cliente Ainda La", "(11) 93333-4444")) }
        val vista = DanoNoBanco(5_000L, "barber-flow.db.danificado-5000")
        gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = false)

        val tela = montar { OperationalApp(db) }

        tela.mostra(TITULO_DANO)
        esperar({ "recuperacao_em_curso deve ser limpo quando nao ha sentinela" }) {
            !marca.getBoolean("recuperacao_em_curso", false) &&
                !desligado("Restaurar uma cópia") &&
                !desligado("Começar do zero")
        }
        assertEquals(vista.hora, marca.getLong("hora", 0L))
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertEquals(listOf("Cliente Ainda La"), clientes(db))
    }

    @Test(timeout = 30_000) fun `dano novo vista2 nao e limpo pela sentinela antiga vista1`() {
        val db = abrir()
        val vista1 = DanoNoBanco(6_000L, "barber-flow.db.danificado-6000")
        val vista2 = DanoNoBanco(6_100L, "barber-flow.db.danificado-6100")
        val chave1 = BancoDanificado.chaveSentinelaRecuperacao(vista1)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave1, BancoDanificado.SENTINELA_ERASE)) }
        gravarMarca(vista2, recuperacaoEmCurso = true, posTrabalhoConcluido = false)

        assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista1) })
        assertEquals(vista2, BancoDanificado.observar(context).value)
        assertTrue(marca.getBoolean("recuperacao_em_curso", false))
        assertEquals(0L, runBlocking { db.dao().inboundEventAt(chave1) })

        // gravarSentinelaSeRecuperando para vista1 tambem nao grava quando a marca ativa e vista2.
        BancoDanificado.gravarSentinelaSeRecuperando(context, db, vista1, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE)
        assertEquals(0L, runBlocking { db.dao().inboundEventAt(chave1) })

        // Reconciliar vista2 sem sentinela propria apenas limpa recuperacao_em_curso e mantem vista2.
        assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista2) })
        assertEquals(vista2, BancoDanificado.observar(context).value)
        assertEquals(vista2.arquivo, marca.getString("arquivo", null))
        assertFalse(marca.getBoolean("recuperacao_em_curso", false))
        assertEquals(0L, runBlocking { db.dao().inboundEventAt(chave1) })
    }

    @Test(timeout = 30_000) fun `DadosDanificadosTela nao abre banco quando recuperacao_em_curso e false`() {
        val vista = DanoNoBanco(7_000L, "barber-flow.db.danificado-7000")
        gravarMarca(vista, recuperacaoEmCurso = false, posTrabalhoConcluido = false)
        val db = abrir()
        assertFalse(db.isOpen)

        val tela = montar { DadosDanificadosTela(db, vista) }

        tela.mostra(TITULO_DANO)
        assertFalse("sem recuperacao_em_curso, abrir a tela de dano nao pode abrir o banco", db.isOpen)
        assertFalse(desligado("Restaurar uma cópia"))
        assertFalse(desligado("Começar do zero"))
    }

    @Test(timeout = 30_000) fun `pruneOldInboundEvents e ConversationBindings preservam prefixo dano_recuperado`() = runBlocking {
        val db = abrir()
        val dao = db.dao()
        val dayMs = 86_400_000L
        val now = 40L * dayMs
        val cutoff = now - 30L * dayMs
        val sentinelas = listOf(
            "dano_recuperado:1:barber-flow.db.danificado-1" to 0L,
            "dano_recuperado:2:barber-flow.db.danificado-2" to 1L,
            "dano_recuperado:3:barber-flow.db.danificado-3" to 2L,
            "dano_recuperado:4:barber-flow.db.danificado-4" to 3L,
        )
        sentinelas.forEach { (chave, hora) -> dao.insertEvent(InboundEventEntity(chave, hora)) }
        dao.insertEvent(InboundEventEntity("dano_recuperado;1:fora", 0L))
        dao.insertEvent(InboundEventEntity("Dano_recuperado:1:fora", 0L))
        dao.insertEvent(InboundEventEntity("evento-antigo", 0L))

        val deleted = dao.pruneOldInboundEvents(cutoff)
        assertEquals(3, deleted)
        sentinelas.forEach { (chave, hora) ->
            assertEquals("sentinela $chave deve sobreviver a poda", hora, dao.inboundEventAt(chave))
        }

        ConversationBindings(db).observe("wa:" + "a".repeat(64), "Ana", now)
        sentinelas.forEach { (chave, hora) ->
            assertEquals("sentinela $chave deve sobreviver a observe()", hora, dao.inboundEventAt(chave))
        }
    }

    @Test(timeout = 30_000) fun `falha ao tirar na reconciliacao mantem marca e sentinela e gravar rollback preserva flags`() {
        val db = abrir()
        val vista = DanoNoBanco(8_000L, "barber-flow.db.danificado-8000")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE)) }
        gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = true)
        val disco = BrokenDisk(marca)
        disco.breakIt()

        val erro = try {
            runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) }
        } finally {
            disco.heal()
        }

        assertNotNull(erro)
        assertEquals(vista, BancoDanificado.observar(context).value)
        assertTrue("rollback de gravar deve preservar recuperacao_em_curso", BancoDanificado.temRecuperacaoEmCurso(context, vista))
        assertTrue("rollback de gravar deve preservar pos_trabalho_concluido", BancoDanificado.posTrabalhoConcluido(context, vista))
        assertEquals(BancoDanificado.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(chave) })

        // Apos o disco voltar, segunda reconciliacao conclui e limpa sentinela.
        assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
        assertTrue(marca.all.isEmpty())
        assertNull(runBlocking { db.dao().inboundEventAt(chave) })
    }

    @Test(timeout = 30_000) fun `fluxo real de restaurarCopia e comecarDoZero nao deixa sentinela presa`() {
        val bytes = copiaBoa()
        semear()
        estragarCabecalho()
        val db = abrir()
        garantirDanoNaAbertura(db)
        val tela = montar { OperationalApp(db) }
        tela.mostra(TITULO_DANO)
        val vistaRestore = requireNotNull(BancoDanificado.observar(context).value)
        val chaveRestore = BancoDanificado.chaveSentinelaRecuperacao(vistaRestore)

        tela.escolherArquivo(bytes)

        tela.mostra("Hoje")
        assertTrue(marca.all.isEmpty())
        assertEquals(listOf("Cliente Da Copia"), clientes(db))
        esperar({ "sentinela de restore deve ser apagada apos tirar()" }) { runBlocking { db.dao().inboundEventAt(chaveRestore) } == null }

        // Novo dano seguido de comecarDoZero real remove marca e sentinela e mantem estado durante reabrirApp.
        val reabriu = AtomicInteger(0)
        val marcaVaziaNoReabrir = AtomicBoolean(false)
        val estadoMantidoNoReabrir = AtomicBoolean(false)
        val sentinelaExistiaNoReabrir = AtomicBoolean(true)
        var chaveEraseRef = ""
        var vistaEraseRef: DanoNoBanco? = null
        BancoDanificado.reabrirApp = {
            marcaVaziaNoReabrir.set(marca.all.isEmpty())
            estadoMantidoNoReabrir.set(BancoDanificado.observar(context).value == vistaEraseRef)
            val existe = db.openHelper.writableDatabase
                .query("SELECT 1 FROM inbound_events WHERE eventKey = ?", arrayOf<Any>(chaveEraseRef))
                .use { it.moveToFirst() }
            sentinelaExistiaNoReabrir.set(existe)
            reabriu.incrementAndGet()
        }
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vistaErase = requireNotNull(BancoDanificado.observar(context).value)
        val chaveErase = BancoDanificado.chaveSentinelaRecuperacao(vistaErase)
        chaveEraseRef = chaveErase
        vistaEraseRef = vistaErase
        tela.mostra(TITULO_DANO)

        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")

        tela.mostra("Hoje")
        assertTrue(marca.all.isEmpty())
        assertTrue(clientes(db).isEmpty())
        esperar({ "reabrirApp deve rodar apos concluir comecarDoZero" }) { reabriu.get() == 1 }
        assertTrue("marca deve estar vazia antes de reabrirApp", marcaVaziaNoReabrir.get())
        assertTrue("estado deve permanecer preenchido durante reabrirApp", estadoMantidoNoReabrir.get())
        assertFalse("sentinela deve ter sido apagada antes de reabrirApp", sentinelaExistiaNoReabrir.get())
        assertNull(BancoDanificado.observar(context).value)
        assertNull(runBlocking { db.dao().inboundEventAt(chaveErase) })
    }

    @Test(timeout = 30_000) fun `rotacao durante restaurarCopia antes do commit preserva recuperacao_em_curso e grava sentinela`() {
        val bytes = copiaBoa()
        semear()
        estragarCabecalho()
        val db = abrir()
        garantirDanoNaAbertura(db)
        val tela = montar { OperationalApp(db) }
        tela.mostra(TITULO_DANO)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)

        val leuStream = CountDownLatch(1)
        val liberacao = CountDownLatch(1)
        val uri = Uri.parse("content://teste/copia-lenta.json")
        val streamLento = object : InputStream() {
            private val delegado = ByteArrayInputStream(bytes)
            private val sinalizado = AtomicBoolean(false)

            private fun aguardarSePrimeiro() {
                if (sinalizado.compareAndSet(false, true)) {
                    leuStream.countDown()
                    check(liberacao.await(5, TimeUnit.SECONDS)) { "liberacao do stream expirou" }
                }
            }

            override fun read(): Int {
                aguardarSePrimeiro()
                return delegado.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                aguardarSePrimeiro()
                return delegado.read(b, off, len)
            }
        }
        shadowOf(context.contentResolver).registerInputStream(uri, streamLento)
        tela.tocar("Restaurar uma cópia")
        val pedido = shadowOf(tela).nextStartedActivityForResult
        shadowOf(tela).receiveResult(pedido.intent, Activity.RESULT_OK, Intent().setData(uri))
        assentar()

        try {
            assertTrue("restaurarCopia deveria ter entrado no stream", leuStream.await(5, TimeUnit.SECONDS))
            assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
            assertNull(runBlocking { db.dao().inboundEventAt(chave) })

            // Observa gravacao atomica da sentinela durante a transacao de restore (tabela fora de WIPE_TABLES).
            db.openHelper.writableDatabase.execSQL("CREATE TABLE auditoria_sentinela (eventKey TEXT NOT NULL, receivedAt INTEGER NOT NULL)")
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER trg_auditoria_sentinela AFTER INSERT ON inbound_events " +
                    "BEGIN INSERT INTO auditoria_sentinela(eventKey, receivedAt) VALUES (NEW.eventKey, NEW.receivedAt); END",
            )

            val girada = requireNotNull(controller).recreate().get()
            assentar()
            assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
            assertTrue("rotacao antes do commit nao pode limpar recuperacao_em_curso", BancoDanificado.temRecuperacaoEmCurso(context, vista))
            assertTrue(desligado("Começar do zero") && desligado("Restaurar uma cópia"))

            liberacao.countDown()
            girada.mostra("Hoje")
            assertTrue(marca.all.isEmpty())
            assertEquals(listOf("Cliente Da Copia"), clientes(db))
            val sentinelaGravada = db.openHelper.writableDatabase
                .query("SELECT receivedAt FROM auditoria_sentinela WHERE eventKey = ?", arrayOf<Any>(chave))
                .use { if (it.moveToFirst()) it.getLong(0) else null }
            assertEquals(BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE, sentinelaGravada)
            esperar({ "sentinela de restore deve ser apagada apos tirar()" }) { runBlocking { db.dao().inboundEventAt(chave) } == null }
        } finally {
            liberacao.countDown()
        }
    }

    @Test(timeout = 30_000) fun `rotacao durante comecarDoZero com sentinela antiga nao dispara tirar nem reabrirApp prematuros`() {
        semear()
        val db = abrir()
        val reabriu = AtomicInteger(0)
        val zerarLiberado = AtomicBoolean(false)
        val reabriuAntes = AtomicBoolean(false)
        val sentinelaExistiaNoReabrir = AtomicBoolean(true)
        var chaveRef = ""
        BancoDanificado.reabrirApp = {
            if (!zerarLiberado.get()) reabriuAntes.set(true)
            val existe = db.openHelper.writableDatabase
                .query("SELECT 1 FROM inbound_events WHERE eventKey = ?", arrayOf<Any>(chaveRef))
                .use { it.moveToFirst() }
            sentinelaExistiaNoReabrir.set(existe)
            reabriu.incrementAndGet()
        }
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        chaveRef = chave
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE)) }

        val entrouZerar = CountDownLatch(1)
        val liberacao = CountDownLatch(1)
        montar {
            val dano by remember { BancoDanificado.observar(context) }.collectAsState()
            dano?.let {
                DadosDanificadosTela(
                    db = db,
                    dano = it,
                    zerar = {
                        entrouZerar.countDown()
                        check(liberacao.await(5, TimeUnit.SECONDS)) { "liberacao do zerar expirou" }
                        RestoreCompletion.COMPLETE
                    },
                )
            }
        }
        val tela = requireNotNull(controller).get()

        try {
            tela.tocar("Começar do zero")
            tela.tocar("Sim, começar do zero")
            assertTrue("sair() deveria ter entrado em zerar", entrouZerar.await(5, TimeUnit.SECONDS))
            assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))

            requireNotNull(controller).recreate().get()
            assentar()
            assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
            assertEquals("rotacao com sentinela nao pode disparar reabrirApp durante sair()", 0, reabriu.get())
            assertEquals(vista, BancoDanificado.observar(context).value)
            assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
            assertEquals(BancoDanificado.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(chave) })
            assertTrue(desligado("Começar do zero") && desligado("Restaurar uma cópia"))

            zerarLiberado.set(true)
            liberacao.countDown()
            esperar({ "marca deveria sair e reabrirApp rodar apos concluir zerar" }) {
                BancoDanificado.observar(context).value == null && reabriu.get() == 1
            }
            assertEquals(1, reabriu.get())
            assertFalse(reabriuAntes.get())
            assertFalse("sentinela deve ter sido apagada antes de reabrirApp", sentinelaExistiaNoReabrir.get())
            assertTrue(marca.all.isEmpty())
            assertNull(runBlocking { db.dao().inboundEventAt(chave) })
        } finally {
            liberacao.countDown()
        }
    }
}
