package com.barberflow.app.ui

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.safeDatabaseFlow
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DatabaseFailureTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/**
 * Testes de tela em Robolectric/Compose para falhas de leitura do banco:
 * - D1: erro SQLite nos Flows principais mostra tela de recuperação sem derrubar o app e volta ao normal no retry;
 *   InstalacaoScreen também sobrevive a falha em conversations() e safeDatabaseFlow preserva CancellationException.
 * - D2: OperationsHistoryPanel com leitura falhada esconde os cartões de conteúdo (não diz "Nenhum registro ainda")
 *   e volta a exibi-los quando o retry tem sucesso.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class DatabaseReadFailureDefectsTest {
    private lateinit var db: AppDatabase
    private var controller: ActivityController<DatabaseFailureTestActivity>? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("completed", true)
            .commit()
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        DatabaseFailureTestActivity.contentProvider = null
        db.close()
    }

    private fun launch(content: @Composable () -> Unit): DatabaseFailureTestActivity {
        DatabaseFailureTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(DatabaseFailureTestActivity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = controller?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: DatabaseFailureTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: DatabaseFailureTestActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun DatabaseFailureTestActivity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    /** O nó com este texto anuncia mudanças em liveRegion Polite (aviso calmo, sem interromper o leitor de tela)? */
    private fun DatabaseFailureTestActivity.assertPolite(text: String) {
        val node = roots(this).flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        } ?: error("nenhum nó com o texto '$text'; tem: ${texts(this)}")
        assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
    }

    private fun DatabaseFailureTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun DatabaseFailureTestActivity.click(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun awaitCondition(condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("condição não foi atingida dentro do tempo limite", condition())
    }

    @Test
    fun `D1 database SQLiteException shows recovery screen without crashing and retry with healthy database returns to app`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte Clássico", 30, 4_000L))
        }
        val shouldFail = AtomicBoolean(true)
        val attempts = AtomicInteger(0)
        val flows = OperationalDataFlows(
            services = {
                attempts.incrementAndGet()
                if (shouldFail.get()) {
                    flow { throw SQLiteException("file is not a database") }
                } else {
                    db.dao().services()
                }
            },
            professionals = { db.dao().professionals() },
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
        )

        val activity = launch {
            OperationalApp(db = db, initialState = AppNavigationState(), dataFlows = flows)
        }

        assertFalse("erro do SQLite não pode fechar o app", activity.isFinishing)
        activity.shows(
            "Não deu para abrir seus dados",
            "Nada foi apagado. Feche outros apps e tente de novo. Se continuar, reinicie o celular.",
            "Tentar novamente",
        )
        activity.doesNotShow("PREVISTO NO DIA", *MainTab.entries.map { it.label }.toTypedArray())
        assertEquals(1, attempts.get())

        // Tentar novamente enquanto o banco ainda falha recria a coleta e mantém a tela de recuperação sem cair.
        activity.click("Tentar novamente")
        awaitCondition { attempts.get() >= 2 }
        assertFalse(activity.isFinishing)
        activity.shows("Não deu para abrir seus dados", "Tentar novamente")

        // Quando o banco volta a responder, "Tentar novamente" retorna ao app normal com os dados reais.
        shouldFail.set(false)
        activity.click("Tentar novamente")
        awaitCondition { attempts.get() >= 3 }
        assertFalse(activity.isFinishing)
        activity.shows("PREVISTO NO DIA", *MainTab.entries.map { it.label }.toTypedArray())
        activity.doesNotShow("Não deu para abrir seus dados", "Tentar novamente")

        activity.click("Salão")
        activity.shows("Corte Clássico")
    }

    @Test
    fun `D1 InstalacaoScreen survives conversations SQLiteException and safeDatabaseFlow rethrows CancellationException`() {
        var failures = 0
        runBlocking {
            safeDatabaseFlow<List<String>>(
                create = { flow { throw SQLiteException("database disk image is malformed") } },
                onFailure = { failures += 1 },
            ).collect {}
        }
        assertEquals(1, failures)

        runBlocking {
            safeDatabaseFlow<List<String>>(
                create = { flow { throw IllegalArgumentException("entidade inválida") } },
                onFailure = { failures += 1 },
            ).collect {}
        }
        assertEquals(2, failures)

        var cancelledRethrown = false
        try {
            runBlocking {
                safeDatabaseFlow<List<String>>(
                    create = { flow { throw CancellationException("cancelled") } },
                    onFailure = { failures += 1 },
                ).collect {}
            }
        } catch (_: CancellationException) {
            cancelledRethrown = true
        }
        assertTrue("safeDatabaseFlow nunca pode engolir CancellationException", cancelledRethrown)
        assertEquals("CancellationException não deve disparar falha de leitura", 2, failures)

        // Simula falha real do SQLite na tabela de conversas. A Instalação deixou de lê-la (a linha Conversas saiu na T15), mas o
        // app ainda a lê em OperationalApp (leitura opcional): a Instalação tem de continuar de pé e sem texto de erro de conversas.
        db.openHelper.writableDatabase.execSQL("DROP TABLE conversation_sessions")
        val activity = launch {
            OperationalApp(db = db, initialState = AppNavigationState().navigate(Destination.Instalacao))
        }

        assertFalse("falha em db.dao().conversations() na Instalação não pode derrubar o app", activity.isFinishing)
        activity.shows("Instalação", "Para o robô funcionar", "Conversas agora ficam em Clientes.")
        activity.doesNotShow("Não foi possível conferir as conversas", "Nenhuma conversa ainda")

        // Em Clientes, a falha só das conversas vira um aviso calmo (Polite) e a lista de clientes continua inteira.
        controller?.let { runCatching { it.pause().stop().destroy() } }
        runBlocking { db.dao().saveClient(ClientEntity("c-lista", "André Souza", "(34) 99811-2020")) }
        val clientes = launch {
            OperationalApp(db = db, initialState = AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        }
        clientes.shows("Não foi possível conferir as conversas agora. Nada foi apagado.", "Clientes", "André Souza", "Novo cliente")
        clientes.doesNotShow("Não deu para carregar agora")
        clientes.assertPolite("Não foi possível conferir as conversas agora. Nada foi apagado.")
    }

    @Test
    fun `D2 OperationsHistoryPanel hides content cards on read failure and restores them after retry`() {
        runBlocking {
            db.dao().insertAuditEvent(AuditEventEntity("e1", "BOOKED", null, System.currentTimeMillis()))
        }
        val shouldFail = AtomicBoolean(true)
        val flows = HistoryDataFlows(
            appointments = { db.dao().appointments() },
            displayReminders = { db.dao().displayReminders() },
            auditEvents = {
                if (shouldFail.get()) {
                    flow { throw SQLiteException("disk I/O error") }
                } else {
                    db.dao().auditEvents()
                }
            },
            clients = { db.dao().clients() },
            settings = { db.dao().settings() },
        )

        val activity = launch {
            ScreenColumn {
                OperationsHistoryPanel(db = db, dataFlows = flows)
            }
        }

        assertFalse(activity.isFinishing)
        activity.shows(
            "Lembretes e histórico",
            "Não deu para ler os lembretes agora. Nada foi alterado.",
            "Tentar de novo",
        )
        activity.doesNotShow(
            "Lembretes de hoje e próximos",
            "Nenhum lembrete agora.",
            "Novo lembrete",
            "Escolher horário",
            "Criar lembrete",
            "Histórico",
            "Nenhum registro ainda",
            "Nenhum registro ainda.",
        )
        assertTrue(
            "com falha de leitura o histórico não pode exibir 'Nenhum registro ainda'; tem: ${texts(activity)}",
            texts(activity).none { it.contains("Nenhum registro ainda", ignoreCase = true) },
        )

        shouldFail.set(false)
        activity.click("Tentar de novo")
        activity.shows(
            "Lembretes de hoje e próximos",
            "Nenhum lembrete agora.",
            "Novo lembrete",
            "Histórico",
            "1 registro · toque para ver",
        )
        activity.doesNotShow("Não deu para ler os lembretes agora. Nada foi alterado.", "Tentar de novo")
    }
}
