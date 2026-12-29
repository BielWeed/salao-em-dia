package com.barberflow.app.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.mensagens.ExemploConversaDialog
import com.barberflow.app.mensagens.exemploConversa
import com.barberflow.app.mensagens.textoParaTalkBackExemploConversa
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.screens.textoParaTalkBackComDatas
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de acessibilidade e UX do lote 0.5.99-hoje-a11y-polish:
 * - Datas dd/MM verbalizadas no TalkBack em TrialBanner e MISSING_ACTIVATION mantendo texto visual intacto.
 * - Abreviações de dia seguidas de dd/MM verbalizadas em ExemploConversaDialog sem ponto nem barra.
 * - Placeholders "—" em SummaryDarkCard expõem Carregando no contentDescription preservando "—" e "Carregando…".
 * - ConfirmarDesligarDialogo em RoboGeralCard fecha ao entrar em busy ou quando estado não permite desligar.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HojeA11yPolish0599Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2026, 12, 26)
    private val fakeNow: Long = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        ActivationRuntime.resetForTest()
        hojeNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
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

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun appDataBase(
        appointmentsLoaded: Boolean = true,
        servicesLoaded: Boolean = true,
    ): AppData = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        appointmentsLoaded = appointmentsLoaded,
        servicesLoaded = servicesLoaded,
    )

    private fun hostIdle(): ScreenHost = ScreenHost(
        busy = false,
        execute = {},
        navigate = {},
        onOpenAppointment = {},
    )

    private fun awaitTextOnScreen(expected: String) {
        var tries = 0
        while (tries++ < 200) {
            if (texts().any { it == expected }) return
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando '$expected'; textos=${texts()}", texts().any { it == expected })
    }

    @Test
    fun `textoParaTalkBackComDatas converte todos os meses validos e preserva texto fora da data`() {
        val months = listOf(
            "01/01" to "1 de janeiro",
            "02/02" to "2 de fevereiro",
            "03/03" to "3 de março",
            "18/04" to "18 de abril",
            "05/05" to "5 de maio",
            "06/06" to "6 de junho",
            "07/07" to "7 de julho",
            "08/08" to "8 de agosto",
            "18/09" to "18 de setembro",
            "10/10" to "10 de outubro",
            "11/11" to "11 de novembro",
            "26/12" to "26 de dezembro",
            "29/02" to "29 de fevereiro",
        )
        for ((input, expected) in months) {
            assertEquals(expected, textoParaTalkBackComDatas(input))
        }
        assertEquals(
            "Teste grátis: termina sábado, 26 de dezembro",
            textoParaTalkBackComDatas("Teste grátis: termina sábado, 26/12"),
        )
        assertEquals(
            "Seu plano termina sábado, 18 de abril. Fale com a gente para renovar.",
            textoParaTalkBackComDatas("Seu plano termina sábado, 18/04. Fale com a gente para renovar."),
        )
    }

    @Test
    fun `textoParaTalkBackComDatas nao corrompe datas invalidas data completa com ano nem valores em reais`() {
        val unchanged = listOf(
            "32/01",
            "00/12",
            "15/13",
            "15/00",
            "31/02",
            "31/04",
            "17/09/2026",
            "R$ 50",
            "R$ 19,90",
            "R$ 10/12",
            "10/100",
        )
        for (sample in unchanged) {
            assertEquals("não deveria alterar '$sample'", sample, textoParaTalkBackComDatas(sample))
        }
    }

    @Test
    fun `TrialBanner expoe mes por extenso no contentDescription mantendo data abreviada visivel`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "trial-a11y-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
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
            HojeScreen(db = openedDb, data = appDataBase(), host = hostIdle())
        }
        var tries = 0
        while (tries++ < 200) {
            if (descriptions().any { it == "Teste grátis: termina sábado, 26 de dezembro, Ver" }) break
            Thread.sleep(25)
            settle()
        }

        assertTrue(
            "texto visual do TrialBanner deve permanecer na árvore sem mesclar",
            allUnmergedNodes().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Teste grátis: termina sábado, 26/12" }
            },
        )
        assertTrue(
            "TrialBanner deve anunciar '26 de dezembro' no contentDescription; descrições=${descriptions()}",
            descriptions().any { it == "Teste grátis: termina sábado, 26 de dezembro, Ver" },
        )
        assertTrue(
            "TrialBanner não deve duplicar texto na árvore mesclada",
            nodeWithDescription("Teste grátis: termina sábado, 26 de dezembro, Ver")
                .config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
    }

    @Test
    fun `MISSING_ACTIVATION com plano pago vencido verbaliza mes por extenso mantendo texto visual`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "paid-a11y-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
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
            HojeScreen(db = openedDb, data = appDataBase(), host = hostIdle())
        }
        val expectedVisual =
            "Seu plano terminou em 18/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
        var tries = 0
        while (tries++ < 200) {
            if (descriptions().any { it.contains("Seu plano terminou em 18 de abril.") }) break
            Thread.sleep(25)
            settle()
        }

        assertTrue(
            "texto visual de MISSING_ACTIVATION deve permanecer na árvore sem mesclar",
            allUnmergedNodes().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedVisual }
            },
        )
        assertTrue(
            "MISSING_ACTIVATION com plano pago vencido deve anunciar '18 de abril'; descrições=${descriptions()}",
            descriptions().any { it.contains("Seu plano terminou em 18 de abril.") && !it.contains("18/04") },
        )
        assertTrue(
            "MISSING_ACTIVATION com plano pago vencido não deve duplicar texto na árvore mesclada",
            allNodes().filter { no ->
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.contains("Seu plano terminou em 18 de abril.") }
            }.all { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty() },
        )
    }

    @Test
    fun `textoParaTalkBackExemploConversa verbaliza todas as abreviacoes de dia seguidas de data sem ponto nem barra`() {
        val cases = listOf(
            "seg. 14/09" to "segunda-feira, 14 de setembro",
            "ter. 15/09" to "terça-feira, 15 de setembro",
            "qua. 16/09" to "quarta-feira, 16 de setembro",
            "qui. 17/09" to "quinta-feira, 17 de setembro",
            "sex. 18/09" to "sexta-feira, 18 de setembro",
            "sáb. 19/09" to "sábado, 19 de setembro",
            "SÁB. 19/09" to "sábado, 19 de setembro",
            "sáb.\u00A019/09" to "sábado, 19 de setembro",
            "dom. 20/09" to "domingo, 20 de setembro",
        )
        for ((input, expected) in cases) {
            val result = textoParaTalkBackExemploConversa(input)
            assertEquals(expected, result)
            assertFalse("não pode sobrar ponto em '$result'", result.contains('.'))
            assertFalse("não pode sobrar barra em '$result'", result.contains('/'))
        }
    }

    @Test
    fun `ExemploConversaDialog verbaliza dia e mes por extenso na contentDescription mantendo balao visual intacto`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        if (texts().any { it == "Mostrar tudo" }) {
            clicar("Mostrar tudo")
        }

        val abbrDateRegex = Regex("""\b(seg|ter|qua|qui|sex|sáb|dom)\.\s+\d{2}/\d{2}\b""")
        val sampleBubbles = exemploConversa(estilo = "", hoje = LocalDate.of(2026, 9, 16))
        assertTrue(
            "texto visual do balão deve manter abreviação com ponto e dd/MM; balões=$sampleBubbles",
            sampleBubbles.any { abbrDateRegex.containsMatchIn(it.texto) },
        )

        val descricoes = descriptions()
        assertTrue(descricoes.any { it == "Cliente: Oi, 10:00" })
        assertTrue(
            "balão do cliente não deve duplicar Text na árvore mesclada",
            nodeWithDescription("Cliente: Oi, 10:00").config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        val dateBubbleDesc = descricoes.firstOrNull { it.startsWith("Robô: ") && it.contains("Amanhã 17 de setembro") }
        assertTrue(
            "balão de escolha do dia deve verbalizar 'Amanhã 17 de setembro' e dia por extenso; descrições=$descricoes",
            dateBubbleDesc != null &&
                dateBubbleDesc.contains("sexta-feira, 18 de setembro") &&
                dateBubbleDesc.contains("sábado, 19 de setembro") &&
                !abbrDateRegex.containsMatchIn(dateBubbleDesc),
        )
    }

    @Test
    fun `SummaryDarkCard com appointmentsLoaded false expoe Carregando no contentDescription preservando travessao e Carregando`() {
        val openedDb = openInMemoryDb()
        var dataState by mutableStateOf(appDataBase(appointmentsLoaded = false, servicesLoaded = false))

        mostrar {
            HojeScreen(db = openedDb, data = dataState, host = hostIdle())
        }

        mostra("Carregando…")
        naoMostra("ATENDIMENTOS", "PREVISTO NO DIA", "—")
        textoSolto("ATENDIMENTOS")
        textoSolto("PREVISTO NO DIA")
        assertEquals(
            "os dois placeholders visuais '—' devem permanecer na árvore sem mesclar",
            2,
            allUnmergedNodes().count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "—"
            },
        )
        val initialDescs = descriptions()
        assertTrue(
            "ATENDIMENTOS em carregamento deve anunciar Carregando; descrições=$initialDescs",
            initialDescs.any { it == "ATENDIMENTOS, Carregando" },
        )
        assertTrue(
            "PREVISTO NO DIA em carregamento deve anunciar Carregando; descrições=$initialDescs",
            initialDescs.any { it == "PREVISTO NO DIA, Carregando" },
        )
        val appointmentsLoadingNode = nodeWithDescription("ATENDIMENTOS, Carregando")
        assertTrue(
            "bloco mesclado de ATENDIMENTOS em carregamento não deve duplicar Text; textos=${appointmentsLoadingNode.config.getOrNull(SemanticsProperties.Text)}",
            appointmentsLoadingNode.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        val revenueLoadingNode = nodeWithDescription("PREVISTO NO DIA, Carregando")
        assertTrue(
            "bloco mesclado de PREVISTO NO DIA em carregamento não deve duplicar Text; textos=${revenueLoadingNode.config.getOrNull(SemanticsProperties.Text)}",
            revenueLoadingNode.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "árvore mesclada não deve duplicar ATENDIMENTOS, PREVISTO NO DIA nem '—' durante carregamento",
            allNodes().none { node ->
                val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                "ATENDIMENTOS" in list || "PREVISTO NO DIA" in list || "—" in list
            },
        )

        dataState = dataState.copy(appointmentsLoaded = true, servicesLoaded = false)
        Snapshot.sendApplyNotifications()
        settle()

        mostra("ATENDIMENTOS")
        naoMostra("PREVISTO NO DIA", "—")
        val partialDescs = descriptions()
        assertFalse(partialDescs.any { it == "ATENDIMENTOS, Carregando" })
        assertTrue(
            "PREVISTO NO DIA deve continuar anunciando Carregando enquanto servicesLoaded=false; descrições=$partialDescs",
            partialDescs.any { it == "PREVISTO NO DIA, Carregando" },
        )
        assertTrue(
            "PREVISTO NO DIA em carregamento parcial não deve duplicar Text na árvore mesclada",
            nodeWithDescription("PREVISTO NO DIA, Carregando")
                .config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )

        dataState = dataState.copy(appointmentsLoaded = true, servicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()

        val loadedDescs = descriptions()
        assertFalse(loadedDescs.any { it == "ATENDIMENTOS, Carregando" })
        assertFalse(loadedDescs.any { it == "PREVISTO NO DIA, Carregando" })
        mostra("ATENDIMENTOS", "PREVISTO NO DIA")
        naoMostra("—", "Carregando…")
    }

    @Test
    fun `ConfirmarDesligarDialogo fecha automaticamente quando busy vira true`() {
        var busy by mutableStateOf(false)
        val estadosConfirmando = mutableListOf<Boolean>()

        mostrar {
            RoboGeralCard(
                estado = RoboGeralEstado.Ligado(atendendoAgora = 3),
                onLigar = {},
                onDesligar = {},
                onResolver = {},
                busy = busy,
                onConfirmando = { estadosConfirmando += it },
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }

        val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
        tocar(chave, "chave")
        mostra("Desligar o robô para todos?", "Desligar")
        assertTrue(estadosConfirmando.last())

        busy = true
        Snapshot.sendApplyNotifications()
        settle()

        naoMostra("Desligar o robô para todos?")
        assertFalse("onConfirmando deve voltar para false quando busy=true", estadosConfirmando.last())
    }

    @Test
    fun `ConfirmarDesligarDialogo fecha automaticamente quando estado muda para Desligado ou Conferindo`() {
        var estado by mutableStateOf<RoboGeralEstado>(RoboGeralEstado.Ligado(atendendoAgora = 2))

        mostrar {
            RoboGeralCard(
                estado = estado,
                onLigar = {},
                onDesligar = {},
                onResolver = {},
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }

        val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
        tocar(chave, "chave")
        mostra("Desligar o robô para todos?")

        estado = RoboGeralEstado.Desligado
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Desligar o robô para todos?")

        estado = RoboGeralEstado.FaltaPasso("Falta permissão.", resolver = null, podeDesligar = true)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Desligar o robô")
        mostra("Desligar o robô para todos?")

        estado = RoboGeralEstado.Conferindo
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Desligar o robô para todos?")
    }

    @Test
    fun `ConfirmarDesligarDialogo fecha automaticamente quando FaltaPasso perde podeDesligar`() {
        var estado by mutableStateOf<RoboGeralEstado>(
            RoboGeralEstado.FaltaPasso("Falta ativar este aparelho.", resolver = null, podeDesligar = true),
        )

        mostrar {
            RoboGeralCard(
                estado = estado,
                onLigar = {},
                onDesligar = {},
                onResolver = {},
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }

        clicar("Desligar o robô")
        mostra("Desligar o robô para todos?")

        estado = RoboGeralEstado.FaltaPasso("Falta ativar este aparelho.", resolver = null, podeDesligar = false)
        Snapshot.sendApplyNotifications()
        settle()

        naoMostra("Desligar o robô para todos?")
    }

    @Test
    fun `ConfirmarDesligarDialogo mantem dialogo fechado e ignora toque quando busy ja comeca true`() {
        var desligou = 0

        mostrar {
            RoboGeralCard(
                estado = RoboGeralEstado.Ligado(atendendoAgora = 2),
                onLigar = {},
                onDesligar = { desligou++ },
                onResolver = {},
                busy = true,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }

        val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
        assertFalse(chave.isEnabled())
        naoMostra("Desligar o robô para todos?")
        assertEquals(0, desligou)
    }

    @Test
    fun `ExemploConversaDialog aguarda LocalStoreZoneLoaded exibindo Carregando antes de renderizar datas`() {
        val instant = Instant.parse("2031-02-04T03:30:00Z")
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")
        var storeZoneLoaded by mutableStateOf(false)
        var currentZone by mutableStateOf(saoPaulo)

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                ExemploConversaDialog(
                    initialStylePresetId = "",
                    busy = false,
                    onUseStyle = {},
                    onDismiss = {},
                    zone = currentZone,
                    hoje = instant.atZone(currentZone).toLocalDate(),
                )
            }
        }

        // Avança além de 2x o delay de revelação (400 ms) enquanto o fuso salvo ainda não chegou.
        repeat(3) { settle() }
        mostra("Exemplo de conversa", "Carregando…")
        naoMostra("Mostrar tudo")
        val loadingNode = nodeWithText("Carregando…")
        assertEquals(LiveRegionMode.Polite, loadingNode.config.getOrNull(SemanticsProperties.LiveRegion))
        val loadingTexts = texts().joinToString("\n")
        assertTrue(
            "não deve renderizar balões enquanto fuso não carregou; descrições=${descriptions()}",
            descriptions().none { it.startsWith("Cliente: ") || it.startsWith("Robô: ") },
        )
        assertFalse("não deve exibir datas de fallback 05/02; textos=$loadingTexts", loadingTexts.contains("05/02"))
        assertFalse("não deve exibir datas de fallback 06/02; textos=$loadingTexts", loadingTexts.contains("06/02"))
        assertFalse("não deve exibir datas 04/02 antes de carregar; textos=$loadingTexts", loadingTexts.contains("04/02"))

        storeZoneLoaded = true
        currentZone = rioBranco
        Snapshot.sendApplyNotifications()
        settle()

        naoMostra("Carregando…")
        assertTrue("revelação deveria iniciar do começo após carregar o fuso", texts().any { it == "Mostrar tudo" })
        clicar("Mostrar tudo")

        val loadedDescriptions = descriptions().joinToString("\n")
        assertTrue("esperava Amanhã 4 de fevereiro em Rio Branco; descrições=$loadedDescriptions", loadedDescriptions.contains("Amanhã 4 de fevereiro"))
        assertTrue("esperava 04/02/2031 em Rio Branco; descrições=$loadedDescriptions", loadedDescriptions.contains("04/02/2031"))
        assertTrue("esperava 5 de fevereiro em Rio Branco; descrições=$loadedDescriptions", loadedDescriptions.contains("5 de fevereiro"))
        assertTrue("esperava 6 de fevereiro em Rio Branco; descrições=$loadedDescriptions", loadedDescriptions.contains("6 de fevereiro"))
        assertFalse("não deve exibir Amanhã 5 de fevereiro do fallback São Paulo; descrições=$loadedDescriptions", loadedDescriptions.contains("Amanhã 5 de fevereiro"))
        assertFalse("não deve exibir 05/02/2031 do fallback São Paulo; descrições=$loadedDescriptions", loadedDescriptions.contains("05/02/2031"))
        assertFalse("não deve exibir 7 de fevereiro do fallback São Paulo; descrições=$loadedDescriptions", loadedDescriptions.contains("7 de fevereiro"))
    }
}
