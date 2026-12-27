package com.barberflow.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.robotSdkIntProvider
import com.barberflow.app.screens.InstalacaoScreen
import com.barberflow.app.screens.PRIVACY_POLICY_URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.time.Duration

/**
 * Polimento de acessibilidade do passo 5 no Onboarding (Android < 9) e guarda de duplo-toque
 * em Política de privacidade na tela Instalação (0.5.100).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class OnboardingInstalacaoPolish05100Test : ClientesSheetHarness() {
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

    private fun assertRobotStepTalkBack(
        sdkInt: Int,
        expectedSuffix: String,
        expectClickable: Boolean,
    ) {
        db.openHelper.writableDatabase
        val previousSdk = robotSdkIntProvider
        try {
            robotSdkIntProvider = { sdkInt }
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

            awaitNode("0 de 5 prontos") { nodeWithTextOrNull("0 de 5 prontos") }
            val expectedDescription = "Ligar o robô no WhatsApp, $expectedSuffix"
            val step5Card = awaitNode(expectedDescription) {
                nodeWithDescriptionOrNull(expectedDescription)
            }

            assertEquals(expectClickable, step5Card.config.contains(SemanticsActions.OnClick))
            if (expectClickable) {
                assertEquals(Role.Button, step5Card.role())
            } else {
                assertNull("passo 5 indisponível não deve ter Role.Button", step5Card.role())
                assertTrue(
                    "passo 5 não pode ser anunciado como pendente em Android $sdkInt",
                    descriptions().none { it == "Ligar o robô no WhatsApp, pendente" },
                )
            }
            assertTrue(
                "cartão compacto não deve duplicar texto na semântica mesclada",
                step5Card.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            assertTrue("cartão compacto deve mesclar descendentes", step5Card.children.isEmpty())
        } finally {
            robotSdkIntProvider = previousSdk
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `onboarding announces robot step as indisponivel in TalkBack on Android 8 when earlier steps are incomplete`() {
        assertRobotStepTalkBack(
            sdkInt = 26,
            expectedSuffix = "indisponível",
            expectClickable = false,
        )
    }

    @Test(timeout = 30_000)
    fun `onboarding announces robot step as indisponivel in TalkBack on Android 8_1 when earlier steps are incomplete`() {
        assertRobotStepTalkBack(
            sdkInt = 27,
            expectedSuffix = "indisponível",
            expectClickable = false,
        )
    }

    @Test(timeout = 30_000)
    fun `onboarding announces robot step as pendente and clickable in TalkBack on Android 9 when earlier steps are incomplete`() {
        assertRobotStepTalkBack(
            sdkInt = 28,
            expectedSuffix = "pendente",
            expectClickable = true,
        )
    }

    @Test(timeout = 30_000)
    fun `Instalacao privacy policy button ignores second tap within 800ms and accepts tap after 800ms`() {
        db.openHelper.writableDatabase
        val previousLauncher = settingsActivityLauncher
        val launchedIntents = mutableListOf<Intent>()
        try {
            settingsActivityLauncher = { _, intent -> launchedIntents += intent }
            mostrar {
                InstalacaoScreen(
                    db = db,
                    data = fakeAppData(zone = zone),
                    host = hostAgora(),
                    onBack = {},
                    onOpen = {},
                )
            }

            awaitNode("Política de privacidade") { nodeWithTextOrNull("Política de privacidade") }

            // 1o toque abre a política normalmente.
            clicar("Política de privacidade")
            assertEquals("1o toque deve disparar o intent", 1, launchedIntents.size)
            assertEquals(Intent.ACTION_VIEW, launchedIntents[0].action)
            assertEquals(PRIVACY_POLICY_URL, launchedIntents[0].dataString)

            // 2o toque em ~300 ms (settle() do 1o clique avança 300 ms < 800 ms) deve ser ignorado.
            clicar("Política de privacidade")
            assertEquals("2o toque dentro de 800 ms deve ser ignorado", 1, launchedIntents.size)

            // Após completar a janela de 800 ms, novo toque volta a abrir.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Política de privacidade")
            assertEquals("toque após 800 ms deve voltar a disparar o intent", 2, launchedIntents.size)
            assertEquals(Intent.ACTION_VIEW, launchedIntents[1].action)
            assertEquals(PRIVACY_POLICY_URL, launchedIntents[1].dataString)
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `Instalacao privacy policy fallback toast ignores second tap within 800ms and shows again after 800ms`() {
        db.openHelper.writableDatabase
        val previousLauncher = settingsActivityLauncher
        var launcherAttempts = 0
        try {
            settingsActivityLauncher = { _, _ ->
                launcherAttempts++
                throw ActivityNotFoundException("sem navegador")
            }
            mostrar {
                InstalacaoScreen(
                    db = db,
                    data = fakeAppData(zone = zone),
                    host = hostAgora(),
                    onBack = {},
                    onOpen = {},
                )
            }

            awaitNode("Política de privacidade") { nodeWithTextOrNull("Política de privacidade") }

            clicar("Política de privacidade")
            assertEquals(1, launcherAttempts)
            assertEquals(
                "Abra no navegador: bielweed.github.io/privacidade",
                ShadowToast.getTextOfLatestToast(),
            )

            // 2o toque dentro de 800 ms é bloqueado antes de tentar abrir ou exibir novo Toast.
            clicar("Política de privacidade")
            assertEquals("2o toque dentro de 800 ms não deve tentar abrir novamente", 1, launcherAttempts)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            clicar("Política de privacidade")
            assertEquals("toque após 800 ms deve tentar novamente", 2, launcherAttempts)
            assertEquals(
                "Abra no navegador: bielweed.github.io/privacidade",
                ShadowToast.getTextOfLatestToast(),
            )
            assertFalse(activity.isFinishing)
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }
}
