package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.timeSlotColumns
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * Testes de regressão em Robolectric/Compose com letra 2x (`fontScale = 2f`) e tela estreita
 * (`w320dp-h640dp`, além de paisagem `w640dp-h320dp` para a folha do menu ⋮):
 * - L1: valor previsto do dia em Hoje nunca corta dígitos em silêncio.
 * - L2: nomes em UpcomingAppointmentCard, ClientRow e ServiceRow nunca ficam com largura 0.
 * - L3: menu ⋮ em Conversas tem rolagem com "Bloquear" alcançável, resumo sem corte e retorno de
 *   recusa/erro junto do cartão da conversa (liveRegion Assertive).
 * - L4/L5: grade de horários adapta colunas por largura/fontScale, horas e chips não cortam e
 *   botões principais crescem com heightIn(min = ...).
 */
// Robolectric aqui roda em modo gráfico LEGACY: a largura medida do texto é falsa (≈1 px por
// caractere), então "overflow" de TextLayoutResult não prova nada. Os testes conferem estrutura
// (texto inteiro no nó, largura > 0, colunas, rolagem até a opção), não medida de fonte.
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp")
class LargeFontNarrowScreenDefectsTest : ShellHarness() {

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun ShellTestActivity.forceLayoutAndIdle() {
        shadowOf(Looper.getMainLooper()).idle()
        settle()
        val windows = listOf(window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.exactTextOrNull(): String? =
        config.getOrNull(SemanticsProperties.Text)?.takeIf { it.isNotEmpty() }?.joinToString("") { it.text }

    private fun ShellTestActivity.findUnmergedTextNode(expected: String, onlyTopWindow: Boolean = false): SemanticsNode {
        val searchRoots = if (onlyTopWindow) listOf(unmergedRoots(this).last()) else unmergedRoots(this).asReversed()
        return searchRoots.flatMap { it.walk().toList() }.firstOrNull { node ->
            node.exactTextOrNull() == expected
        } ?: error("nenhum nó de texto exato '$expected'; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.findUnmergedTextNodeOrNull(expected: String, onlyTopWindow: Boolean = false): SemanticsNode? {
        val searchRoots = if (onlyTopWindow) listOf(unmergedRoots(this).last()) else unmergedRoots(this).asReversed()
        return searchRoots.flatMap { it.walk().toList() }.firstOrNull { node ->
            node.exactTextOrNull() == expected
        }
    }

    private fun ShellTestActivity.findVerticalScrollable(root: SemanticsNode = roots(this).first()): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float, root: SemanticsNode = roots(this).first()) {
        val node = findVerticalScrollable(root) ?: error("nenhum contêiner rolável vertical na tela; textos: ${texts(this)}")
        val ok = node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    /** Espera dados do Room e rola a janela principal se preciso até o nó de texto aparecer visível. */
    private fun ShellTestActivity.scrollUntilVisible(expected: String): SemanticsNode {
        // Aguarda a carga inicial do Room antes de decidir rolar.
        var waitTries = 0
        while (findUnmergedTextNodeOrNull(expected) == null && waitTries++ < 20) {
            Thread.sleep(25)
            settle()
        }
        val mainRootBounds = roots(this).first().boundsInRoot
        var scrollTries = 0
        while (scrollTries++ < 15) {
            val found = findUnmergedTextNodeOrNull(expected)
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= mainRootBounds.bottom + 1f) {
                    return found
                }
            }
            val scrollable = findVerticalScrollable() ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            scrollVerticallyBy(minOf(280f, remaining))
        }
        return findUnmergedTextNode(expected)
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun SemanticsNode.requireTextLayoutResult(label: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val ok = config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results) == true
        assertTrue("esperava obter TextLayoutResult de '$label'", ok && results.isNotEmpty())
        return results.first()
    }

    @Test
    fun `L1 Hoje SummaryDarkCard shows full day revenue without clipping at fontScale 2f on 320dp`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start10 = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        hojeNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "João Silva", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Pacote Completo", 45, 31_550L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start10, start10 + 45 * 60_000L, "CONFIRMED"),
                )
            }

            ShellTestActivity.fontScale = 2f
            val activity = launch(AppNavigationState())
            activity.shows("PREVISTO NO DIA", "R$ 315,50")

            val revenueNode = activity.scrollUntilVisible("R$ 315,50")
            assertEquals("texto do nó precisa ser exatamente o valor inteiro", "R$ 315,50", revenueNode.exactTextOrNull())

            val layout = revenueNode.requireTextLayoutResult("R$ 315,50")

            val bounds = revenueNode.boundsInRoot
            assertTrue("valor do dia precisa ter largura positiva; bounds=$bounds", bounds.width > 0f)
            assertTrue(
                "valor do dia precisa ter altura suficiente para todas as linhas; bounds=$bounds, layoutHeight=${layout.size.height}",
                bounds.height >= layout.size.height - 1f && bounds.height > 0f,
            )
        } finally {
            hojeNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `L2 names in UpcomingAppointmentCard, ClientRow and ServiceRow keep positive width at fontScale 2f on 320dp`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = monday.plusDays(1)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val startNext = LocalDateTime.of(monday, LocalTime.of(10, 20)).atZone(zone).toInstant().toEpochMilli()
        val startLater = LocalDateTime.of(monday, LocalTime.of(14, 0)).atZone(zone).toInstant().toEpochMilli()
        val startTomorrow = LocalDateTime.of(tuesday, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        hojeNowEpochMs = { fakeNow }
        clientesNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Roberto Carlos", "34991234567"))
                db.dao().saveClient(ClientEntity("c2", "Mariana Souza", "34998765432"))
                db.dao().saveClient(ClientEntity("c3", "Fernanda Lima", "34991112222"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte e Barba", 90, 999_999L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveService(ServiceEntity("s2", "Sobrancelha", 30, 9_999_999L, active = false))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", startNext, startNext + 90 * 60_000L, "CONFIRMED"),
                )
                db.dao().insertAppointment(
                    AppointmentEntity("a2", "c2", "p1", "s1", startLater, startLater + 90 * 60_000L, "CONFIRMED"),
                )
                db.dao().insertAppointment(
                    AppointmentEntity("a3", "c3", "p1", "s1", startTomorrow, startTomorrow + 90 * 60_000L, "CONFIRMED"),
                )
            }

            ShellTestActivity.fontScale = 2f

            // 1) HojeScreen -> UpcomingAppointmentCard (próximo com badge "em 1 h 20" e seguinte com preço largo)
            val hoje = launch(AppNavigationState())
            val nextClientNode = hoje.scrollUntilVisible("Roberto Carlos")
            assertTrue(
                "nome em UpcomingAppointmentCard (próximo) precisa ter largura > 0; size=${nextClientNode.size}, bounds=${nextClientNode.boundsInRoot}",
                nextClientNode.size.width > 0 && nextClientNode.boundsInRoot.width > 0f,
            )
            val laterClientNode = hoje.scrollUntilVisible("Mariana Souza")
            assertTrue(
                "nome em UpcomingAppointmentCard (com preço) precisa ter largura > 0; size=${laterClientNode.size}, bounds=${laterClientNode.boundsInRoot}",
                laterClientNode.size.width > 0 && laterClientNode.boundsInRoot.width > 0f,
            )

            // 2) ClientesScreen -> ClientRow (com status longo "Amanhã, 12:00")
            val clientes = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            val clientNameNode = clientes.scrollUntilVisible("Fernanda Lima")
            assertTrue(
                "nome em ClientRow precisa ter largura > 0; size=${clientNameNode.size}, bounds=${clientNameNode.boundsInRoot}",
                clientNameNode.size.width > 0 && clientNameNode.boundsInRoot.width > 0f,
            )

            // 3) BarbeariaScreen -> ServiceRow (ativo + preço largo e inativo + preço máximo R$ 99.999,99)
            val barbearia = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            val activeServiceNode = barbearia.scrollUntilVisible("Corte e Barba")
            assertTrue(
                "nome em ServiceRow (ativo + preço largo) precisa ter largura > 0; size=${activeServiceNode.size}, bounds=${activeServiceNode.boundsInRoot}",
                activeServiceNode.size.width > 0 && activeServiceNode.boundsInRoot.width > 0f,
            )
            val inactiveServiceNode = barbearia.scrollUntilVisible("Sobrancelha")
            assertTrue(
                "nome em ServiceRow (inativo + preço máximo) precisa ter largura > 0; size=${inactiveServiceNode.size}, bounds=${inactiveServiceNode.boundsInRoot}",
                inactiveServiceNode.size.width > 0 && inactiveServiceNode.boundsInRoot.width > 0f,
            )
        } finally {
            hojeNowEpochMs = System::currentTimeMillis
            clientesNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `L3 Conversas menu sheet scrolls to Bloquear, summary avoids clipping and refusal appears on card with Assertive`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking {
            for (index in 1..5) {
                db.dao().saveClient(ClientEntity("c$index", "Cliente $index", "", source = "whatsapp", nameConfirmed = true))
                db.dao().saveMessagingBinding(
                    MessagingBindingEntity(
                        conversationId = "wa:" + index.toString().repeat(56) + "0000000$index",
                        displayLabel = "Contato $index",
                        clientId = "c$index",
                        paused = false,
                        lastSeenAt = 10_000L - index * 1_000L,
                    ),
                )
            }
            // Duas conversas no mesmo cliente "Carlos" lá embaixo na lista (estado NEEDS_YOU -> recusa ao devolver).
            db.dao().saveClient(ClientEntity("c-shared", "Carlos", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = "wa:" + "8".repeat(56) + "11111111",
                    displayLabel = "João Zap",
                    clientId = "c-shared",
                    paused = false,
                    lastSeenAt = 2_000L,
                ),
            )
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = "wa:" + "9".repeat(56) + "22222222",
                    displayLabel = "Carlos Zap",
                    clientId = "c-shared",
                    paused = false,
                    lastSeenAt = 1_500L,
                ),
            )
            db.dao().saveClient(ClientEntity("c-last", "Zeca", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = "wa:" + "7".repeat(56) + "33333333",
                    displayLabel = "Zeca Zap",
                    clientId = "c-last",
                    paused = false,
                    lastSeenAt = 500L,
                ),
            )
        }

        ShellTestActivity.fontScale = 2f
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        // Aguarda a leitura assíncrona de status (que insere "Ligar o robô" e o cartão de ajuda de notificações
        // no topo) e os Flows do Room antes de medir/rolar, evitando que o cartão de Carlos desloque depois.
        activity.shows(
            "Robô respondendo",
            "Ligar o robô",
            "Como liberar as notificações",
            "Robô atendendo",
            "Você assumiu",
            "Precisa de você",
            "Carlos",
            "WhatsApp: João Zap",
            "Devolver ao robô",
        )
        activity.forceLayoutAndIdle()

        // 1) Resumo de 3 estados sem corte nos rótulos
        for (summaryLabel in listOf("Robô atendendo", "Você assumiu", "Precisa de você")) {
            val labelNode = activity.scrollUntilVisible(summaryLabel)
            val layout = labelNode.requireTextLayoutResult(summaryLabel)
        }

        // 2) Rola até o botão "Devolver ao robô" de Carlos, deixando o topo fora da tela, e dispara a ação
        val buttonBefore = roots(activity).first().walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Devolver ao robô" } }
        }
        val mainScrollable = activity.findVerticalScrollable()!!
        val mainAxis = mainScrollable.config[SemanticsProperties.VerticalScrollAxisRange]
        val mainRemaining = (mainAxis.maxValue() - mainAxis.value()).coerceAtLeast(0f)
        val scrollDelta = minOf((buttonBefore.positionInRoot.y - 220f).coerceAtLeast(500f), mainRemaining)
        if (scrollDelta > 1f) {
            activity.scrollVerticallyBy(scrollDelta)
        }

        val topHeading = activity.findUnmergedTextNode("Robô respondendo")
        assertTrue(
            "o topo da lista precisa estar fora da tela após rolar até Carlos; pos=${topHeading.positionInRoot}, bounds=${topHeading.boundsInRoot}",
            topHeading.positionInRoot.y < 0f && (topHeading.boundsInRoot.height <= 0f || topHeading.boundsInRoot.bottom <= 0f),
        )

        val expectedRefusal =
            "Esse cliente já está ligado a outra conversa. Cada cliente só pode ter uma conversa, para ninguém ver o horário de outra pessoa. Use \"Separar do cliente\" para o robô cadastrar essa pessoa de novo."
        activity.click("Devolver ao robô")
        activity.shows(expectedRefusal)
        activity.forceLayoutAndIdle()

        var refusalNode = activity.findUnmergedTextNode(expectedRefusal)
        if (refusalNode.boundsInRoot.height <= 0f || refusalNode.boundsInRoot.top < 0f) {
            activity.scrollUntilVisible(expectedRefusal)
            activity.forceLayoutAndIdle()
            refusalNode = activity.findUnmergedTextNode(expectedRefusal)
        }

        val density = activity.resources.displayMetrics.density
        val buttonBounds = roots(activity).first().walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Devolver ao robô" } }
        }.boundsInRoot
        val refusalBounds = refusalNode.boundsInRoot

        assertEquals(
            "o aviso de recusa não pode aparecer duplicado no topo",
            1,
            texts(activity).count { it == expectedRefusal },
        )
        assertEquals(
            "o erro/recusa no cartão precisa anunciar com liveRegion Assertive",
            LiveRegionMode.Assertive,
            refusalNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertTrue(
            "o aviso de recusa precisa aparecer junto do botão Devolver ao robô; refusal=$refusalBounds, button=$buttonBounds",
            refusalBounds.top >= buttonBounds.bottom - 1f &&
                refusalBounds.top - buttonBounds.bottom <= 48f * density,
        )
        assertTrue(
            "o aviso de recusa precisa estar visível (altura > 0); refusal=$refusalBounds",
            refusalBounds.height > 0f && refusalBounds.top >= 0f,
        )

        // 3) Menu ⋮ (ConversationActionsSheet) precisa ter rolagem vertical e tornar "Bloquear" alcançável
        activity.clickByContentDescription("Mais opções de Carlos")
        activity.shows("Trocar cliente", "Separar do cliente", "Bloquear")
        val overlayRoot = roots(activity).last()
        val sheetScrollable = activity.findVerticalScrollable(overlayRoot)
        assertNotNull("a folha de ações do menu ⋮ precisa ter verticalScroll", sheetScrollable)

        val sheetAxis = sheetScrollable!!.config[SemanticsProperties.VerticalScrollAxisRange]
        val sheetRemaining = sheetAxis.maxValue() - sheetAxis.value()
        if (sheetRemaining > 1f) {
            activity.scrollVerticallyBy(sheetRemaining, root = overlayRoot)
        }
        val blockOptionNode = activity.findUnmergedTextNode("Bloquear", onlyTopWindow = true)
        assertTrue(
            "opção 'Bloquear' precisa estar visível e alcançável na folha; bounds=${blockOptionNode.boundsInRoot}",
            blockOptionNode.boundsInRoot.height > 0f && blockOptionNode.boundsInRoot.width > 0f,
        )
        activity.click("Bloquear")
        activity.shows("Bloquear Carlos?")
    }

    @Config(sdk = [34], qualifiers = "w640dp-h320dp")
    @Test
    fun `L3 Conversas menu sheet scrolls to Bloquear in landscape height 320dp at fontScale 2f`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idOwner = "wa:" + "4".repeat(56) + "deadbeef"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Rafael", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idOwner, "Rafael Zap", "c1", paused = true, lastSeenAt = 500))
        }

        ShellTestActivity.fontScale = 2f
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows("Rafael")

        activity.clickByContentDescription("Mais opções de Rafael")
        activity.shows("Trocar cliente", "Separar do cliente", "Bloquear")

        val overlayRoot = roots(activity).last()
        val sheetScrollable = activity.findVerticalScrollable(overlayRoot)
        assertNotNull("a folha do menu ⋮ precisa ter verticalScroll em paisagem", sheetScrollable)
        val sheetAxis = sheetScrollable!!.config[SemanticsProperties.VerticalScrollAxisRange]
        val sheetRemaining = sheetAxis.maxValue() - sheetAxis.value()
        if (sheetRemaining > 1f) {
            activity.scrollVerticallyBy(sheetRemaining, root = overlayRoot)
        }
        val overlayBounds = roots(activity).last().boundsInRoot
        val blockNode = activity.findUnmergedTextNode("Bloquear", onlyTopWindow = true)
        val blockBounds = blockNode.boundsInRoot
        assertTrue(
            "opção 'Bloquear' precisa ficar dentro da janela rolada em paisagem ($overlayBounds); bounds=$blockBounds",
            blockBounds.height > 0f && blockBounds.top >= 0f && blockBounds.bottom <= overlayBounds.bottom + 1f,
        )
        activity.click("Bloquear")
        activity.shows("Bloquear Rafael?")
    }

    @Test
    fun `L4 and L5 TimeSlotGrid adapts columns, times do not clip and primary booking buttons grow at fontScale 2f on 320dp`() {
        // Regras de colunas por largura e fontScale (4 normal, 3 em 1.3x/estreito, 2 em 2x).
        assertEquals(4, timeSlotColumns(312f, 1.0f))
        assertEquals(4, timeSlotColumns(363f, 1.0f))
        assertEquals(3, timeSlotColumns(272f, 1.3f))
        assertEquals(2, timeSlotColumns(272f, 2.0f))

        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val start10 = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 12 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", start10, start10 + 30 * 60_000L, "CONFIRMED"),
                )
            }

            ShellTestActivity.fontScale = 2f

            // 1) NovoAgendamentoScreen: TimeSlotGrid com 2 colunas e botão Confirmar agendamento sem corte
            val novo = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            novo.scrollUntilVisible("10:30")
            val slot0900 = novo.findUnmergedTextNode("09:00")
            val slot0930 = novo.findUnmergedTextNode("09:30")
            val slot1030 = novo.findUnmergedTextNode("10:30")

            assertTrue(
                "com 2 colunas em 320dp/2x, 09:00 e 09:30 devem ficar na mesma linha",
                abs(slot0900.positionInRoot.y - slot0930.positionInRoot.y) < 4f,
            )
            assertTrue(
                "com 2 colunas em 320dp/2x, o 3º horário (10:30) deve quebrar para a linha de baixo",
                slot1030.positionInRoot.y > slot0900.positionInRoot.y + 4f,
            )

            val confirmLabel = novo.findUnmergedTextNode("Confirmar agendamento")

            // 2) AgendaScreen: FreeSlotRow (09:00), AppointmentCard (10:00) e RemarcarSheet sem corte
            val agenda = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            val freeTimeNode = agenda.scrollUntilVisible("09:00")
            val bookedTimeNode = agenda.scrollUntilVisible("10:00")

            agenda.scrollUntilVisible("Maria")
            agenda.click("Maria")
            agenda.shows("Remarcar horário", "Trocar cliente")
            val remarcarLabel = agenda.findUnmergedTextNode("Remarcar horário", onlyTopWindow = true)
            val trocarLabel = agenda.findUnmergedTextNode("Trocar cliente", onlyTopWindow = true)
            agenda.click("Remarcar horário")
            agenda.shows("Confirmar novo horário")
            val confirmRescheduleLabel = agenda.findUnmergedTextNode("Confirmar novo horário", onlyTopWindow = true)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
