package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ClientesScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.clientesNowEpochMs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Plano 18/12, parte B: a tela Clientes mostra quem pediu o barbeiro, em um cartão no topo e na linha de cada cliente,
 * com o botão "Devolver ao robô" que usa o mesmo caminho seguro do botão da notificação.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ClientesWaitingForBarberTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val now = 1_800_000_000_000L
    private val chatMaria = "wa:" + "a".repeat(64)
    private val chatJose = "wa:" + "b".repeat(64)
    private val chatOther = "wa:" + "c".repeat(64)

    private lateinit var db: AppDatabase
    private var controller: ActivityController<ClientesSheetBusyTestActivity>? = null
    private val results = mutableListOf<Result<String>>()

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        db.openHelper.writableDatabase
        clientesNowEpochMs = { now }
    }

    @After fun tearDown() {
        clientesNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ClientesSheetBusyTestActivity.contentProvider = null
        db.close()
    }

    private val maria = ClientEntity("c1", "Maria Souza", "34991234567", nameConfirmed = true)
    private val jose = ClientEntity("c2", "José Lima", "34998765432", nameConfirmed = true)
    private val paula = ClientEntity("c3", "Paula Reis", "34990001111", nameConfirmed = true)

    private fun binding(chat: String, client: ClientEntity?, label: String = "Contato", blocked: Boolean = false, paused: Boolean = false) =
        MessagingBindingEntity(chat, label, client?.id, paused, now, blocked = blocked)

    private fun human(chat: String, client: String, askedAt: Long) =
        ConversationSessionEntity(chat, client, "HUMAN", null, null, null, null, false, askedAt, "k-$chat")

    private fun data(
        bindings: List<MessagingBindingEntity>,
        sessions: List<ConversationSessionEntity>,
        clients: List<ClientEntity> = listOf(maria, jose, paula),
    ) = AppData(
        services = emptyList(), professionals = emptyList(), clients = clients, appointments = emptyList(),
        workingHours = emptyList(), timeBlocks = emptyList(), messagingBindings = bindings, botSettings = null, zone = zone,
        conversations = sessions,
    )

    private fun launch(data: AppData, fontScale: Float? = null, width: String? = null): ClientesSheetBusyTestActivity {
        val screen: @Composable () -> Unit = {
            ClientesScreen(
                db = db,
                data = data,
                host = ScreenHost(
                    busy = false,
                    execute = { block -> results += runCatching { runBlocking { block() } } },
                    navigate = {},
                    onOpenAppointment = {},
                ),
            )
        }
        ClientesSheetBusyTestActivity.contentProvider = if (fontScale == null) screen else {
            {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) { screen() }
            }
        }
        val started = Robolectric.buildActivity(ClientesSheetBusyTestActivity::class.java).setup()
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
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun nodes(activity: ClientesSheetBusyTestActivity): List<SemanticsNode> =
        listOf(activity.window.decorView).mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .flatMap { it.walk().toList() }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: ClientesSheetBusyTestActivity): List<String> =
        nodes(activity).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun ClientesSheetBusyTestActivity.count(text: String) = texts(this).count { it == text }

    private fun ClientesSheetBusyTestActivity.returnButtons(): List<SemanticsNode> =
        nodes(this).filter { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith("Devolver ao robô") }
        }

    private fun ClientesSheetBusyTestActivity.clickReturn(description: String) {
        val node = returnButtons().firstOrNull { node -> node.config[SemanticsProperties.ContentDescription].any { it.contains(description) } }
            ?: error("nenhum botão '$description'; botões: ${returnButtons().map { it.config[SemanticsProperties.ContentDescription] }}")
        assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
    }

    private fun seedConversations() = runBlocking {
        for (client in listOf(maria, jose, paula)) db.dao().saveClient(client)
        val bindings = ConversationBindings(db)
        for ((chat, client) in listOf(chatMaria to maria, chatJose to jose)) {
            bindings.observe(chat, client.name, now)
            check(bindings.link(chat, client.id))
            check(bindings.resume(chat, 0))
            db.dao().saveConversation(human(chat, client.id, now - 12 * 60_000L))
        }
    }

    @Test fun `without anyone waiting there is no card and no amber status`() {
        val activity = launch(data(listOf(binding(chatMaria, maria)), emptyList()))
        assertTrue(texts(activity).any { it == "Maria Souza" })
        assertTrue(texts(activity).none { it.startsWith("Esperando atendimento") })
        assertEquals(0, activity.count("Pediu atendimento"))
        assertTrue(activity.returnButtons().isEmpty())
    }

    @Test fun `the card lists everyone waiting with the time, the help line and one button each`() {
        val sessions = listOf(human(chatMaria, "c1", now - 12 * 60_000L), human(chatJose, "c2", now - 3 * 3_600_000L))
        val activity = launch(data(listOf(binding(chatMaria, maria), binding(chatJose, jose)), sessions))
        val on = texts(activity)
        assertTrue("título com a contagem: $on", "Esperando atendimento (2)" in on)
        assertTrue("Pediram para falar com uma pessoa. O robô não responde a essas pessoas até você devolver." in on)
        assertTrue("Pediu há 12 min" in on)
        assertTrue("Pediu há 3 h" in on)
        assertEquals(2, activity.returnButtons().size)
        assertEquals(0, on.count { it == "Devolver ao robô" })
        // Linha na lista: o selo "Pediu atendimento" (âmbar) marca os dois clientes.
        assertEquals(2, activity.count("Pediu atendimento"))
        // Quem espera há mais tempo aparece primeiro.
        val titleOrder = on.filter { it == "José Lima" || it == "Maria Souza" }
        assertEquals("José Lima", titleOrder.first())
    }

    @Test fun `only waiting clients get the amber status, blocked and finished ones do not`() {
        val bindings = listOf(binding(chatMaria, maria), binding(chatJose, jose, blocked = true), binding(chatOther, paula))
        val sessions = listOf(
            human(chatMaria, "c1", now - 60_000L),
            human(chatJose, "c2", now - 60_000L),
            human(chatOther, "c3", now - 60_000L).copy(step = "SERVICE"),
        )
        val activity = launch(data(bindings, sessions))
        assertTrue("Esperando atendimento (1)" in texts(activity))
        assertEquals(1, activity.count("Pediu atendimento"))
        assertEquals(1, activity.returnButtons().size)
    }

    @Test fun `a client with two conversations is marked when only the second one waits`() {
        val other = binding("wa:" + "d".repeat(64), maria, label = "Maria 2")
        val bindings = listOf(binding(chatMaria, maria), other)
        val sessions = listOf(human(other.conversationId, "c1", now - 60_000L))
        val activity = launch(data(bindings, sessions))
        assertTrue("Esperando atendimento (1)" in texts(activity))
        // O desenho aprovado (T2) manda o cliente com duas conversas dizer "2 conversas neste cliente"; quem espera continua
        // no cartão acima (com o botão Devolver), então o aviso não se perde.
        assertEquals("a linha da Maria diz que tem duas conversas", 1, activity.count("2 conversas neste cliente"))
        assertEquals(1, activity.returnButtons().size)
    }

    @Test fun `the button hands the conversation back through the shared safe path`() {
        seedConversations()
        val (bindings, sessions) = runBlocking {
            val store = ConversationBindings(db)
            listOf(requireNotNull(store.get(chatMaria)), requireNotNull(store.get(chatJose))) to
                listOf(requireNotNull(db.dao().conversation(chatMaria)), requireNotNull(db.dao().conversation(chatJose)))
        }
        val activity = launch(data(bindings, sessions))
        activity.clickReturn("Maria Souza")
        assertEquals("Conversa devolvida ao robô.", results.single().getOrThrow())
        runBlocking {
            assertNull("a conversa foi apagada", db.dao().conversation(chatMaria))
            assertEquals("a outra continua esperando", "HUMAN", db.dao().conversation(chatJose)?.step)
        }
    }

    @Test fun `a conversation that is not waiting anymore, or blocked, is told so and nothing changes`() {
        seedConversations()
        val stale = runBlocking { listOf(requireNotNull(db.dao().conversation(chatMaria))) }
        val bindings = runBlocking { listOf(requireNotNull(ConversationBindings(db).get(chatMaria))) }
        val activity = launch(data(bindings, stale))
        // A tela ainda mostra o cartão, mas o banco já mudou: alguém bloqueou a conversa.
        runBlocking { check(ConversationBindings(db).block(chatMaria)) }
        activity.clickReturn("Maria Souza")
        val failure = results.single().exceptionOrNull()
        assertTrue("devia avisar com FeedbackNotice: $failure", failure is FeedbackNotice)
        runBlocking {
            // Continua bloqueada: devolver nunca desbloqueia.
            assertTrue(requireNotNull(ConversationBindings(db).get(chatMaria)).blocked)
        }
    }

    @Test fun `on a 360dp phone the return button goes below the name so the name is never squeezed`() {
        val sessions = listOf(human(chatMaria, "c1", now - 12 * 60_000L))
        val activity = launch(data(listOf(binding(chatMaria, maria)), sessions))
        val button = activity.returnButtons().single()
        val density = activity.resources.displayMetrics.density
        // Empilhado = botão na largura toda da linha (360 - 2x24 - 2x16 = 280dp), e o nome fica com a linha inteira acima.
        assertTrue("botão com ${button.size.width / density}dp: ainda divide a linha com o nome", button.size.width >= 270 * density)
    }

    @Test fun `with the biggest font the buttons stay at least 48dp tall and the names keep their width`() {
        val sessions = listOf(human(chatMaria, "c1", now - 12 * 60_000L), human(chatJose, "c2", now - 60_000L))
        val activity = launch(data(listOf(binding(chatMaria, maria), binding(chatJose, jose)), sessions), fontScale = 2f)
        val buttons = activity.returnButtons()
        assertEquals(2, buttons.size)
        val density = activity.resources.displayMetrics.density
        for (button in buttons) {
            assertTrue("botão com ${button.size.height}px (< 48dp)", button.size.height >= 48 * density - 1)
            assertTrue(button.size.width > 0)
        }
        // Com a letra grande a lista é preguiçosa: só as linhas que cabem na tela existem, então pelo menos uma está marcada.
        assertTrue(activity.count("Pediu atendimento") >= 1)
        assertFalse(texts(activity).none { it == "Esperando atendimento (2)" })
    }

    private fun at(hhmm: String, tz: ZoneId = zone): Long =
        LocalDateTime.parse("2026-12-20T$hhmm:00").atZone(tz).toInstant().toEpochMilli()

    @Test fun `when everyone waiting was already answered the card shows the return hour and the answered help text`() {
        val fakeNow = at("09:30")
        clientesNowEpochMs = { fakeNow }
        val bindings = listOf(binding(chatMaria, maria, paused = true).copy(lastSeenAt = fakeNow, pausedAt = at("09:10")))
        val sessions = listOf(human(chatMaria, maria.id, at("09:05")))
        val activity = launch(data(bindings, sessions))
        val on = texts(activity)
        assertTrue("título mantém a contagem: $on", "Esperando atendimento (1)" in on)
        assertTrue(
            "ajuda de todos respondidos: $on",
            "Você já respondeu. O robô volta sozinho 1 hora depois da sua última mensagem." in on,
        )
        assertFalse(
            "não pode mostrar ajuda de sem resposta: $on",
            "Pediram para falar com uma pessoa. O robô não responde a essas pessoas até você devolver." in on,
        )
        assertTrue("linha mostra Você respondeu com hora: $on", "Você respondeu · volta às 10:10" in on)
        assertTrue("não mostra Pediu há X para quem já teve resposta: $on", on.none { it.startsWith("Pediu há") || it == "Pediu agora" })
        assertEquals(1, activity.returnButtons().size)
    }

    @Test fun `when unanswered and answered requests are mixed the card shows mixed help text and puts unanswered first`() {
        val fakeNow = at("09:30")
        clientesNowEpochMs = { fakeNow }
        // José pediu muito antes, mas já foi respondido; Maria pediu depois e ainda espera resposta.
        val bindings = listOf(
            binding(chatJose, jose, paused = true).copy(lastSeenAt = fakeNow, pausedAt = at("09:10")),
            binding(chatMaria, maria, paused = false).copy(lastSeenAt = fakeNow),
        )
        val sessions = listOf(
            human(chatJose, jose.id, at("06:30")),
            human(chatMaria, maria.id, at("09:18")),
        )
        val activity = launch(data(bindings, sessions))
        val on = texts(activity)
        assertTrue("Esperando atendimento (2)" in on)
        assertTrue(
            "ajuda mista: $on",
            "Pediram para falar com uma pessoa. O robô só volta sozinho para quem você já respondeu." in on,
        )
        assertFalse("Pediram para falar com uma pessoa. O robô não responde a essas pessoas até você devolver." in on)
        assertFalse("Você já respondeu. O robô volta sozinho 1 hora depois da sua última mensagem." in on)
        assertTrue("sem resposta continua mostrando Pediu há X: $on", "Pediu há 12 min" in on)
        assertTrue("respondido mostra Você respondeu · volta às 10:10: $on", "Você respondeu · volta às 10:10" in on)
        val buttons = activity.returnButtons()
        assertEquals(2, buttons.size)
        val order = buttons.sortedBy { it.boundsInRoot.top }
            .map { it.config[SemanticsProperties.ContentDescription].first() }
        assertEquals(
            "quem ainda não teve resposta vem primeiro no cartão",
            listOf("Devolver ao robô: Maria Souza", "Devolver ao robô: José Lima"),
            order,
        )
    }

    @Test fun `answered return hour in the waiting card follows the store timezone`() {
        val manaus = ZoneId.of("America/Manaus")
        val fakeNow = at("09:30", tz = zone)
        clientesNowEpochMs = { fakeNow }
        // 09:10 em São Paulo (UTC-3) = 08:10 em Manaus (UTC-4) -> volta às 09:10 em Manaus.
        val bindings = listOf(binding(chatMaria, maria, paused = true).copy(lastSeenAt = fakeNow, pausedAt = at("09:10", tz = zone)))
        val sessions = listOf(human(chatMaria, maria.id, at("09:05", tz = zone)))
        val activity = launch(data(bindings, sessions).copy(zone = manaus))
        val on = texts(activity)
        assertTrue("hora no fuso do salão (Manaus): $on", "Você respondeu · volta às 09:10" in on)
        assertFalse("não pode usar fuso de São Paulo quando a loja está em Manaus: $on", "Você respondeu · volta às 10:10" in on)
    }
}
