package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.historyNowEpochMs
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.instalacao.BateriaScreen
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.KEY_PASSO2_FEITO
import com.barberflow.app.instalacao.KEY_PASSO3_FEITO
import com.barberflow.app.instalacao.PREFS_BATERIA
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

private const val FINAL_BUTTON_LABEL = "Voltar para a Instalação"
private const val TEST_BANNER_TEXT = "Aviso de teste 05114"
private const val TEST_BANNER_TAG = "feedback-banner-05114"

/**
 * Regressões de UI do lote 0.5.114 (#2, #3, #5, #6 de 99736f2b):
 * - #2 BateriaScreen e RoboGuiaScreen publicam a altura do rodapé final (descontando 8.dp) em LocalFeedbackBottomReserve
 *   e zeram ao ocultar o rodapé ou desmontar.
 * - #3 FeedbackBanner expõe onClickLabel = "Fechar aviso", preserva Role.Button, liveRegion e chama onDismiss uma vez.
 * - #5 AppShell desconta insets horizontais (displayCutout + navigationBars) no tamanho do rótulo da NavigationBar.
 * - #6 OperationsHistoryPanel (CollapsibleHistoryCard) exibe "dd/MM/yyyy HH:mm" inteiro em 320dp @ 2,0x sem cortar HH:mm.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ShellBannerUi05114Test : ClientesHarness() {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val openedDbs = mutableListOf<AppDatabase>()
    private val keysDirs = mutableListOf<File>()

    @After
    fun limpaEstado05114() {
        historyNowEpochMs = System::currentTimeMillis
        fechaHarness()
        openedDbs.forEach { runCatching { it.close() } }
        openedDbs.clear()
        keysDirs.forEach { it.deleteRecursively() }
        keysDirs.clear()
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            operationalEnabled = false
            setListenerConnected(false)
            paused = true
        }
        context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSystemService(PowerManager::class.java)?.let {
            shadowOf(it).setIgnoringBatteryOptimizations(context.packageName, false)
        }
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { openedDbs += it }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun aplicarInsetsHorizontais(
        cutoutEsquerdaDp: Int = 0,
        cutoutDireitaDp: Int = 0,
        navEsquerdaDp: Int = 0,
        navDireitaDp: Int = 0,
    ) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        settle()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(
                WindowInsetsCompat.Type.displayCutout(),
                Insets.of((cutoutEsquerdaDp * density).toInt(), 0, (cutoutDireitaDp * density).toInt(), 0),
            )
            .setInsets(
                WindowInsetsCompat.Type.navigationBars(),
                Insets.of((navEsquerdaDp * density).toInt(), 0, (navDireitaDp * density).toInt(), 0),
            )
            .build()
        activity.window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        repeat(2) { settle() }
    }

    private fun prepareReadyRobot() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val dir = File(context.cacheDir, "test-keys-05114-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += dir
        val keys = TestKeys(dir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationRuntime.newController(context, keys.verifier)
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.issuer().issue(deviceId)))
        }
        ActivationRuntime.setForTest(controller)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply {
                    packageName = WHATSAPP_BUSINESS_PACKAGE
                    enabled = true
                }
            },
        )
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = false
        }
    }

    private fun assertBannerAboveFinalFooter(reserveDp: Float, screenName: String) {
        assertTrue("$screenName: reserva precisa ser > 0.dp; veio ${reserveDp}dp", reserveDp > 0f)
        val buttonNode = clickableWithText(FINAL_BUTTON_LABEL)
        val bannerNode = clickableWithText(TEST_BANNER_TEXT)
        assertTrue(
            "$screenName: banner (${bannerNode.boundsInRoot}) não pode cobrir o botão final (${buttonNode.boundsInRoot})",
            bannerNode.boundsInRoot.bottom <= buttonNode.boundsInRoot.top + 0.5f,
        )
        // Box do rodapé tem padding top = 12.dp e o banner mantém folga de 8.dp acima do topo da Box (20.dp do botão).
        val gapAboveButtonDp = (buttonNode.boundsInRoot.top - bannerNode.boundsInRoot.bottom) / density
        assertTrue(
            "$screenName: folga acima do botão final deveria ficar perto de 20dp (12dp Box + 8dp banner); veio ${gapAboveButtonDp}dp",
            abs(gapAboveButtonDp - 20f) <= 2f,
        )
    }

    @Test(timeout = 30_000)
    fun `BateriaScreen publishes bottom footer reserve, clears when hidden and resets onDispose`() {
        context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PASSO2_FEITO, true)
            .putBoolean(KEY_PASSO3_FEITO, true)
            .commit()
        val powerManager = context.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)

        val reserve = mutableStateOf(0.dp)
        val showScreen = mutableStateOf(true)
        val etapas = mutableStateOf<List<EtapaInstalacao>?>(emptyList())

        mostrar {
            Box(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalFeedbackBottomReserve provides reserve) {
                    if (showScreen.value) {
                        BateriaScreen(
                            onBack = {},
                            etapasPendentes = etapas.value,
                        )
                    }
                }
                FeedbackBanner(
                    message = TEST_BANNER_TEXT,
                    kind = FeedbackKind.WARNING,
                    onDismiss = {},
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .imePadding()
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp + reserve.value),
                )
            }
        }
        repeat(2) { settle() }
        assertBannerAboveFinalFooter(reserve.value.value, "BateriaScreen")

        // Sem etapasPendentes o rodapé sai e a reserva volta a 0.dp.
        etapas.value = null
        repeat(2) { settle() }
        assertEquals("BateriaScreen sem rodapé precisa publicar 0.dp", 0.dp, reserve.value)

        // Volta o rodapé, confirma reserva > 0.dp e desmonta (onDispose -> 0.dp).
        etapas.value = emptyList()
        repeat(2) { settle() }
        assertTrue("BateriaScreen com rodapé restaurado precisa voltar a > 0.dp", reserve.value > 0.dp)

        showScreen.value = false
        repeat(2) { settle() }
        assertEquals("BateriaScreen deve zerar reserva no onDispose", 0.dp, reserve.value)
    }

    @Test(timeout = 30_000)
    fun `RoboGuiaScreen publishes bottom footer reserve, clears when hidden and resets onDispose`() {
        prepareReadyRobot()
        val roboDb = openInMemoryDb()
        val reserve = mutableStateOf(0.dp)
        val showScreen = mutableStateOf(true)
        val etapas = mutableStateOf<List<EtapaInstalacao>?>(emptyList())

        mostrar {
            Box(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalFeedbackBottomReserve provides reserve) {
                    if (showScreen.value) {
                        RoboGuiaScreen(
                            onBack = {},
                            etapasPendentes = etapas.value,
                            db = roboDb,
                        )
                    }
                }
                FeedbackBanner(
                    message = TEST_BANNER_TEXT,
                    kind = FeedbackKind.WARNING,
                    onDismiss = {},
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .imePadding()
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp + reserve.value),
                )
            }
        }

        awaitCondition("RoboGuiaScreen pronto não publicou reserva > 0.dp; atual=${reserve.value}") {
            reserve.value > 0.dp && nodeWithTextOrNull(FINAL_BUTTON_LABEL) != null
        }
        repeat(2) { settle() }
        assertBannerAboveFinalFooter(reserve.value.value, "RoboGuiaScreen")

        // Sem etapasPendentes o rodapé sai e a reserva volta a 0.dp.
        etapas.value = null
        repeat(2) { settle() }
        assertEquals("RoboGuiaScreen sem rodapé precisa publicar 0.dp", 0.dp, reserve.value)

        // Volta o rodapé, confirma reserva > 0.dp e desmonta (onDispose -> 0.dp).
        etapas.value = emptyList()
        repeat(2) { settle() }
        awaitCondition("RoboGuiaScreen com rodapé restaurado não voltou a > 0.dp") {
            reserve.value > 0.dp
        }

        showScreen.value = false
        repeat(2) { settle() }
        assertEquals("RoboGuiaScreen deve zerar reserva no onDispose", 0.dp, reserve.value)
    }

    @Test
    fun `FeedbackBanner exposes Fechar aviso click label, preserves liveRegion and dismisses once`() {
        for (kind in FeedbackKind.entries) {
            var dismissals = 0
            mostrar {
                FeedbackBanner(
                    message = TEST_BANNER_TEXT,
                    kind = kind,
                    onDismiss = { dismissals++ },
                    modifier = Modifier.semantics { testTag = TEST_BANNER_TAG },
                )
            }
            val banner = allNodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag) == TEST_BANNER_TAG
            } ?: error("FeedbackBanner ($kind) com testTag '$TEST_BANNER_TAG' não encontrado")
            val expectedRegion = if (kind == FeedbackKind.ERROR) LiveRegionMode.Assertive else LiveRegionMode.Polite
            assertTrue("FeedbackBanner $kind precisa de altura >= 48dp; veio ${banner.heightDp()}dp", banner.heightDp() >= 47.5f)
            assertEquals("FeedbackBanner $kind deve preservar Role.Button", Role.Button, banner.role())
            assertEquals(
                "FeedbackBanner $kind deve preservar liveRegion=$expectedRegion",
                expectedRegion,
                banner.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            val onClick = requireNotNull(banner.config.getOrNull(SemanticsActions.OnClick)) {
                "FeedbackBanner $kind deve expor SemanticsActions.OnClick"
            }
            assertEquals("Fechar aviso", onClick.label)
            assertTrue(
                "FeedbackBanner $kind não deve expor contentDescription redundante (ícone Close decorativo)",
                descriptions().isEmpty(),
            )
            assertEquals(
                "FeedbackBanner $kind deve expor exatamente 1 nó clicável",
                1,
                allNodes().count { it.config.contains(SemanticsActions.OnClick) },
            )
            assertTrue("ação Fechar aviso precisa ser aceita", onClick.action?.invoke() == true)
            settle()
            assertEquals("FeedbackBanner $kind deve chamar onDismiss exatamente 1x", 1, dismissals)
            fechaHarness()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `AppShell subtracts horizontal cutout and navigation insets so Clientes fits at 320dp 2x`() {
        mostrar(fontScale = 2.0f) {
            AppShell(
                state = AppNavigationState(destination = Destination.Tab(MainTab.CLIENTES)),
                onStateChange = {},
            ) {
                Box(Modifier.fillMaxSize())
            }
        }
        val sizeSemInsets = layoutMedido(textoSolto(MainTab.CLIENTES.label)).layoutInput.style.fontSize.value
        val rootBounds = roots().first().boundsInRoot

        fun assertTabsFitInSafeBounds(leftInsetDp: Int, rightInsetDp: Int, caso: String): Float {
            val leftPx = leftInsetDp * density
            val rightPx = rightInsetDp * density
            val tamanhos = MainTab.entries.map { tab ->
                val clickable = clickableWithText(tab.label)
                val b = clickable.boundsInRoot
                assertTrue("$caso: '${tab.label}' invadiu margem esquerda ($b; livre >= $leftPx)", b.left >= leftPx - 0.5f)
                assertTrue(
                    "$caso: '${tab.label}' invadiu margem direita ($b; livre <= ${rootBounds.right - rightPx})",
                    b.right <= rootBounds.right - rightPx + 0.5f,
                )
                val textNode = textoSolto(tab.label)
                val layout = layoutMedido(textNode)
                assertEquals("$caso: '${tab.label}' deve caber em 1 linha", 1, layout.lineCount)
                assertFalse("$caso: '${tab.label}' não pode ter reticências", layout.isLineEllipsized(0))
                assertEquals("$caso: '${tab.label}' inteiro na linha 0", tab.label.length, layout.getLineEnd(0))
                assertFalse("$caso: '${tab.label}' não pode transbordar altura", layout.didOverflowHeight)
                val maiorLinha = layout.getLineRight(0) - layout.getLineLeft(0)
                val larguraCaixa = minOf(layout.size.width, textNode.size.width)
                assertTrue(
                    "$caso: '${tab.label}' estourou largura (maiorLinha=$maiorLinha, caixa=$larguraCaixa)",
                    maiorLinha <= larguraCaixa + 1f,
                )
                layout.layoutInput.style.fontSize.value
            }
            assertEquals("$caso: todas as abas devem usar o mesmo fontSize ($tamanhos)", 1, tamanhos.toSet().size)
            return tamanhos.first()
        }

        // Recorte à esquerda (40dp) e barra de 3 botões à direita (48dp).
        aplicarInsetsHorizontais(cutoutEsquerdaDp = 40, navDireitaDp = 48)
        val sizeComInsets = assertTabsFitInSafeBounds(leftInsetDp = 40, rightInsetDp = 48, caso = "cutout 40 + nav 48")
        assertTrue(
            "tamanhoRotulo precisa reduzir com insets horizontais (antes=$sizeSemInsets, comInsets=$sizeComInsets)",
            sizeComInsets < sizeSemInsets,
        )

        // Lados invertidos: barra à esquerda (48dp) e recorte à direita (40dp).
        aplicarInsetsHorizontais(navEsquerdaDp = 48, cutoutDireitaDp = 40)
        assertTabsFitInSafeBounds(leftInsetDp = 48, rightInsetDp = 40, caso = "nav 48 + cutout 40")
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `OperationsHistoryPanel renders full date and time without clipping at 320dp 2x`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        historyNowEpochMs = {
            LocalDateTime.of(2026, 12, 26, 11, 0).atZone(zone).toInstant().toEpochMilli()
        }
        // Garante "dd/MM/yyyy HH:mm" (16 caracteres) com relógio fixo em 2026 e evento em 2025.
        val eventYear = 2025
        val occurredAt = LocalDateTime.of(eventYear, 8, 28, 20, 48).atZone(zone).toInstant().toEpochMilli()
        val expectedDateLabel = "28/08/$eventYear 20:48"

        val openedDb = openInMemoryDb()
        val flows = HistoryDataFlows(
            appointments = { MutableStateFlow(emptyList<AppointmentEntity>()) },
            displayReminders = { MutableStateFlow(emptyList<ReminderEntity>()) },
            auditEvents = {
                MutableStateFlow(
                    listOf(
                        AuditEventEntity(
                            id = "ev-05114",
                            kind = "BOOKED",
                            appointmentId = null,
                            occurredAt = occurredAt,
                            clientId = null,
                        ),
                    ),
                )
            },
            clients = { MutableStateFlow(emptyList<ClientEntity>()) },
            settings = { MutableStateFlow<BotSettingsEntity?>(null) },
        )

        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                OperationsHistoryPanel(db = openedDb, dataFlows = flows)
            }
        }
        awaitCondition("cartão Histórico não carregou; textos=${texts()}") {
            texts().contains("Histórico") && texts().contains("1 registro · toque para ver")
        }

        clicar("Histórico")
        awaitCondition("data '$expectedDateLabel' não apareceu após expandir Histórico; textos=${texts()}") {
            texts().contains(expectedDateLabel)
        }

        val dateNode = textoSolto(expectedDateLabel)
        val layout = layoutMedido(dateNode)
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val larguraCaixa = minOf(layout.size.width, dateNode.size.width)
        assertTrue("data precisa ter ao menos 1 linha medida", layout.lineCount > 0)
        // didOverflowWidth é falso positivo em Text(String) no Compose 1.7.6 (vide BotoesInteirosTest:336).
        assertTrue(
            "data '$expectedDateLabel' estourou largura (maiorLinha=$maiorLinha, caixa=$larguraCaixa)",
            maiorLinha <= larguraCaixa + 1f,
        )
        assertFalse(
            "data '$expectedDateLabel' estourou altura (linhas=${layout.lineCount}, caixa=${layout.size})",
            layout.didOverflowHeight,
        )
        assertTrue(
            "data '$expectedDateLabel' não pode ter reticências",
            linhas.none { layout.isLineEllipsized(it) },
        )
        assertEquals(
            "data '$expectedDateLabel' precisa renderizar todos os caracteres (incl. HH:mm)",
            expectedDateLabel.length,
            layout.getLineEnd(layout.lineCount - 1),
        )
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            if (fim in 1 until expectedDateLabel.length) {
                val antes = expectedDateLabel[fim - 1]
                val depois = expectedDateLabel[fim]
                val partiuToken = (antes.isLetterOrDigit() && depois.isLetterOrDigit()) ||
                    antes == ':' || depois == ':' || antes == '/' || depois == '/'
                assertFalse(
                    "data '$expectedDateLabel' partiu data ou hora na posição $fim",
                    partiuToken,
                )
            }
        }
    }
}
