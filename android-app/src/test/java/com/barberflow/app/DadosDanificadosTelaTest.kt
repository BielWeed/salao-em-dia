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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.initializeStoreTimezoneIfEmpty
import com.barberflow.app.messaging.BrokenDisk
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

class DadosDanificadosTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(conteudo)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var conteudo: (@Composable () -> Unit)? = null
    }
}

private const val TITULO = "Os dados deste celular se danificaram"

/** A tela que toma o lugar do app quando o arquivo se danifica, e as duas únicas saídas dela. */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class DadosDanificadosTelaTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private var controller: ActivityController<DadosDanificadosTestActivity>? = null
    private var aberto: AppDatabase? = null

    /** Uma entrada por reabertura pedida: se a marca ainda estava no disco naquele momento. */
    private val reaberturas = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
    private val renomearOriginal = BancoDanificado.renomear
    private val reabrirOriginal = BancoDanificado.reabrirApp

    @Before fun preparar() {
        // Sem isto a barra de progresso anima sem fim e o relógio do Robolectric não devolve o controle com um trabalho em curso.
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        BancoDanificado.reabrirApp = { reaberturas += marca.contains("arquivo") }
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
    }

    @After fun encerrar() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        DadosDanificadosTestActivity.conteudo = null
        BancoDanificado.renomear = renomearOriginal
        BancoDanificado.reabrirApp = reabrirOriginal
        aberto?.close()
    }

    private fun abrir() = AppDatabase.open(context).also { aberto = it }

    private fun semear(): Unit = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        try {
            db.dao().saveClient(ClientEntity("antigo", "Cliente Antigo", "(11) 90000-1001"))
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

    /** Dano novo com o app no ar: o mesmo ponto que o SQLite chama ao achar o defeito numa conexão aberta. */
    private fun danificarDeNovo(db: AppDatabase) = BancoDanificado.guardar(context, db.openHelper.writableDatabase)

    private fun appInteiroComDano(): DadosDanificadosTestActivity {
        semear()
        estragarCabecalho()
        val db = abrir()
        return montar { OperationalApp(db) }.also { it.mostra(TITULO) }
    }

    private fun montar(content: @Composable () -> Unit): DadosDanificadosTestActivity {
        DadosDanificadosTestActivity.conteudo = content
        val started = Robolectric.buildActivity(DadosDanificadosTestActivity::class.java).setup()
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

    private fun DadosDanificadosTestActivity.mostra(texto: String) =
        esperar({ "esperava '$texto'; tem: ${textos()}" }) { textos().any { it.contains(texto) } }

    private fun DadosDanificadosTestActivity.tocar(rotulo: String) {
        fun botao() = nos().asReversed().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.arvore().any { f -> f.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
        }
        esperar({ "sem botão '$rotulo'; tem: ${textos()}" }) { botao() != null }
        botao()!!.config[SemanticsActions.OnClick].action!!.invoke()
        assentar()
    }

    private fun DadosDanificadosTestActivity.escolherArquivo(bytes: ByteArray) {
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

    private fun clientes(db: AppDatabase) = runBlocking { db.dao().clients().first().map { it.name } }

    private fun arquivosGuardados() =
        principal.parentFile!!.listFiles { f -> f.name.startsWith("barber-flow.db.danificado-") }!!.map { it.name }

    @Test(timeout = 30_000) fun `dano na abertura mostra a tela propria no lugar do app`() {
        val tela = appInteiroComDano()

        tela.mostra("O arquivo danificado foi guardado")
        tela.mostra("Restaurar uma cópia")
        tela.mostra("Começar do zero")
        assertFalse(textos().toString(), textos().any { it == "Hoje" })
    }

    @Test(timeout = 30_000) fun `dano com o app aberto troca para a tela`() {
        val db = abrir()
        val tela = montar { OperationalApp(db) }
        tela.mostra("Hoje")

        danificarDeNovo(db)

        tela.mostra(TITULO)
    }

    @Test(timeout = 30_000) fun `comecar do zero pede confirmacao, zera, tira a marca e guarda o arquivo`() {
        val tela = appInteiroComDano()
        val db = aberto!!
        runBlocking { db.dao().saveClient(ClientEntity("sobra", "Sobra Inventada", "(11) 90000-3003")) }
        val guardados = arquivosGuardados()

        tela.tocar("Começar do zero")
        tela.mostra("Começar do zero?")
        assertTrue(marca.contains("arquivo"))
        tela.tocar("Sim, começar do zero")

        tela.mostra("Hoje")
        assertTrue(marca.all.isEmpty())
        assertTrue(clientes(db).isEmpty())
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertEquals(guardados, arquivosGuardados())
    }

    @Test(timeout = 30_000) fun `restaurar uma copia traz os dados e tira a marca`() {
        val bytes = copiaBoa()
        val tela = appInteiroComDano()

        tela.escolherArquivo(bytes)

        tela.mostra("Hoje")
        assertTrue(marca.all.isEmpty())
        assertEquals(listOf("Cliente Da Copia"), clientes(aberto!!))
        assertFalse(MessagingSettings(context).operationalEnabled)
        assertEquals(1, arquivosGuardados().size)
    }

    @Test(timeout = 30_000) fun `copia que nao presta mantem a marca sem prometer dados preservados`() {
        val tela = appInteiroComDano()

        tela.escolherArquivo("isto nao e uma copia".toByteArray())

        tela.mostra("não é uma cópia do Salão em Dia")
        assertTrue(marca.contains("arquivo"))
        assertFalse(textos().toString(), textos().any { it.contains("preservados") })
    }

    @Test(timeout = 30_000) fun `copia cortada pela metade usa aviso simples, sem termo tecnico`() {
        val bytes = copiaBoa()
        val tela = appInteiroComDano()

        tela.escolherArquivo(bytes.copyOf(bytes.size / 2))

        tela.mostra("Não deu para restaurar essa cópia")
        assertTrue(marca.contains("arquivo"))
        assertFalse(textos().toString(), textos().any { it.contains("preservados") || it.contains("corrompido") })
    }

    private fun telaComSaidas(
        db: AppDatabase,
        restaurar: suspend () -> RestoreCompletion = { RestoreCompletion.COMPLETE },
        zerar: suspend () -> RestoreCompletion = { RestoreCompletion.COMPLETE },
    ) = montar {
        val dano by remember { BancoDanificado.observar(context) }.collectAsState()
        dano?.let { DadosDanificadosTela(db, it, restaurar = { _, _ -> restaurar() }, zerar = { zerar() }) }
    }

    private fun girar(): DadosDanificadosTestActivity {
        val girada = requireNotNull(controller).recreate().get()
        assentar()
        return girada
    }

    private fun desligado(rotulo: String) = nos().any { no ->
        no.config.contains(SemanticsProperties.Disabled) &&
            no.arvore().any { f -> f.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
    }

    @Test(timeout = 30_000) fun `girar durante a restauracao nao libera comecar do zero`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val solta = CompletableDeferred<Unit>()
        telaComSaidas(db, restaurar = { solta.await(); RestoreCompletion.COMPLETE }).escolherArquivo(ByteArray(1))

        girar()

        assertTrue("a cópia ainda está entrando; tem: ${textos()}", desligado("Começar do zero") && desligado("Restaurar uma cópia"))
        solta.complete(Unit)
        esperar({ "a marca não saiu" }) { !marca.contains("arquivo") }
    }

    @Test(timeout = 30_000) fun `copia ruim avisa mesmo se o celular girou no meio`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val solta = CompletableDeferred<Unit>()
        telaComSaidas(db, restaurar = { solta.await(); error("cópia ruim") }).escolherArquivo(ByteArray(1))

        val girada = girar()
        solta.complete(Unit)

        girada.mostra("Não deu para restaurar essa cópia")
        assertFalse("dá para tentar de novo", desligado("Restaurar uma cópia"))
    }

    @Test(timeout = 30_000) fun `novo dano no meio da restauracao mantem a marca`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val primeira = marca.getString("arquivo", null)
        var terminou = false
        val tela = telaComSaidas(db, restaurar = { danificarDeNovo(db); terminou = true; RestoreCompletion.COMPLETE })

        tela.escolherArquivo(ByteArray(1))
        esperar({ "a restauração não rodou" }) { terminou }
        assentar()

        assertTrue(marca.getString("arquivo", null) != null && marca.getString("arquivo", null) != primeira)
        tela.mostra(TITULO)
    }

    @Test(timeout = 30_000) fun `novo dano no meio do comecar do zero mantem a marca`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val primeira = marca.getString("arquivo", null)
        var terminou = false
        val tela = telaComSaidas(db, zerar = { danificarDeNovo(db); terminou = true; RestoreCompletion.COMPLETE })

        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")
        esperar({ "o começar do zero não rodou" }) { terminou }
        assentar()

        assertTrue(marca.getString("arquivo", null) != null && marca.getString("arquivo", null) != primeira)
        tela.mostra(TITULO)
    }

    @Test(timeout = 30_000) fun `comecar do zero com limpeza de preferencia pendente libera a tela e tira a marca`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val tela = telaComSaidas(db, zerar = { RestoreCompletion.PREFERENCES_CLEANUP_PENDING })

        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")

        esperar({ "a marca ou o estado de dano não saíram com limpeza pendente" }) {
            !marca.contains("arquivo") && BancoDanificado.observar(context).value == null
        }
        assertFalse(textos().toString(), textos().any { it.contains("Não deu para começar do zero") })
    }

    @Test(timeout = 30_000) fun `falha antes de apagar mantem a marca e avisa no comecar do zero`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val tela = telaComSaidas(db, zerar = { error("disk full") })

        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")

        tela.mostra("Não deu para começar do zero")
        assertTrue(marca.contains("arquivo"))
    }

    @Test(timeout = 30_000) fun `dano com o app aberto reabre o app ao sair, com a marca ja fora do disco`() {
        val db = abrir()
        clientes(db)
        val tela = montar { OperationalApp(db) }
        tela.mostra("Hoje")
        danificarDeNovo(db)
        tela.mostra(TITULO)
        assertEquals("só reabre depois que a dona escolhe", emptyList<Boolean>(), reaberturas)

        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")
        tela.mostra("Hoje")

        assertEquals("reabre uma vez, já sem a marca", listOf(false), reaberturas)
    }

    @Test(timeout = 30_000) fun `dano achado ao abrir o app nao precisa reabrir e a lista acompanha o que se grava`() {
        val tela = appInteiroComDano()
        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")
        tela.mostra("Hoje")
        assertEquals(emptyList<Boolean>(), reaberturas)

        val db = requireNotNull(aberto)
        val vistos = AtomicReference<List<String>?>(null)
        val coleta = CoroutineScope(Dispatchers.IO).launch {
            db.dao().clients().collect { lista -> vistos.set(lista.map { it.name }) }
        }
        esperar({ "o fluxo não emitiu" }) { vistos.get() == emptyList<String>() }
        runBlocking { db.dao().saveClient(ClientEntity("depois", "Gravado Depois", "(11) 90000-4004")) }
        esperar({ "o fluxo não viu a gravação nova; tem ${vistos.get()}" }) { vistos.get() == listOf("Gravado Depois") }
        coleta.cancel()
    }

    @Test(timeout = 30_000) fun `comecar do zero adota fuso do celular, preserva ao cadastrar cliente sem reabrir e nao muda fuso escolhido depois`() {
        val fusoAnterior = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            val tela = appInteiroComDano()
            val db = requireNotNull(aberto)

            tela.tocar("Começar do zero")
            tela.tocar("Sim, começar do zero")
            tela.mostra("Hoje")

            runBlocking { db.dao().saveClient(ClientEntity("pos-zero", "Rafael Nunes", "(92) 99111-2233")) }
            assertEquals("America/Manaus", runBlocking { db.dao().settingsValue()?.timezone })

            // Depois de o dono escolher outro fuso, a adoção não pode sobrescrevê-lo.
            runBlocking { saveBusinessTimezone(db, ZoneId.of("America/Rio_Branco")) }
            assertNull(runBlocking { initializeStoreTimezoneIfEmpty(db) })
            assertEquals("America/Rio_Branco", runBlocking { db.dao().settingsValue()?.timezone })
        } finally {
            TimeZone.setDefault(fusoAnterior)
        }
    }

    @Test(timeout = 30_000) fun `falha ao adotar fuso no comecar do zero nao impede sair da tela nem esconde sucesso`() {
        val fusoAnterior = TimeZone.getDefault()
        var dbRef: AppDatabase? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            val tela = appInteiroComDano()
            val db = requireNotNull(aberto).also { dbRef = it }
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_bot_settings_insert BEFORE INSERT ON bot_settings BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )

            tela.tocar("Começar do zero")
            tela.tocar("Sim, começar do zero")
            tela.mostra("Hoje")

            assertTrue(marca.all.isEmpty())
            assertTrue(clientes(db).isEmpty())
            assertNull("o gatilho precisou barrar a gravação do fuso", runBlocking { db.dao().settingsValue() })
            assertFalse(textos().toString(), textos().any { it.contains("Não deu para começar do zero") })
        } finally {
            runCatching { dbRef?.openHelper?.writableDatabase?.execSQL("DROP TRIGGER IF EXISTS reject_bot_settings_insert") }
            TimeZone.setDefault(fusoAnterior)
        }
    }

    @Test(timeout = 30_000) fun `restaurar uma copia na tela de dano preserva o fuso da copia`() {
        val fusoAnterior = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            val bytes = copiaBoa()
            val tela = appInteiroComDano()

            tela.escolherArquivo(bytes)
            tela.mostra("Hoje")

            assertEquals("America/Sao_Paulo", runBlocking { requireNotNull(aberto).dao().settingsValue()?.timezone })
        } finally {
            TimeZone.setDefault(fusoAnterior)
        }
    }

    @Test(timeout = 30_000) fun `comecar do zero com limpeza pendente exibe aviso no OperationalApp ao sair da tela`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val avisoPrefs = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)
        val tela = montar {
            val dano by remember { BancoDanificado.observar(context) }.collectAsState()
            val atual = dano
            if (atual != null) {
                DadosDanificadosTela(db, atual, zerar = { RestoreCompletion.PREFERENCES_CLEANUP_PENDING })
            } else {
                OperationalApp(db)
            }
        }

        tela.tocar("Começar do zero")
        tela.tocar("Sim, começar do zero")

        tela.mostra("Hoje")
        tela.mostra(ERASE_PREFERENCES_CLEANUP_NOTICE)
        esperar({ "o aviso durável não foi consumido" }) { !avisoPrefs.contains("aviso") }
        assertTrue(marca.all.isEmpty())
    }

    @Test(timeout = 30_000) fun `restaurar com limpeza pendente persiste aviso duravel e exibe em OperationalApp apos reabertura`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val avisoPrefs = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)
        val tela = telaComSaidas(db, restaurar = { RestoreCompletion.PREFERENCES_CLEANUP_PENDING })

        tela.escolherArquivo(ByteArray(1))

        esperar({ "a marca não saiu com limpeza pendente" }) {
            !marca.contains("arquivo") && BancoDanificado.observar(context).value == null
        }
        assertEquals(RESTORE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))

        // Simula reabertura do processo: descarta Activity e cache em memória mantendo apenas SharedPreferences.
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        AvisoLimpezaPosDano.resetMemoryForTest()

        val reaberta = montar { OperationalApp(db) }
        reaberta.mostra("Hoje")
        reaberta.mostra(RESTORE_PREFERENCES_CLEANUP_NOTICE)
        esperar({ "o aviso durável não foi limpo após exibir" }) { !avisoPrefs.contains("aviso") }
    }

    @Test(timeout = 30_000) fun `falha ao tirar a marca mantem a tela de dano e exibe erro claro`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val disco = BrokenDisk(marca)
        try {
            val tela = telaComSaidas(db, zerar = { disco.breakIt(); RestoreCompletion.COMPLETE })

            tela.tocar("Começar do zero")
            tela.tocar("Sim, começar do zero")

            tela.mostra("não deu para tirar este aviso do celular")
            assertTrue(marca.contains("arquivo"))
            assertFalse("dá para tentar de novo", desligado("Começar do zero"))
        } finally {
            disco.heal()
        }
    }

    @Test(timeout = 30_000) fun `falha anterior de mover permite restaurar quando o disco volta ao normal`() {
        val bytes = copiaBoa()
        semear()
        estragarCabecalho()
        BancoDanificado.renomear = { _, para ->
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }
        val db = abrir()
        assertTrue(runCatching { clientes(db) }.isFailure)
        assertTrue(marca.getBoolean("mover_falhou", false))

        BancoDanificado.renomear = renomearOriginal
        val tela = montar { OperationalApp(db) }
        tela.mostra(TITULO)

        tela.escolherArquivo(bytes)

        tela.mostra("Hoje")
        assertTrue(marca.all.isEmpty())
        assertEquals(listOf("Cliente Da Copia"), clientes(db))
        assertTrue(
            "o arquivo danificado precisa ter sido guardado",
            principal.parentFile!!.listFiles { f -> f.name.startsWith("barber-flow.db.danificado-") && f.isFile && f.length() > 0L }.orEmpty().isNotEmpty(),
        )
    }

    @Test(timeout = 30_000) fun `duplo toque em restaurar copia abre apenas um seletor e libera ao cancelar ou retomar`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val tela = telaComSaidas(db)

        tela.tocar("Restaurar uma cópia")
        val primeiroPedido = shadowOf(tela).nextStartedActivityForResult
        assertNotNull("primeiro toque deve abrir o seletor", primeiroPedido)

        tela.tocar("Restaurar uma cópia")
        assertNull("segundo toque imediato não pode abrir outro seletor", shadowOf(tela).nextStartedActivityForResult)

        // Cancelar o seletor libera a guarda para nova tentativa.
        shadowOf(tela).receiveResult(primeiroPedido.intent, Activity.RESULT_CANCELED, null)
        assentar()
        tela.tocar("Restaurar uma cópia")
        assertNotNull("cancelar deve liberar nova abertura do seletor", shadowOf(tela).nextStartedActivityForResult)

        // Retomar a tela (ON_RESUME) sem callback também libera a guarda (ex.: launcher descartado pelo sistema).
        requireNotNull(controller).pause().resume()
        assentar()
        tela.tocar("Restaurar uma cópia")
        assertNotNull("ON_RESUME deve liberar nova abertura do seletor", shadowOf(tela).nextStartedActivityForResult)
    }

    @Test(timeout = 30_000)
    fun `voltar do sistema fica bloqueado enquanto ocupado e libera ao terminar`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)
        val solta = CompletableDeferred<Unit>()
        var voltarPai = 0

        val tela = montar {
            BackHandler { voltarPai++ }
            val dano by remember { BancoDanificado.observar(context) }.collectAsState()
            dano?.let {
                DadosDanificadosTela(
                    db = db,
                    dano = it,
                    zerar = {
                        solta.await()
                        error("falha controlada")
                    },
                )
            }
        }
        tela.mostra(TITULO)

        // Ociosa (ocupado == false): o botão Voltar passa para o pai normalmente.
        tela.onBackPressedDispatcher.onBackPressed()
        assentar()
        assertEquals("com ocupado == false o Voltar deve ser liberado", 1, voltarPai)

        // Em operação (ocupado == true): BackHandler absorve o Voltar antes e depois de girar.
        tela.tocar("Começar do zero")
        tela.mostra("Começar do zero?")
        tela.tocar("Sim, começar do zero")
        esperar({ "esperava ocupado == true durante zerar" }) {
            desligado("Começar do zero") && desligado("Restaurar uma cópia")
        }

        tela.onBackPressedDispatcher.onBackPressed()
        assentar()
        assertEquals("BackHandler precisa absorver Voltar enquanto ocupado == true", 1, voltarPai)
        assertFalse("Activity não pode encerrar enquanto ocupado == true", tela.isFinishing)
        tela.mostra(TITULO)

        val girada = girar()
        assertTrue("após rotação ainda ocupado os botões seguem desligados", desligado("Começar do zero"))
        girada.onBackPressedDispatcher.onBackPressed()
        assentar()
        assertEquals("BackHandler precisa continuar absorvendo Voltar após rotação ainda ocupado", 1, voltarPai)
        assertFalse(girada.isFinishing)

        // Fim da operação (ocupado volta a false): Voltar volta a ser liberado.
        solta.complete(Unit)
        girada.mostra("Não deu para começar do zero")
        esperar({ "esperava ocupado == false após falha controlada" }) {
            !desligado("Começar do zero")
        }

        girada.onBackPressedDispatcher.onBackPressed()
        assentar()
        assertEquals("BackHandler precisa liberar Voltar quando ocupado volta a false", 2, voltarPai)
    }

    private fun assertTextoDialogoSemCorte(
        node: SemanticsNode,
        layout: TextLayoutResult,
        texto: String,
        rotulo: String,
    ) {
        assertTrue("$rotulo precisa de ao menos uma linha", layout.lineCount > 0)
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val larguraCaixa = minOf(layout.size.width, node.size.width)
        assertTrue(
            "$rotulo estourou largura (caixa=$larguraCaixa, maiorLinha=$maiorLinha)",
            maiorLinha <= larguraCaixa + 1f,
        )
        assertFalse("$rotulo não pode estourar na altura", layout.didOverflowHeight)
        assertEquals(texto.length, layout.getLineEnd(layout.lineCount - 1))
        assertFalse(linhas.any { layout.isLineEllipsized(it) })
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            assertFalse(
                "$rotulo partiu palavra em '$texto' na posição $fim",
                fim in 1 until texto.length && texto[fim - 1].isLetterOrDigit() && texto[fim].isLetterOrDigit(),
            )
        }
    }

    @OptIn(InternalComposeUiApi::class)
    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `dialogo comecar do zero em 320dp com fonte 2x tem texto rolavel e botoes de 48dp sem corte`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        clientes(db)

        val tela = montar {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, 2.0f)) {
                val dano by remember { BancoDanificado.observar(context) }.collectAsState()
                dano?.let { DadosDanificadosTela(db, it) }
            }
        }
        tela.mostra(TITULO)
        tela.tocar("Começar do zero")
        tela.mostra("Começar do zero?")

        val density = tela.resources.displayMetrics.density
        val dialog = ShadowDialog.getShownDialogs()
            .lastOrNull { it.isShowing && it.window?.decorView?.isAttachedToWindow == true }
            ?: error("nenhum diálogo Começar do zero? visível")
        val rootForTest = achar(dialog.window!!.decorView) ?: error("diálogo sem RootForTest")
        val mergedRoot = rootForTest.semanticsOwner.rootSemanticsNode
        val unmergedRoot = rootForTest.semanticsOwner.unmergedRootSemanticsNode

        val titulo = "Começar do zero?"
        val titleNode = unmergedRoot.arvore().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == titulo } &&
                no.config.contains(SemanticsActions.GetTextLayoutResult)
        } ?: error("título '$titulo' não encontrado no diálogo")
        val titleLayouts = mutableListOf<TextLayoutResult>()
        assertTrue(
            "esperava TextLayoutResult do título '$titulo'",
            titleNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(titleLayouts) == true &&
                titleLayouts.isNotEmpty(),
        )
        val titleLayout = titleLayouts.first()
        assertTextoDialogoSemCorte(titleNode, titleLayout, titulo, "título")

        val corpo = "A agenda, os clientes e os serviços começam vazios. O arquivo danificado continua guardado."
        val bodyNode = unmergedRoot.arvore().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == corpo }
        } ?: error("corpo do diálogo não encontrado")
        val scrollable = unmergedRoot.arvore().firstOrNull { no ->
            no.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                no.config.contains(SemanticsActions.ScrollBy)
        }
        assertNotNull("texto do diálogo Começar do zero? precisa ser rolável", scrollable)
        assertTrue("corpo precisa ter altura positiva", bodyNode.size.height > 0)

        for (rotulo in listOf("Sim, começar do zero", "Voltar")) {
            val botao = mergedRoot.arvore().firstOrNull { no ->
                no.config.contains(SemanticsActions.OnClick) &&
                    no.arvore().any { filho ->
                        filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                    }
            } ?: error("botão '$rotulo' não encontrado no diálogo")
            val alturaDp = botao.size.height / density
            assertTrue("botão '$rotulo' precisa ter pelo menos 48 dp de altura; veio ${alturaDp}dp", alturaDp >= 48f)

            val textoNo = unmergedRoot.arvore().firstOrNull { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } &&
                    no.config.contains(SemanticsActions.GetTextLayoutResult)
            } ?: error("texto do botão '$rotulo' não encontrado no diálogo")
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(
                "esperava TextLayoutResult do botão '$rotulo'",
                textoNo.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true &&
                    layouts.isNotEmpty(),
            )
            val layout = layouts.first()
            assertTextoDialogoSemCorte(textoNo, layout, rotulo, "botão '$rotulo'")
        }

        tela.tocar("Voltar")
        assertFalse("tocar Voltar deve fechar o diálogo", textos().any { it == titulo })
    }
}
