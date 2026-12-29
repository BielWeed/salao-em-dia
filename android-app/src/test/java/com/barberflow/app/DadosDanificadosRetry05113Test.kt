package com.barberflow.app

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.messaging.BrokenDisk
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.diskBoolean
import com.barberflow.app.messaging.sharedPrefsDiskText
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class DadosDanificadosRetryTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(conteudo)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var conteudo: (@Composable () -> Unit)? = null
    }
}

/**
 * Cobertura de persistência de aviso/retry granular (`copia_limpeza:*`) ao sair de [DadosDanificadosTela]
 * e durante [reconciliarRecuperacaoConcluida].
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class DadosDanificadosRetry05113Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val avisoPrefs get() = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)
    private val encaixePrefs get() = context.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
    private val robotPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private var controller: ActivityController<DadosDanificadosRetryTestActivity>? = null
    private var aberto: AppDatabase? = null

    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso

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
        DadosDanificadosRetryTestActivity.conteudo = null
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

    private fun estragarCabecalho() {
        val bytes = principal.readBytes()
        val lixo = "ISTO-NAO-E-UM-BANCO ".toByteArray()
        for (i in 0 until 100) bytes[i] = lixo[i % lixo.size]
        principal.writeBytes(bytes)
    }

    private fun gravarMarca(
        dano: DanoNoBanco,
        recuperacaoEmCurso: Boolean = false,
        posTrabalhoConcluido: Boolean = false,
    ) {
        val ok = marca.edit().clear()
            .putLong("hora", dano.hora)
            .putString("arquivo", dano.arquivo)
            .apply {
                if (recuperacaoEmCurso) putBoolean("recuperacao_em_curso", true)
                if (posTrabalhoConcluido) putBoolean("pos_trabalho_concluido", true)
            }
            .commit()
        assertTrue("falha ao plantar marca de teste", ok)
    }

    private fun copiaBoa(permitirEncaixe: Boolean): ByteArray = runBlocking {
        salvarPermitirEncaixe(context, permitirEncaixe)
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

    private fun montar(content: @Composable () -> Unit): DadosDanificadosRetryTestActivity {
        DadosDanificadosRetryTestActivity.conteudo = content
        val started = Robolectric.buildActivity(DadosDanificadosRetryTestActivity::class.java).setup()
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

    private fun DadosDanificadosRetryTestActivity.mostra(texto: String) =
        esperar({ "esperava '$texto'; tem: ${textos()}" }) { textos().any { it.contains(texto) } }

    private fun DadosDanificadosRetryTestActivity.tocar(rotulo: String) {
        fun botao() = nos().asReversed().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.arvore().any { f -> f.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
        }
        esperar({ "sem botão '$rotulo'; tem: ${textos()}" }) { botao() != null }
        botao()!!.config[SemanticsActions.OnClick].action!!.invoke()
        assentar()
    }

    private fun DadosDanificadosRetryTestActivity.escolherArquivo(bytes: ByteArray) {
        val uri = Uri.parse("content://teste/copia-${bytes.size}.json")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))
        tocar("Restaurar uma cópia")
        val pedido = shadowOf(this).nextStartedActivityForResult
        shadowOf(this).receiveResult(pedido.intent, Activity.RESULT_OK, Intent().setData(uri))
        assentar()
    }

    @Test(timeout = 30_000)
    fun `trocadoEmUso com falha em messaging_safety e dados_danificados_aviso segura tirar e preserva marca sentinela e aviso`() {
        semear()
        val db = abrir()
        val reabriu = AtomicInteger(0)
        BancoDanificado.reabrirApp = { reabriu.incrementAndGet() }
        // Conexão aberta antes de guardar() liga trocadoEmUso = true.
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        val robotDisco = BrokenDisk(robotPrefs)
        val avisoDisco = BrokenDisk(avisoPrefs)
        var zerarChamado = false

        val tela = montar {
            val dano by remember { BancoDanificado.observar(context) }.collectAsState()
            dano?.let {
                DadosDanificadosTela(
                    db = db,
                    dano = it,
                    zerar = { ctx ->
                        db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE))
                        MessagingSettings(ctx).operationalEnabled = true
                        robotDisco.breakIt()
                        avisoDisco.breakIt()
                        zerarChamado = true
                        RestoreCompletion.PREFERENCES_CLEANUP_PENDING
                    },
                )
            }
        }

        try {
            tela.tocar("Começar do zero")
            tela.tocar("Sim, começar do zero")

            tela.mostra("não deu para tirar este aviso do celular")
            assertTrue(zerarChamado)
            assertEquals("tirar() não pode reabrir/matar o processo sem aviso durável", 0, reabriu.get())
            assertEquals(vista, BancoDanificado.observar(context).value)
            assertEquals(vista.arquivo, marca.getString("arquivo", null))
            assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
            assertFalse(BancoDanificado.posTrabalhoConcluido(context, vista))
            assertEquals(BancoDanificado.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(chave) })
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, AvisoLimpezaPosDano.ler(context))
            assertFalse("aviso não foi gravado no disco enquanto BrokenDisk estava ativo", avisoDisco.diskText().contains("aviso"))
            assertEquals(true, diskBoolean(robotDisco.diskText(), "operational"))
            assertFalse("botões precisam seguir acionáveis para retry", desligado("Começar do zero"))

            // Simula restart descartando estado em memória do aviso e reabrindo com dados_danificados_aviso saudável.
            AvisoLimpezaPosDano.resetMemoryForTest()
            avisoDisco.heal()
            assertTrue(avisoPrefs.edit().clear().commit())
            assertNull(AvisoLimpezaPosDano.ler(context))
            assertFalse(sharedPrefsDiskText(avisoPrefs).contains("aviso"))
            assertEquals(vista.arquivo, marca.getString("arquivo", null))
            assertEquals(BancoDanificado.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(chave) })

            // Com messaging_safety ainda quebrado e dados_danificados_aviso curado, reconciliação grava aviso e retry granular.
            assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
            assertTrue(sharedPrefsDiskText(avisoPrefs).contains("aviso"))
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))
            assertTrue(marca.all.isEmpty())
            assertNull(runBlocking { db.dao().inboundEventAt(chave) })
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF) })
            assertEquals(1, reabriu.get())

            // Após curar messaging_safety, o retry pendente limpa o robô no boot seguinte.
            robotDisco.heal()
            assertEquals(true, diskBoolean(sharedPrefsDiskText(robotPrefs), "operational"))
            assertTrue(runBlocking { reconciliarLimpezaPendenteCopia(context, db) })
            assertFalse(MessagingSettings(context).operationalEnabled)
            assertFalse(diskBoolean(sharedPrefsDiskText(robotPrefs), "operational") == true)
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
        } finally {
            robotDisco.heal()
            avisoDisco.heal()
        }
    }

    @Test(timeout = 30_000)
    fun `comecarDoZero real com trocadoEmUso e falha em encaixe e aviso segura tirar e grava apenas copia_limpeza encaixe`() {
        semear()
        val db = abrir()
        val reabriu = AtomicInteger(0)
        BancoDanificado.reabrirApp = { reabriu.incrementAndGet() }
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        salvarPermitirEncaixe(context, false)
        val encaixeDisco = BrokenDisk(encaixePrefs)
        val avisoDisco = BrokenDisk(avisoPrefs)
        encaixeDisco.breakIt()
        avisoDisco.breakIt()

        val tela = montar {
            val dano by remember { BancoDanificado.observar(context) }.collectAsState()
            dano?.let { DadosDanificadosTela(db = db, dano = it) }
        }

        try {
            tela.tocar("Começar do zero")
            tela.tocar("Sim, começar do zero")

            tela.mostra("não deu para tirar este aviso do celular")
            assertEquals(0, reabriu.get())
            assertEquals(vista, BancoDanificado.observar(context).value)
            assertEquals(vista.arquivo, marca.getString("arquivo", null))
            assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
            assertFalse(BancoDanificado.posTrabalhoConcluido(context, vista))
            assertEquals(BancoDanificado.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(chave) })
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS) })
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, AvisoLimpezaPosDano.ler(context))
            assertFalse(avisoDisco.diskText().contains("aviso"))
            assertTrue(encaixeDisco.diskText().contains("permitir_encaixe"))

            // Cura somente o aviso: reconciliação persiste o aviso, sai da tela e mantém apenas copia_limpeza:encaixe.
            AvisoLimpezaPosDano.resetMemoryForTest()
            avisoDisco.heal()
            assertTrue(avisoPrefs.edit().clear().commit())
            assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
            assertTrue(sharedPrefsDiskText(avisoPrefs).contains("aviso"))
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))
            assertTrue(marca.all.isEmpty())
            assertNull(runBlocking { db.dao().inboundEventAt(chave) })
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) })
            assertEquals(1, reabriu.get())

            // Cura o disco de encaixe: reconciliarLimpezaPendenteCopia limpa permitir_encaixe sem apagar arquivos guardados.
            encaixeDisco.heal()
            assertTrue(sharedPrefsDiskText(encaixePrefs).contains("permitir_encaixe"))
            assertTrue(runBlocking { reconciliarLimpezaPendenteCopia(context, db) })
            assertFalse(sharedPrefsDiskText(encaixePrefs).contains("permitir_encaixe"))
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) })
            assertTrue(BancoDanificado.guardados(context, "barber-flow.db").isNotEmpty())
        } finally {
            encaixeDisco.heal()
            avisoDisco.heal()
        }
    }

    @Test(timeout = 30_000)
    fun `falha transitoria em messaging_safety na reconciliacao grava copia_limpeza robo e retenta apos curar disco`() {
        val db = abrir()
        val vista = DanoNoBanco(9_100L, "barber-flow.db.danificado-9100")
        val guardado = File(principal.parentFile, vista.arquivo).apply {
            parentFile!!.mkdirs()
            writeText("arquivo-danificado-preservado")
        }
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE)) }
        MessagingSettings(context).operationalEnabled = true
        gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = false)
        val robotDisco = BrokenDisk(robotPrefs)
        robotDisco.breakIt()

        try {
            assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
            assertTrue(marca.all.isEmpty())
            assertNull(BancoDanificado.observar(context).value)
            assertNull(runBlocking { db.dao().inboundEventAt(chave) })
            assertEquals(CopiaLimpezaPendente.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF) })
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))
            assertTrue("arquivo danificado guardado deve permanecer preservado", guardado.isFile)
        } finally {
            robotDisco.heal()
        }

        // Antes do retry, o disco de messaging_safety ainda estava com operational=true.
        assertEquals(true, diskBoolean(sharedPrefsDiskText(robotPrefs), "operational"))
        assertTrue(runBlocking { reconciliarLimpezaPendenteCopia(context, db) })
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertFalse(diskBoolean(sharedPrefsDiskText(robotPrefs), "operational") == true)
        assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
        assertNull(avisoPrefs.getString("aviso", null))
        assertTrue("reconciliação sem CHAVE_DANIFICADOS não pode apagar arquivo guardado", guardado.isFile)
    }

    @Test(timeout = 30_000)
    fun `falha ao gravar copia_limpeza na reconciliacao segura tirar e conclui quando banco e disco curam`() {
        val db = abrir()
        val vista = DanoNoBanco(9_200L, "barber-flow.db.danificado-9200")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        runBlocking { db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_ERASE)) }
        MessagingSettings(context).operationalEnabled = true
        gravarMarca(vista, recuperacaoEmCurso = true, posTrabalhoConcluido = false)
        val robotDisco = BrokenDisk(robotPrefs)
        robotDisco.breakIt()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_copia_limpeza_insert BEFORE INSERT ON inbound_events " +
                "WHEN NEW.eventKey LIKE 'copia_limpeza:%' " +
                "BEGIN SELECT RAISE(ABORT, 'disk full'); END",
        )

        try {
            val erro = runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) }
            assertNotNull("sem gravar sentinela copia_limpeza:*, tirar() precisa ser segurado", erro)
            assertEquals(vista, BancoDanificado.observar(context).value)
            assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
            assertFalse(BancoDanificado.posTrabalhoConcluido(context, vista))
            assertEquals(BancoDanificado.SENTINELA_ERASE, runBlocking { db.dao().inboundEventAt(chave) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
        } finally {
            runCatching { db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS reject_copia_limpeza_insert") }
            robotDisco.heal()
        }

        // Quando banco e disco se curam, segunda reconciliação conclui sem loop e limpa sentinela.
        assertNull(runBlocking { reconciliarRecuperacaoConcluida(context, db, vista) })
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
        assertNull(runBlocking { db.dao().inboundEventAt(chave) })
        assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertFalse(diskBoolean(sharedPrefsDiskText(robotPrefs), "operational") == true)
    }

    @Test(timeout = 30_000)
    fun `restaurarCopia real com falha apenas em encaixe grava apenas copia_limpeza encaixe com codigo false`() {
        val bytes = copiaBoa(permitirEncaixe = false)
        semear()
        estragarCabecalho()
        val db = abrir()
        // AppDatabase.open é lazy; força a leitura para disparar onCorruption e popular BancoDanificado.observar().
        runBlocking { db.dao().clients().first() }
        val tela = montar {
            val dano by remember { BancoDanificado.observar(context) }.collectAsState()
            dano?.let { DadosDanificadosTela(db = db, dano = it) }
        }
        tela.mostra("Os dados deste celular se danificaram")
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        salvarPermitirEncaixe(context, true)
        val encaixeDisco = BrokenDisk(encaixePrefs)
        encaixeDisco.breakIt()

        try {
            tela.escolherArquivo(bytes)

            esperar({ "com aviso persistido e trocadoEmUso=false, marca deve sair" }) {
                marca.all.isEmpty() && BancoDanificado.observar(context).value == null
            }
            assertNull(runBlocking { db.dao().inboundEventAt(chave) })
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE,
                runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) },
            )
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO) })
            assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS) })
            assertEquals(RESTORE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))
        } finally {
            encaixeDisco.heal()
        }

        assertEquals(true, diskBoolean(sharedPrefsDiskText(encaixePrefs), "permitir_encaixe"))
        assertTrue(runBlocking { reconciliarLimpezaPendenteCopia(context, db) })
        assertEquals(false, diskBoolean(sharedPrefsDiskText(encaixePrefs), "permitir_encaixe"))
        assertNull(runBlocking { db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) })
        assertNull(avisoPrefs.getString("aviso", null))
    }
}
