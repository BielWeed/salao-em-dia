package com.barberflow.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.barberflow.app.BuildConfig
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TRIAL_EXPIRED_MESSAGE
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.BookingDayChip
import com.barberflow.app.agenda.BookingDaySelectorRow
import com.barberflow.app.agenda.SelectableChip
import com.barberflow.app.agenda.TimeSlotGrid
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.barbearia.salonServiceSuggestions
import com.barberflow.app.clientesconversas.BlocoWhatsApp
import com.barberflow.app.clientesconversas.ClienteDetalheModelo
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.ClientesFiltros
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.PontoStatus
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.clientesconversas.StatusDetalhe
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.mensagens.describePixKey
import com.barberflow.app.mensagens.isForeignPhoneKey
import com.barberflow.app.mensagens.normalizePixKey
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Regressões do Lote 1 da 0.5.108 (`05108-wcag-outline-e-pixkey`):
 * - `PixKey.isForeignPhoneKey` não classifica e-mail iniciado com `+` como telefone estrangeiro.
 * - TalkBack sem duplicação em `SegmentoDoSeletor` (preservando árvore unmerged), `TrialBanner`
 *   e `RobotStatusBanner` (`MISSING_ACTIVATION`).
 * - Contraste WCAG 1.4.11 (`outline` >= 3:1 quando ativo/não selecionado; `outlineVariant` quando
 *   desabilitado) verificado nos pixels reais desenhados em Robolectric `NATIVE`.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class WcagOutlinePixKey05108Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val wednesday: LocalDate = LocalDate.of(2026, 12, 23)
    private val saturday: LocalDate = LocalDate.of(2026, 12, 26)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        ActivationRuntime.resetForTest()
        hojeNowEpochMs = { epoch(saturday, 10, 0) }
        agendaNowEpochMs = { epoch(wednesday, 10, 0) }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        keysDirs.forEach { it.deleteRecursively() }
        keysDirs.clear()
        db?.close()
        db = null
    }

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun newTestKeys(): TestKeys {
        val dir = File(context.cacheDir, "wcag-05108-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += dir
        return TestKeys(dir)
    }

    private fun hostWith(busy: Boolean = false): ScreenHost = ScreenHost(
        busy = busy,
        execute = {},
        navigate = {},
        onOpenAppointment = {},
    )

    private fun readyAppData(
        services: List<ServiceEntity> = listOf(ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)),
        clients: List<ClientEntity> = listOf(ClientEntity("c1", "Maria Clara", "(34) 99123-4567", null, true)),
    ): AppData = AppData(
        services = services,
        professionals = listOf(ProfessionalEntity("p1", "Rafael Nogueira", active = true)),
        clients = clients,
        appointments = emptyList(),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", wednesday.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = services.map { ProfessionalServiceEntity("p1", it.id) },
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun nodeWithTextInTopWindow(text: String): SemanticsNode =
        roots().last().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        } ?: error("nenhum nó com texto '$text' na janela do topo; textos=${texts()}")

    private fun focusSearchField(node: SemanticsNode) {
        val action = node.config.getOrNull(SemanticsActions.RequestFocus)?.action
            ?: node.config.getOrNull(SemanticsActions.OnClick)?.action
            ?: error("campo de busca sem ação de foco")
        assertTrue("campo de busca recusou o foco", action.invoke())
        settle()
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

    private data class RenderedWindow(
        val bitmap: Bitmap,
        val rootOffsetX: Int,
        val rootOffsetY: Int,
    )

    @OptIn(InternalComposeUiApi::class)
    private fun renderNodeWindow(node: SemanticsNode): RenderedWindow {
        settle()
        val candidateWindows = (
            listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            ).filter { it.isAttachedToWindow }
        val targetDecor = candidateWindows.lastOrNull { decor ->
            val rootNode = findRoot(decor)?.semanticsOwner?.rootSemanticsNode ?: return@lastOrNull false
            rootNode.walk().any { it.id == node.id }
        } ?: error("janela do nó id=${node.id} não encontrada")
        val composeView = checkNotNull(findRoot(targetDecor) as? View) { "RootForTest não é View" }
        assertTrue(
            "decorView sem dimensão: ${targetDecor.width}x${targetDecor.height}",
            targetDecor.width > 0 && targetDecor.height > 0,
        )
        val bitmap = Bitmap.createBitmap(targetDecor.width, targetDecor.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(AndroidColor.WHITE)
        targetDecor.draw(canvas)
        val decorLoc = IntArray(2)
        val composeLoc = IntArray(2)
        targetDecor.getLocationInWindow(decorLoc)
        composeView.getLocationInWindow(composeLoc)
        return RenderedWindow(
            bitmap = bitmap,
            rootOffsetX = composeLoc[0] - decorLoc[0],
            rootOffsetY = composeLoc[1] - decorLoc[1],
        )
    }

    private fun colorMatches(pixelArgb: Int, expectedArgb: Int, tolerance: Int = 6): Boolean =
        abs(AndroidColor.red(pixelArgb) - AndroidColor.red(expectedArgb)) <= tolerance &&
            abs(AndroidColor.green(pixelArgb) - AndroidColor.green(expectedArgb)) <= tolerance &&
            abs(AndroidColor.blue(pixelArgb) - AndroidColor.blue(expectedArgb)) <= tolerance

    /**
     * Procura uma linha horizontal contínua de pixels da borda superior na faixa central reta
     * (longe dos cantos arredondados e acima do texto). Em `xhdpi` (2px por dp), um stroke de 1dp
     * garante pelo menos uma linha inteira com cor pura, evitando qualquer flakiness de anti-aliasing.
     */
    private fun hasTopHorizontalBorder(
        rendered: RenderedWindow,
        boundsInRoot: Rect,
        color: Color,
    ): Boolean {
        val left = (boundsInRoot.left + rendered.rootOffsetX).roundToInt()
        val right = (boundsInRoot.right + rendered.rootOffsetX).roundToInt()
        val top = (boundsInRoot.top + rendered.rootOffsetY).roundToInt()
        val bottom = (boundsInRoot.bottom + rendered.rootOffsetY).roundToInt()
        val width = right - left
        val height = bottom - top
        if (width < 12 || height < 12) return false

        val centerX = (left + right) / 2
        val halfSpan = min(8, (width / 8).coerceAtLeast(3))
        val xStart = (centerX - halfSpan).coerceIn(0, rendered.bitmap.width - 1)
        val xEnd = (centerX + halfSpan).coerceIn(xStart, rendered.bitmap.width - 1)
        val yStart = top.coerceIn(0, rendered.bitmap.height - 1)
        val yEnd = (top + min(22, height / 4)).coerceIn(yStart, rendered.bitmap.height - 1)
        val targetArgb = color.toArgb()

        for (y in yStart..yEnd) {
            var allMatch = true
            for (x in xStart..xEnd) {
                if (!colorMatches(rendered.bitmap.getPixel(x, y), targetArgb)) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return true
        }
        return false
    }

    private fun assertTopBorderColor(
        node: SemanticsNode,
        expected: Color,
        forbidden: List<Color>,
        label: String,
    ) {
        val rendered = renderNodeWindow(node)
        try {
            assertTrue(
                "$label: esperava borda superior com cor ${Integer.toHexString(expected.toArgb())} em ${node.boundsInRoot}",
                hasTopHorizontalBorder(rendered, node.boundsInRoot, expected),
            )
            for (wrong in forbidden) {
                assertFalse(
                    "$label: não deveria desenhar borda com cor ${Integer.toHexString(wrong.toArgb())} em ${node.boundsInRoot}",
                    hasTopHorizontalBorder(rendered, node.boundsInRoot, wrong),
                )
            }
        } finally {
            rendered.bitmap.recycle()
        }
    }

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = luminance(foreground)
        val l2 = luminance(background)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    // ---- 1. PixKey: e-mails iniciados com '+' vs telefones estrangeiros e +55 ----

    @Test
    fun `PixKey email iniciado com mais nao e tratado como telefone estrangeiro`() {
        val plusEmails = listOf(
            "+pix@salao.com" to "+pix@salao.com",
            "+55@salao.com" to "+55@salao.com",
            "+Pix.Salao@Exemplo.COM" to "+pix.salao@exemplo.com",
            " \u200E\u00A0+pix@salao.com\u202F " to "+pix@salao.com",
            "\u200E\u00A0+55@Salao.COM\u00A0" to "+55@salao.com",
        )
        for ((raw, expected) in plusEmails) {
            assertFalse("e-mail '$raw' não é telefone estrangeiro", isForeignPhoneKey(raw))
            assertEquals("normalizePixKey('$raw')", expected, normalizePixKey(raw))
            assertEquals("describePixKey('$raw')", "E-mail", describePixKey(raw))
            assertFalse("e-mail normalizado '$expected' não é telefone estrangeiro", isForeignPhoneKey(expected))
            assertEquals("describePixKey('$expected')", "E-mail", describePixKey(expected))
        }

        // Bordas com NEL/inválido contendo '@' e entradas vazias.
        assertNull(normalizePixKey("\u0085+pix@salao.com\u0085"))
        assertFalse(isForeignPhoneKey("\u0085+pix@salao.com\u0085"))
        assertEquals("E-mail", describePixKey("\u0085+pix@salao.com\u0085"))
        assertNull(normalizePixKey("+pix@semponto"))
        assertFalse(isForeignPhoneKey("+pix@semponto"))
        assertFalse(isForeignPhoneKey("+@"))
        assertFalse(isForeignPhoneKey(""))
        assertFalse(isForeignPhoneKey("   "))

        // Controle: telefones estrangeiros reais seguem detectados e +55 continua brasileiro.
        val foreignPhones = listOf(
            "+351912345678" to "+351912345678",
            " \u200E+351 912 345 678\u00A0 " to "+351912345678",
            "+15551234567" to "+15551234567",
        )
        for ((raw, expected) in foreignPhones) {
            assertTrue("telefone estrangeiro '$raw' deve ser detectado", isForeignPhoneKey(raw))
            assertEquals(expected, normalizePixKey(raw))
            assertEquals("telefone de outro país", describePixKey(raw))
        }

        val brazilPhones = listOf(
            "+5534999991234" to "+5534999991234",
            "\u200E+55 (34) 99999-1234\u00A0" to "+5534999991234",
        )
        for ((raw, expected) in brazilPhones) {
            assertFalse("celular brasileiro '$raw' não é telefone estrangeiro", isForeignPhoneKey(raw))
            assertEquals(expected, normalizePixKey(raw))
            assertEquals("Celular", describePixKey(raw))
        }
    }

    // ---- 2. TalkBack seguro: SegmentoDoSeletor, TrialBanner e RobotStatusBanner ----

    @Test
    fun `SegmentoDoSeletor nao duplica rotulo na arvore mesclada e preserva texto na arvore sem mesclar`() {
        val contatos = listOf(
            ContatoCelular(1L, "k-carlos", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null))),
        )
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(contatos, false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }

        for (rotulo in listOf(ContatosTextos.SELETOR_CLIENTE, ContatosTextos.SELETOR_BLOQUEAR)) {
            val segmento = nodeWithDescription("$rotulo, Carlos Mendes")
            assertEquals(Role.RadioButton, segmento.role())
            assertTrue(segmento.config.contains(SemanticsActions.OnClick))
            assertTrue(
                "segmento '$rotulo' não deve duplicar Text na árvore mesclada",
                segmento.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue(
                "segmento '$rotulo' não deve expor filhos na árvore mesclada",
                segmento.children.isEmpty(),
            )
            // Árvore unmerged preservada para medição de layout (ContatosSeletorLetraTest).
            val textoUnmerged = textoSolto(rotulo)
            confereInteiro(textoUnmerged, "SegmentoDoSeletor $rotulo")
        }
        assertTrue(
            "árvore mesclada não pode expor 'Cliente' nem 'Bloquear' soltos",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text == ContatosTextos.SELETOR_CLIENTE || it.text == ContatosTextos.SELETOR_BLOQUEAR
                }
            },
        )
    }

    @Test
    fun `TrialBanner remove Ver da arvore mesclada mantendo contentDescription e texto da data`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val now = Instant.parse("2026-12-26T15:00:00Z")
        val expiresAt = Instant.parse("2026-12-27T02:59:59Z")
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { now },
        )
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.trialToken(deviceId, now.minusSeconds(3600), expiresAt)))
        }
        ActivationRuntime.setForTest(controller)
        val openedDb = openInMemoryDb()

        mostrar {
            HojeScreen(db = openedDb, data = readyAppData(), host = hostWith())
        }
        awaitCondition("TrialBanner não apareceu; descrições=${descriptions()}") {
            descriptions().any { it == "Teste grátis: termina sábado, 26 de dezembro, Ver" }
        }

        val banner = nodeWithDescription("Teste grátis: termina sábado, 26 de dezembro, Ver")
        val mergedTexts = banner.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "TrialBanner não pode duplicar texto nem 'Ver' na árvore mesclada; textos=$mergedTexts",
            mergedTexts.isEmpty(),
        )
        assertTrue(
            "texto visual da data deve permanecer na árvore sem mesclar",
            allUnmergedNodes().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Teste grátis: termina sábado, 26/12" }
            },
        )
        assertTrue(
            "árvore mesclada não pode expor 'Ver' avulso",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Ver" }
            },
        )
    }

    @Test
    fun `RobotStatusBanner MISSING_ACTIVATION limpa actionLabel na arvore mesclada quando talkBackBanner existe`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        var currentClock = Instant.parse("2026-04-18T12:00:00Z")
        val paidIssued = Instant.parse("2026-03-19T12:00:00Z")
        val paidExpires = Instant.parse("2026-04-19T02:59:59Z")
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { currentClock },
        )
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.paidToken(deviceId, paidIssued, paidExpires)))
        }
        currentClock = Instant.parse("2026-04-20T12:00:00Z")
        ActivationRuntime.setForTest(controller)
        val openedDb = openInMemoryDb()

        mostrar {
            HojeScreen(db = openedDb, data = readyAppData(), host = hostWith())
        }
        val expectedVisual =
            "Seu plano terminou em 18/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
        val expectedAction = if (BuildConfig.PLAY_DISTRIBUTION) "Ativar" else "Enviar meu código"
        awaitCondition("banner plano vencido não apareceu; descrições=${descriptions()}") {
            descriptions().any { "18 de abril" in it && expectedAction in it }
        }

        val banner = nodeWithDescription(
            "Seu plano terminou em 18 de abril. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente., $expectedAction",
        )
        val desc = banner.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().singleOrNull().orEmpty()
        assertTrue("talkBackBanner deve verbalizar data e ação; veio='$desc'", desc.contains("18 de abril") && desc.contains(expectedAction))
        val mergedTexts = banner.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "MISSING_ACTIVATION com talkBackBanner não pode duplicar Text na árvore mesclada; textos=$mergedTexts",
            mergedTexts.isEmpty(),
        )
        assertTrue(
            "texto visual do plano vencido deve permanecer na árvore sem mesclar",
            allUnmergedNodes().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedVisual }
            },
        )
        assertTrue(
            "árvore mesclada não pode expor '$expectedAction' duplicado",
            allNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedAction }
            },
        )
    }

    @Test
    fun `RobotStatusBanner MISSING_ACTIVATION preserva actionLabel na arvore mesclada quando talkBackBanner e nulo`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val trialStart = Instant.parse("2026-12-10T12:00:00Z")
        val trialEnd = trialStart.plus(Duration.ofDays(7))
        var currentClock = trialStart
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { currentClock },
        )
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.trialToken(deviceId, trialStart, trialEnd)))
        }
        currentClock = trialEnd.plusSeconds(5)
        ActivationRuntime.setForTest(controller)
        val openedDb = openInMemoryDb()

        mostrar {
            HojeScreen(db = openedDb, data = readyAppData(), host = hostWith())
        }
        val expectedAction = if (BuildConfig.PLAY_DISTRIBUTION) "Ativar" else "Enviar meu código"
        awaitCondition("banner teste vencido não apareceu; textos=${texts()}") {
            texts().any { it == TRIAL_EXPIRED_MESSAGE }
        }

        val banner = nodeWithText(TRIAL_EXPIRED_MESSAGE)
        assertTrue(
            "sem data dd/MM, talkBackBanner deve ser nulo (sem contentDescription sobrescrevendo)",
            banner.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().isEmpty(),
        )
        val mergedTexts = banner.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "actionLabel '$expectedAction' deve permanecer na árvore mesclada quando talkBackBanner == null; textos=$mergedTexts",
            expectedAction in mergedTexts,
        )
    }

    // ---- 3. Contraste WCAG 1.4.11 nos controles alterados (pixels reais desenhados) ----

    @Test
    fun `AgendaComponents SelectableChip BookingDaySelectorRow e TimeSlotGrid usam outline habilitados e outlineVariant desabilitados`() {
        var enabled by mutableStateOf(true)
        mostrar {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SelectableChip(
                    label = "Manhã completa",
                    selected = false,
                    onClick = {},
                    enabled = enabled,
                )
                BookingDaySelectorRow(
                    days = listOf(BookingDayChip(wednesday, "Hoje", isSelected = true)),
                    onSelectDate = {},
                    onOpenDatePicker = {},
                    enabled = enabled,
                    contentPadding = PaddingValues(0.dp),
                )
                TimeSlotGrid(
                    slots = listOf(LocalTime.of(9, 0), LocalTime.of(10, 0)),
                    selectedTime = LocalTime.of(9, 0),
                    onSelectTime = {},
                    emptyMessage = "",
                    enabled = enabled,
                )
            }
        }

        assertTopBorderColor(
            node = nodeWithText("Manhã completa"),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "SelectableChip habilitado",
        )
        assertTopBorderColor(
            node = nodeWithText("Outra data"),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "BookingDaySelectorRow Outra data habilitado",
        )
        assertTopBorderColor(
            node = nodeWithText("10:00"),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "TimeSlotGridRow não selecionado habilitado",
        )

        enabled = false
        Snapshot.sendApplyNotifications()
        settle()

        assertTopBorderColor(
            node = nodeWithText("Manhã completa"),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline),
            label = "SelectableChip desabilitado",
        )
        assertTopBorderColor(
            node = nodeWithText("Outra data"),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline),
            label = "BookingDaySelectorRow Outra data desabilitado",
        )
        assertTopBorderColor(
            node = nodeWithText("10:00"),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline),
            label = "TimeSlotGridRow não selecionado desabilitado",
        )
    }

    @Test
    fun `ClienteDetalheSheet BotaoEditar usa outline habilitado e outlineVariant desabilitado`() {
        val openedDb = openInMemoryDb()
        val acoes = ClientesAcoes(openedDb)
        val bindings = ConversationBindings(openedDb)
        val detalhe = ClienteDetalheModelo(
            clientId = "c1",
            nome = "Maria Clara",
            subtitulos = listOf("(34) 99123-4567 · Cadastrado por você"),
            podeEditar = true,
            status = StatusDetalhe(
                icone = null,
                ponto = PontoStatus.VERDE,
                titulo = "Robô responde",
                texto = "Quando escrever, o robô responde.",
                quandoLigar = null,
            ),
            devolverConversaId = null,
            bloquearConversaIds = emptyList(),
            desbloquearConversaIds = emptyList(),
            desbloquearPedeConfirmacao = false,
            bloquearAntes = null,
            jaTenhoConversaId = null,
            dicaSemConversa = null,
            whatsapp = BlocoWhatsApp.Nenhum,
        )
        var busy by mutableStateOf(false)

        mostrar {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = emptyList(),
                acoes = acoes,
                bindings = bindings,
                host = hostWith(busy = busy),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        assertTopBorderColor(
            node = nodeWithTextInTopWindow(ClientesTextos.BOTAO_EDITAR),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "BotaoEditar habilitado",
        )

        busy = true
        Snapshot.sendApplyNotifications()
        settle()

        assertTopBorderColor(
            node = nodeWithTextInTopWindow(ClientesTextos.BOTAO_EDITAR),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline),
            label = "BotaoEditar desabilitado",
        )
    }

    @Test
    fun `BarbeariaScreen ServiceSuggestionsStrip usa outline habilitado e outlineVariant desabilitado`() {
        val openedDb = openInMemoryDb()
        val firstSuggestion = salonServiceSuggestions().first().name
        var busy by mutableStateOf(false)

        mostrar {
            BarbeariaScreen(
                db = openedDb,
                data = readyAppData(services = emptyList()),
                host = hostWith(busy = busy),
            )
        }
        tocar(nodeWithDescription("Adicionar serviço"), "Adicionar serviço")
        awaitCondition("sugestões de serviço não apareceram; textos=${texts()}") {
            texts().any { it == firstSuggestion }
        }

        assertTopBorderColor(
            node = nodeWithTextInTopWindow(firstSuggestion),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "ServiceSuggestionsStrip habilitado",
        )

        busy = true
        Snapshot.sendApplyNotifications()
        settle()

        assertTopBorderColor(
            node = nodeWithTextInTopWindow(firstSuggestion),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline),
            label = "ServiceSuggestionsStrip desabilitado",
        )
    }

    @Test
    fun `ClientesFiltros nao selecionado usa outline`() {
        mostrar {
            Column(Modifier.fillMaxWidth()) {
                ClientesFiltros(
                    filtro = FiltroClientes.TODOS,
                    comVoce = 2,
                    bloqueados = 1,
                    onFiltro = {},
                )
            }
        }
        val filtroComVoce = nodeWithDescription(ClientesTextos.filtroDescricao(ClientesTextos.FILTRO_COM_VOCE, 2))
        assertTopBorderColor(
            node = filtroComVoce,
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "ClientesFiltros não selecionado",
        )
    }

    @Test
    fun `ClientesScreen ClientSearchBar usa outline sem foco e primary focado`() {
        val openedDb = openInMemoryDb()
        lateinit var focusManager: FocusManager
        mostrar {
            focusManager = LocalFocusManager.current
            ClientesTela(
                db = openedDb,
                data = readyAppData(),
                host = hostWith(),
                robot = null,
            )
        }
        focusManager.clearFocus(force = true)
        settle()
        val searchField = nodeWithDescription(ClientesTextos.DESCRICAO_BUSCA)
        assertFalse(searchField.config.getOrNull(SemanticsProperties.Focused) == true)
        assertTopBorderColor(
            node = searchField,
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant, BarberColorScheme.primary),
            label = "ClientSearchBar sem foco",
        )

        focusSearchField(searchField)
        val focusedField = nodeWithDescription(ClientesTextos.DESCRICAO_BUSCA)
        assertEquals(true, focusedField.config.getOrNull(SemanticsProperties.Focused))
        assertTopBorderColor(
            node = focusedField,
            expected = BarberColorScheme.primary,
            forbidden = listOf(BarberColorScheme.outline, BarberColorScheme.outlineVariant),
            label = "ClientSearchBar focado",
        )
    }

    @Test
    fun `ContatosListaTela BuscaContatos e FiltroDeContatos usam outline ativo primary focado e outlineVariant desabilitado`() {
        val contatos = listOf(
            ContatoCelular(1L, "k-carlos", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null))),
        )
        var salvando by mutableStateOf(false)
        lateinit var focusManager: FocusManager

        mostrar {
            focusManager = LocalFocusManager.current
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(contatos, false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                salvando = salvando,
            )
        }
        focusManager.clearFocus(force = true)
        settle()

        fun findBusca(): SemanticsNode = nodeWithDescription(ContatosTextos.BUSCA_CONTATOS)

        fun findFiltroJaConversaram(): SemanticsNode = allNodes().first {
            it.role() == Role.Tab &&
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d ->
                    d.startsWith(ContatosTextos.FILTRO_JA_CONVERSARAM)
                }
        }

        val buscaSemFoco = findBusca()
        assertFalse(buscaSemFoco.config.getOrNull(SemanticsProperties.Focused) == true)
        assertTopBorderColor(
            node = buscaSemFoco,
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant, BarberColorScheme.primary),
            label = "BuscaContatos habilitado sem foco",
        )
        assertTopBorderColor(
            node = findFiltroJaConversaram(),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "FiltroDeContatos habilitado não selecionado",
        )

        focusSearchField(findBusca())
        assertEquals(true, findBusca().config.getOrNull(SemanticsProperties.Focused))
        assertTopBorderColor(
            node = findBusca(),
            expected = BarberColorScheme.primary,
            forbidden = listOf(BarberColorScheme.outline, BarberColorScheme.outlineVariant),
            label = "BuscaContatos habilitado focado",
        )

        salvando = true
        Snapshot.sendApplyNotifications()
        settle()

        assertTopBorderColor(
            node = findBusca(),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline, BarberColorScheme.primary),
            label = "BuscaContatos desabilitado",
        )
        assertTopBorderColor(
            node = findFiltroJaConversaram(),
            expected = BarberColorScheme.outlineVariant,
            forbidden = listOf(BarberColorScheme.outline),
            label = "FiltroDeContatos desabilitado",
        )
    }

    @Test
    fun `RoboGeralCard BotaoPilula Cancelar usa outline quando habilitado`() {
        mostrar {
            RoboGeralCard(
                estado = RoboGeralEstado.Ligado(atendendoAgora = 1),
                onLigar = {},
                onDesligar = {},
                onResolver = {},
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }

        val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
        tocar(chave, "chave")
        mostra("Desligar o robô para todos?", ClientesTextos.CANCELAR)

        assertTopBorderColor(
            node = nodeWithTextInTopWindow(ClientesTextos.CANCELAR),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "RoboGeralCard BotaoPilula Cancelar",
        )
    }

    @Test
    fun `AgendaScreen botao outra data e AgendaDayChipCard de hoje nao selecionado usam outline`() {
        val openedDb = openInMemoryDb()
        mostrar {
            AgendaScreen(
                db = openedDb,
                data = readyAppData(),
                host = hostWith(),
            )
        }

        val outroDia = nodeWithDescription("Qui, dia 24")
        tocar(outroDia, "Qui, dia 24")

        val botaoOutraData = nodeWithDescription("Escolher outra data")
        val chipHoje = nodeWithDescription("Qua, dia 23, hoje")
        assertEquals(false, chipHoje.config.getOrNull(SemanticsProperties.Selected))

        assertTopBorderColor(
            node = botaoOutraData,
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "AgendaScreen Escolher outra data",
        )
        assertTopBorderColor(
            node = chipHoje,
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "AgendaDayChipCard hoje não selecionado",
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h1200dp-xhdpi")
    fun `OperationsHistoryPanel CollapsibleHistoryCard usa outline na borda`() {
        val openedDb = openInMemoryDb()
        val flows = HistoryDataFlows(
            appointments = { MutableStateFlow(emptyList<AppointmentEntity>()) },
            displayReminders = { MutableStateFlow(emptyList<ReminderEntity>()) },
            auditEvents = { MutableStateFlow(emptyList<AuditEventEntity>()) },
            clients = { MutableStateFlow(emptyList<ClientEntity>()) },
            settings = { MutableStateFlow<BotSettingsEntity?>(null) },
        )
        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = openedDb, dataFlows = flows)
            }
        }
        awaitCondition("cartão Histórico não carregou; textos=${texts()}") {
            texts().contains("Histórico") && texts().contains("Nenhum registro ainda")
        }

        assertTopBorderColor(
            node = clickableWithText("Histórico"),
            expected = BarberColorScheme.outline,
            forbidden = listOf(BarberColorScheme.outlineVariant),
            label = "CollapsibleHistoryCard",
        )
    }

    @Test
    fun `BarberColorScheme outline e primary cumprem WCAG 1_4_11 enquanto outlineVariant fica abaixo`() {
        val outlineOnSurface = contrastRatio(BarberColorScheme.outline, BarberColorScheme.surface)
        val outlineOnBackground = contrastRatio(BarberColorScheme.outline, BarberColorScheme.background)
        val primaryOnSurface = contrastRatio(BarberColorScheme.primary, BarberColorScheme.surface)
        val variantOnSurface = contrastRatio(BarberColorScheme.outlineVariant, BarberColorScheme.surface)

        assertTrue("outline sobre surface deve ser >= 3:1; veio $outlineOnSurface", outlineOnSurface >= 3.0)
        assertTrue("outline sobre background deve ser >= 3:1; veio $outlineOnBackground", outlineOnBackground >= 3.0)
        assertTrue("primary sobre surface deve ser >= 3:1; veio $primaryOnSurface", primaryOnSurface >= 3.0)
        assertTrue("outlineVariant sobre surface é < 3:1 (reservado a desabilitado/decorativo); veio $variantOnSurface", variantOnSurface < 3.0)
    }
}
