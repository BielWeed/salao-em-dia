package com.barberflow.app

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.messaging.sharedPrefsDiskText
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BancoDanificadoReabrirTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(conteudo)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var conteudo: (@Composable () -> Unit)? = null
    }
}

private const val TITULO_DANO_REABRIR = "Os dados deste celular se danificaram"

/** Cobertura de transicao em reabrirApp e leituras sem trava na Main thread (0.5.100). */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BancoDanificadoReabrir05100Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val avisoPrefs get() = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)
    private var controller: ActivityController<BancoDanificadoReabrirTestActivity>? = null
    private var aberto: AppDatabase? = null

    private val renomearOriginal = BancoDanificado.renomear
    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso

    @Before
    fun preparar() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        AvisoLimpezaPosDano.resetMemoryForTest()
    }

    @After
    fun encerrar() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        BancoDanificadoReabrirTestActivity.conteudo = null
        BancoDanificado.renomear = renomearOriginal
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        AvisoLimpezaPosDano.resetMemoryForTest()
        aberto?.close()
    }

    private fun abrir() = AppDatabase.open(context).also { aberto = it }

    private fun semear() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        db.dao().saveClient(ClientEntity("antigo", "Cliente Antigo", "(11) 90000-1001"))
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        db.close()
    }

    private fun gravarMarca(
        dano: DanoNoBanco,
        recuperacaoEmCurso: Boolean = false,
        incluirHora: Boolean = true,
    ) {
        val ok = marca.edit().clear()
            .putString("arquivo", dano.arquivo)
            .apply {
                if (incluirHora) putLong("hora", dano.hora)
                if (recuperacaoEmCurso) putBoolean("recuperacao_em_curso", true)
            }
            .commit()
        assertTrue("falha ao plantar marca de teste", ok)
    }

    private fun travaInterna(): Any {
        val campo = BancoDanificado::class.java.getDeclaredField("trava")
        campo.isAccessible = true
        return requireNotNull(campo.get(BancoDanificado))
    }

    private fun comTravaOcupada(bloco: () -> Unit) {
        val trava = travaInterna()
        val segurou = CountDownLatch(1)
        val liberar = CountDownLatch(1)
        val erroHolder = AtomicReference<Throwable?>(null)
        val holder = Thread {
            try {
                synchronized(trava) {
                    segurou.countDown()
                    check(liberar.await(5, TimeUnit.SECONDS)) { "liberar trava expirou" }
                }
            } catch (t: Throwable) {
                erroHolder.set(t)
                segurou.countDown()
            }
        }
        holder.isDaemon = true
        holder.start()
        try {
            assertTrue("thread auxiliar deveria ter segurado trava", segurou.await(5, TimeUnit.SECONDS))
            assertNull("erro ao segurar trava", erroHolder.get())
            bloco()
        } finally {
            liberar.countDown()
            holder.join(5_000L)
        }
        assertFalse("thread que segurou trava nao pode ficar viva", holder.isAlive)
        assertNull("erro ao liberar trava", erroHolder.get())
    }

    private fun executarEmThread(nome: String, acao: () -> Unit) {
        val concluida = AtomicBoolean(false)
        val erro = AtomicReference<Throwable?>(null)
        val probe = Thread({
            try {
                acao()
                concluida.set(true)
            } catch (t: Throwable) {
                erro.set(t)
            }
        }, nome)
        probe.isDaemon = true
        probe.start()
        probe.join(2_000L)
        assertFalse("$nome bloqueou esperando trava", probe.isAlive)
        assertNull("erro em $nome: ${erro.get()}", erro.get())
        assertTrue("$nome deveria ter concluido", concluida.get())
    }

    private fun montar(content: @Composable () -> Unit): BancoDanificadoReabrirTestActivity {
        BancoDanificadoReabrirTestActivity.conteudo = content
        val started = Robolectric.buildActivity(BancoDanificadoReabrirTestActivity::class.java).setup()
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

    private fun esperar(oQue: () -> String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 120) {
            Thread.sleep(25)
            assentar()
        }
        assertTrue(oQue(), condicao())
    }

    private fun BancoDanificadoReabrirTestActivity.mostra(texto: String) =
        esperar({ "esperava '$texto'; tem: ${textos()}" }) { textos().any { it.contains(texto) } }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso mantem estado e AvisoLimpezaPosDano durante reabrirApp`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        assertTrue("conexao em uso precisa estar aberta para ligar trocadoEmUso", conexao.isOpen)
        BancoDanificado.guardar(context, conexao)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        assertTrue(AvisoLimpezaPosDano.guardar(context, ERASE_PREFERENCES_CLEANUP_NOTICE))
        val tela = montar { OperationalApp(db) }
        tela.mostra(TITULO_DANO_REABRIR)

        val entrouReabrir = CountDownLatch(1)
        val liberarReabrir = CountDownLatch(1)
        val estadoNoAposLimpar = AtomicReference<DanoNoBanco?>(null)
        val resultado = AtomicBoolean(false)
        val erroThread = AtomicReference<Throwable?>(null)
        BancoDanificado.reabrirApp = {
            entrouReabrir.countDown()
            check(liberarReabrir.await(5, TimeUnit.SECONDS)) { "liberarReabrir expirou" }
        }

        val worker = Thread({
            try {
                resultado.set(
                    BancoDanificado.tirar(context, vista) {
                        estadoNoAposLimpar.set(BancoDanificado.observar(context).value)
                    },
                )
            } catch (t: Throwable) {
                erroThread.set(t)
                entrouReabrir.countDown()
            }
        }, "tirar-reabrir-test")
        worker.isDaemon = true
        worker.start()

        try {
            assertTrue("reabrirApp deveria ter sido acionado", entrouReabrir.await(5, TimeUnit.SECONDS))
            repeat(5) { assentar() }
            assertEquals("aposLimpar deve ver estado preenchido durante reinicio", vista, estadoNoAposLimpar.get())
            assertEquals("estado deve permanecer nao-nulo durante reabrirApp", vista, BancoDanificado.observar(context).value)
            assertTrue("marca no disco deve ja estar limpa", marca.all.isEmpty())
            assertTrue("DadosDanificadosTela nao pode desmontar durante reabrirApp", textos().any { it.contains(TITULO_DANO_REABRIR) })
            assertFalse("OperationalApp nao pode mostrar Hoje durante reabrirApp", textos().any { it == "Hoje" })
            assertEquals(ERASE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))
            assertTrue("aviso deve permanecer no disco para o proximo processo", sharedPrefsDiskText(avisoPrefs).contains("aviso"))
        } finally {
            liberarReabrir.countDown()
            worker.join(5_000L)
        }

        assertFalse("thread de tirar nao pode ficar viva", worker.isAlive)
        assertNull(erroThread.get())
        assertTrue(resultado.get())
        assertNull("quando reabrirApp retorna sem matar processo, estado vira null", BancoDanificado.observar(context).value)

        tela.mostra("Hoje")
        tela.mostra(ERASE_PREFERENCES_CLEANUP_NOTICE)
        esperar({ "aviso deveria ser consumido apos sair da tela de dano" }) { !avisoPrefs.contains("aviso") }
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso zera estado quando reabrirApp lanca excecao`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        BancoDanificado.guardar(context, conexao)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val estadoDuranteReabrir = AtomicReference<DanoNoBanco?>(null)
        BancoDanificado.reabrirApp = {
            estadoDuranteReabrir.set(BancoDanificado.observar(context).value)
            throw IllegalStateException("falha simulada ao reabrir")
        }

        assertTrue(BancoDanificado.tirar(context, vista))

        assertEquals(vista, estadoDuranteReabrir.get())
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso nao apaga dano novo gravado durante reabrirApp`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        BancoDanificado.guardar(context, conexao)
        val vista1 = requireNotNull(BancoDanificado.observar(context).value)
        val vista2Ref = AtomicReference<DanoNoBanco?>(null)
        BancoDanificado.reabrirApp = {
            BancoDanificado.guardar(context, db.openHelper.writableDatabase)
            vista2Ref.set(BancoDanificado.observar(context).value)
        }

        assertTrue(BancoDanificado.tirar(context, vista1))

        val vista2 = requireNotNull(vista2Ref.get())
        assertNotEquals(vista1, vista2)
        assertEquals(vista2, BancoDanificado.observar(context).value)
        assertEquals(vista2.arquivo, marca.getString("arquivo", null))
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso false zera estado antes de aposLimpar sem reabrir`() {
        val vista = DanoNoBanco(10_000L, "barber-flow.db.danificado-10000")
        gravarMarca(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)
        val reaberturas = AtomicInteger(0)
        val estadoNoAposLimpar = AtomicReference<DanoNoBanco?>(vista)
        BancoDanificado.reabrirApp = { reaberturas.incrementAndGet() }

        val tirou = BancoDanificado.tirar(context, vista) {
            estadoNoAposLimpar.set(BancoDanificado.observar(context).value)
        }

        assertTrue(tirou)
        assertEquals(0, reaberturas.get())
        assertNull("com trocadoEmUso false, estado zera antes de aposLimpar", estadoNoAposLimpar.get())
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test(timeout = 30_000)
    fun `observar apos inicializado nao bloqueia com trava ocupada`() {
        val vista = DanoNoBanco(11_000L, "barber-flow.db.danificado-11000")
        gravarMarca(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)

        comTravaOcupada {
            executarEmThread("observar-pos-init") {
                assertEquals(vista, BancoDanificado.observar(context).value)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `observar apos guardar nao bloqueia com trava ocupada`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        BancoDanificado.guardar(context, conexao)
        val arquivoEsperado = requireNotNull(marca.getString("arquivo", null))

        comTravaOcupada {
            executarEmThread("observar-pos-guardar") {
                val observado = BancoDanificado.observar(context).value
                assertNotNull(observado)
                assertEquals(arquivoEsperado, observado?.arquivo)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `observar na primeira chamada carrega marca ja gravada no disco`() {
        val vista = DanoNoBanco(12_000L, "barber-flow.db.danificado-12000")
        gravarMarca(vista)

        assertEquals(vista, BancoDanificado.observar(context).value)
        assertTrue(principal.parentFile != null)
    }

    @Test(timeout = 30_000)
    fun `temRecuperacaoEmCurso nao bloqueia com trava ocupada e mantem exatidao`() {
        val vista = DanoNoBanco(13_000L, "barber-flow.db.danificado-13000")
        gravarMarca(vista, recuperacaoEmCurso = true)

        comTravaOcupada {
            executarEmThread("tem-rec-sem-trava") {
                assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
                assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista.copy(hora = 13_001L)))
                assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista.copy(arquivo = "outro.db")))
            }
        }
    }

    @Test(timeout = 30_000)
    fun `temRecuperacaoEmCurso cobre todos os estados e escrita direta em prefs`() {
        val vista1 = DanoNoBanco(14_000L, "barber-flow.db.danificado-14000")
        val vista2 = DanoNoBanco(14_100L, "barber-flow.db.danificado-14100")
        val vistaSemHora = DanoNoBanco(0L, "barber-flow.db.danificado-sem-hora")

        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista1))
        gravarMarca(vista1, recuperacaoEmCurso = false)
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista1))
        assertTrue(BancoDanificado.marcarRecuperacaoEmCurso(context, vista1))
        assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista1))
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista2))
        assertTrue(BancoDanificado.limparRecuperacaoEmCurso(context, vista1))
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista1))
        assertTrue(BancoDanificado.marcarRecuperacaoEmCurso(context, vista1))
        assertTrue(BancoDanificado.tirar(context, vista1))
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista1))

        // Escrita direta em SharedPreferences (fora de BancoDanificado) continua visivel.
        gravarMarca(vista2, recuperacaoEmCurso = true)
        assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista2))

        // Ausencia da chave "hora" equivale a 0L (mesma regra de SharedPreferences.getLong).
        gravarMarca(vistaSemHora, recuperacaoEmCurso = true, incluirHora = false)
        assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vistaSemHora))
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vistaSemHora.copy(hora = 1L)))
    }

    @Test(timeout = 30_000)
    fun `temRecuperacaoEmCurso retorna false sem excecao para tipos invalidos`() {
        val vista = DanoNoBanco(15_000L, "barber-flow.db.danificado-15000")

        assertTrue(
            marca.edit().clear()
                .putInt("arquivo", 123)
                .putLong("hora", vista.hora)
                .putBoolean("recuperacao_em_curso", true)
                .commit(),
        )
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista))

        assertTrue(
            marca.edit().clear()
                .putString("arquivo", vista.arquivo)
                .putString("hora", "15000")
                .putBoolean("recuperacao_em_curso", true)
                .commit(),
        )
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista))

        assertTrue(
            marca.edit().clear()
                .putString("arquivo", vista.arquivo)
                .putLong("hora", vista.hora)
                .putString("recuperacao_em_curso", "true")
                .commit(),
        )
        assertFalse(BancoDanificado.temRecuperacaoEmCurso(context, vista))
    }
}
