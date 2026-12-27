package com.barberflow.app.ui

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.RobotSwitchState
import com.barberflow.app.instalacao.RobotToggleRow
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class A11yAndInstalacao0589Test : ClientesHarness() {
    private val moduleDir: File = listOf(File("."), File("android-app"))
        .first { File(it, "src/main/AndroidManifest.xml").isFile }
    private var openedDb: AppDatabase? = null

    @After
    fun fecharBanco() {
        fechaHarness()
        openedDb?.close()
        openedDb = null
    }

    private fun abrirBanco(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            openedDb = it
        }
    }

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) + 0.7152 * linearize(color.green) + 0.0722 * linearize(color.blue)

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = luminance(a)
        val l2 = luminance(b)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    private fun awaitNode(description: String, find: () -> SemanticsNode?): SemanticsNode {
        var found = find()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error("esperava '$description'; textos=${texts()} descricoes=${descriptions()}")
    }

    private fun isDescendantOf(candidate: SemanticsNode, ancestor: SemanticsNode): Boolean =
        ancestor.walk().any { it.id == candidate.id }

    @Test
    fun `wcag contrast ratios meet 3 to 1 for WaitingBorder outline and switch thumb pairs`() {
        val waitingOnWhite = contrastRatio(BarberColors.WaitingBorder, Color.White)
        val waitingOnCard = contrastRatio(BarberColors.WaitingBorder, BarberColors.WaitingCard)
        val outlineOnSurface = contrastRatio(BarberColorScheme.outline, BarberColorScheme.surface)
        val outlineOnBackground = contrastRatio(BarberColorScheme.outline, BarberColorScheme.background)
        val outlineOnSurfaceVariant = contrastRatio(BarberColorScheme.outline, BarberColorScheme.surfaceVariant)
        val offThumbOnTrack = contrastRatio(BarberColorScheme.onSurfaceVariant, BarberColorScheme.surface)

        assertTrue("WaitingBorder sobre branco deve ser >= 3:1; veio $waitingOnWhite", waitingOnWhite >= 3.0)
        assertTrue("WaitingBorder sobre WaitingCard deve ser >= 3:1; veio $waitingOnCard", waitingOnCard >= 3.0)
        assertTrue("outline sobre surface deve ser >= 3:1; veio $outlineOnSurface", outlineOnSurface >= 3.0)
        assertTrue("outline sobre background deve ser >= 3:1; veio $outlineOnBackground", outlineOnBackground >= 3.0)
        assertTrue(
            "outline sobre surfaceVariant (RoboGeralCard disabled thumb) deve ser >= 3:1; veio $outlineOnSurfaceVariant",
            outlineOnSurfaceVariant >= 3.0,
        )
        assertTrue(
            "onSurfaceVariant sobre surface (RobotToggleRow off thumb) deve ser >= 3:1; veio $offThumbOnTrack",
            offThumbOnTrack >= 3.0,
        )

        // Controle: os pares antigos realmente ficavam abaixo de 3:1.
        assertTrue(
            "controle outlineVariant sobre surface deve ser < 3:1",
            contrastRatio(BarberColorScheme.outlineVariant, BarberColorScheme.surface) < 3.0,
        )
        assertTrue(
            "controle DarkCardLabel sobre surfaceVariant deve ser < 3:1",
            contrastRatio(BarberColors.DarkCardLabel, BarberColorScheme.surfaceVariant) < 3.0,
        )
    }

    @Test
    fun `RobotToggleRow with switchEnabled and fixDestination separates onFix from Role Switch`() {
        val subtitle = "Desligado · serviço desconectado · toque para ver o passo a passo"
        val toggles = mutableListOf<Boolean>()
        val fixed = mutableListOf<Destination>()
        mostrar {
            RobotToggleRow(
                state = RobotSwitchState(
                    checked = false,
                    switchEnabled = true,
                    canForcePause = false,
                    subtitle = subtitle,
                    fixDestination = Destination.RoboGuia,
                ),
                busy = false,
                onToggle = { toggles += it },
                onFix = { fixed += it },
                onForcePause = {},
            )
        }

        val switchNode = allNodes().single { it.config.contains(SemanticsProperties.ToggleableState) }
        val fixNode = allNodes().single { node ->
            node.role() == Role.Button &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == subtitle }
        }
        assertEquals(Role.Switch, switchNode.role())
        assertTrue("switch deveria estar habilitado", switchNode.isEnabled())
        assertTrue("ação de correção deveria estar habilitada", fixNode.isEnabled())
        assertTrue("botão de correção precisa de altura >= 48dp; veio ${fixNode.heightDp()}", fixNode.heightDp() >= 48f)
        assertFalse("onFix não pode ser descendente de toggleable", isDescendantOf(fixNode, switchNode))
        assertFalse("switch não pode ser descendente de onFix", isDescendantOf(switchNode, fixNode))

        tocar(fixNode, "onFix")
        assertEquals(listOf<Destination>(Destination.RoboGuia), fixed)
        assertTrue("tocar em onFix não pode acionar onToggle", toggles.isEmpty())

        tocar(switchNode, "switch")
        assertEquals(listOf(true), toggles)
        assertEquals(1, fixed.size)
    }

    @Test
    fun `RobotToggleRow when lockedWithFix keeps onFix outside Role Switch and switch disabled`() {
        val subtitle = "Serviço desconectado · toque para ver o passo a passo"
        val toggles = mutableListOf<Boolean>()
        val fixed = mutableListOf<Destination>()
        mostrar {
            RobotToggleRow(
                state = RobotSwitchState(
                    checked = false,
                    switchEnabled = false,
                    canForcePause = true,
                    subtitle = subtitle,
                    fixDestination = Destination.RoboGuia,
                ),
                busy = false,
                onToggle = { toggles += it },
                onFix = { fixed += it },
                onForcePause = {},
            )
        }

        val switchNode = allNodes().single { it.config.contains(SemanticsProperties.ToggleableState) }
        val fixNode = allNodes().single { node ->
            node.role() == Role.Button &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == subtitle }
        }
        assertEquals(Role.Switch, switchNode.role())
        assertFalse("switch travado deve estar desabilitado", switchNode.isEnabled())
        assertTrue("ação de correção deve seguir habilitada", fixNode.isEnabled())
        assertTrue("botão de correção precisa de altura >= 48dp; veio ${fixNode.heightDp()}", fixNode.heightDp() >= 48f)
        assertFalse("onFix não pode ser descendente de toggleable", isDescendantOf(fixNode, switchNode))
        assertFalse("switch não pode ser descendente de onFix", isDescendantOf(switchNode, fixNode))

        tocar(fixNode, "onFix")
        assertEquals(listOf<Destination>(Destination.RoboGuia), fixed)
        assertTrue(toggles.isEmpty())
    }

    @Test
    fun `RobotToggleRow with busy true disables switch onFix and force pause`() {
        val subtitle = "Desligado · serviço desconectado · toque para ver o passo a passo"
        mostrar {
            RobotToggleRow(
                state = RobotSwitchState(
                    checked = false,
                    switchEnabled = true,
                    canForcePause = true,
                    subtitle = subtitle,
                    fixDestination = Destination.RoboGuia,
                ),
                busy = true,
                onToggle = {},
                onFix = {},
                onForcePause = {},
            )
        }

        val switchNode = allNodes().single { it.config.contains(SemanticsProperties.ToggleableState) }
        val fixNode = allNodes().single { node ->
            node.role() == Role.Button &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == subtitle }
        }
        val forcePauseNode = nodeWithText("Pausar robô agora")
        assertFalse("switch deve ficar desabilitado com busy=true", switchNode.isEnabled())
        assertFalse("onFix deve ficar desabilitado com busy=true", fixNode.isEnabled())
        assertFalse("Pausar robô agora deve ficar desabilitado com busy=true", forcePauseNode.isEnabled())
    }

    @Test(timeout = 30_000)
    fun `InstalacaoScreen with busy true disables primary buttons rows and switch`() {
        val db = abrirBanco()
        mostrar {
            InstalacaoScreen(
                db = db,
                data = fakeAppData(),
                host = ScreenHost(
                    busy = true,
                    execute = { error("não deve executar com busy=true") },
                    navigate = { error("não deve navegar com busy=true: $it") },
                    onOpenAppointment = {},
                ),
                onBack = { error("não deve voltar com busy=true") },
                onOpen = { error("não deve abrir item com busy=true: $it") },
            )
        }

        awaitNode("Configurar tudo ou Continuar configuração") {
            allNodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text.startsWith("Configurar tudo") || it.text.startsWith("Continuar configuração")
                }
            }
        }
        awaitNode("Ative este aparelho para o robô poder responder.") {
            nodeWithTextOrNull("Ative este aparelho para o robô poder responder.")
        }

        val switchNode = allNodes().single { it.config.contains(SemanticsProperties.ToggleableState) }
        assertFalse("switch da Instalação deve estar desabilitado com busy=true", switchNode.isEnabled())
        assertFalse("Voltar deve estar desabilitado com busy=true", nodeWithDescription("Voltar").isEnabled())
        assertFalse("Ajuda deve estar desabilitado com busy=true", nodeWithText("Ajuda").isEnabled())
        assertFalse(
            "botão primário de etapas deve estar desabilitado com busy=true",
            allNodes().single { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text.startsWith("Configurar tudo") || it.text.startsWith("Continuar configuração")
                }
            }.isEnabled(),
        )
        assertFalse(
            "cartão resumo deve estar desabilitado com busy=true",
            nodeWithText("Ative este aparelho para o robô poder responder.").isEnabled(),
        )
        assertFalse(
            "linha Ativar o aparelho do checklist deve estar desabilitada com busy=true",
            nodeWithText("Ativar o aparelho").isEnabled(),
        )
        for (item in listOf(
            InstallItem.MENSAGENS,
            InstallItem.HISTORICO,
            InstallItem.FUNCIONAMENTO,
            InstallItem.COPIA,
            InstallItem.ATUALIZACOES,
        )) {
            assertFalse(
                "linha ${item.label} deve estar desabilitada com busy=true",
                nodeWithText(item.label).isEnabled(),
            )
        }
        assertFalse(
            "cartão Abrir Clientes deve estar desabilitado com busy=true",
            nodeWithText("Abrir Clientes").isEnabled(),
        )
        assertFalse(
            "Política de privacidade deve estar desabilitada com busy=true",
            nodeWithText("Política de privacidade").isEnabled(),
        )

        val interactive = allNodes().filter {
            it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsProperties.ToggleableState)
        }
        assertTrue("esperava ao menos 10 controles na Instalação; veio ${interactive.size}", interactive.size >= 10)
        assertTrue(
            "todos os controles da Instalação devem estar desabilitados com busy=true; habilitados=${
                interactive.filter { it.isEnabled() }.map {
                    it.config.getOrNull(SemanticsProperties.Text) to it.config.getOrNull(SemanticsProperties.ContentDescription)
                }
            }",
            interactive.none { it.isEnabled() },
        )
    }

    @Test
    fun `InstalacaoScreen guards toggleRobot with applicationContext and finishDespiteRotation`() {
        val src = File(moduleDir, "src/main/java/com/barberflow/app/screens/InstalacaoScreen.kt")
            .readText().replace("\r\n", "\n")
        val toggleBlock = src.substringAfter("val toggleRobot").substringBefore("Column(Modifier.fillMaxSize())")
        assertTrue("toggleRobot deve usar applicationContext", toggleBlock.contains("context.applicationContext ?: context"))
        assertTrue("toggleRobot deve envolver ligar/desligar em finishDespiteRotation", toggleBlock.contains("finishDespiteRotation {"))
        assertTrue("toggleRobot deve chamar ligarRobo(appContext)", toggleBlock.contains("ligarRobo(appContext)"))
        assertTrue("toggleRobot deve chamar desligarRobo(appContext)", toggleBlock.contains("desligarRobo(appContext)"))
    }

    @Test(timeout = 30_000)
    fun `OnboardingPanel robot link and compact cards do not duplicate labels in merged semantics`() {
        val db = abrirBanco()
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
        }
        mostrar {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OnboardingPanel(
                    db = db,
                    onNavigate = {},
                    onOpenBarbearia = {},
                    onFinish = {},
                )
            }
        }

        awaitNode("1 de 5 pronto") { nodeWithTextOrNull("1 de 5 pronto") }
        awaitNode("Cadastrar equipe") { nodeWithTextOrNull("Cadastrar equipe") }

        val robotLink = awaitNode("Ver como o robô responde") {
            allNodes().firstOrNull { node ->
                node.role() == Role.Button &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Ver como o robô responde")
            }
        }
        assertNotNull(robotLink)
        assertTrue(
            "botão 'Ver como o robô responde' não deve duplicar texto na semântica mesclada; textos=${
                robotLink.config.getOrNull(SemanticsProperties.Text)
            }",
            robotLink.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(robotLink.children.isEmpty())

        for (desc in listOf("Serviços, feito", "Ativar o aparelho, pendente")) {
            val card = allNodes().firstOrNull { node ->
                node.role() == Role.Button &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(desc)
            }
            assertNotNull("esperava cartão compacto '$desc'", card)
            assertTrue(
                "cartão '$desc' não deve duplicar texto na semântica mesclada; textos=${
                    card!!.config.getOrNull(SemanticsProperties.Text)
                }",
                card.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue("cartão '$desc' deve mesclar descendentes", card.children.isEmpty())
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h900dp-xhdpi")
    @Test(timeout = 30_000)
    fun `OnboardingPanel error row at 2x font scale on 320dp stacks retry button with 48dp touch and polite liveRegion`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = abrirBanco()
        val shouldFail = AtomicBoolean(true)
        val failingContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver {
                if (shouldFail.get()) throw SecurityException("falha simulada")
                return super.getContentResolver()
            }
        }
        mostrar(fontScale = 2.0f) {
            CompositionLocalProvider(LocalContext provides failingContext) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
                    OnboardingPanel(
                        db = db,
                        onNavigate = {},
                        onOpenBarbearia = {},
                        onFinish = {},
                    )
                }
            }
        }

        val expectedError = "Não foi possível verificar a ativação e o estado do robô."
        val errorNode = awaitNode(expectedError) { nodeWithTextOrNull(expectedError) }
        val retryButton = awaitNode("Tentar de novo") {
            allNodes().firstOrNull { node ->
                node.role() == Role.Button &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Tentar de novo" }
            }
        }
        assertEquals(
            LiveRegionMode.Polite,
            errorNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertTrue(
            "Tentar de novo precisa de altura >= 48dp; veio ${retryButton.heightDp()}",
            retryButton.heightDp() >= 48f,
        )
        assertTrue(
            "Tentar de novo não pode vazar à esquerda com recuoEmbaixo negativo; bounds=${retryButton.boundsInRoot}",
            retryButton.boundsInRoot.left >= 0f,
        )
        assertTrue(
            "em 320dp com fonte 2x, Tentar de novo deve descer abaixo do erro: erro=${errorNode.boundsInRoot} botao=${retryButton.boundsInRoot}",
            retryButton.boundsInRoot.top >= errorNode.boundsInRoot.bottom - 1f,
        )
        confereInteiro(textoSolto(expectedError), "erro OnboardingPanel 320dp 2.0x")
        confereInteiro(textoSolto("Tentar de novo"), "botão Tentar de novo OnboardingPanel 320dp 2.0x")
    }
}
