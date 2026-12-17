package com.barberflow.app.activation

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import com.barberflow.licensing.DeviceCode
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

class ActivationPanelTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BarberTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ActivationPanel()
                }
            }
        }
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class ActivationPanelScreenTest {
    private var controller: ActivityController<ActivationPanelTestActivity>? = null

    @Before
    fun setUp() {
        ActivationRuntime.resetForTest()
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        ActivationRuntime.resetForTest()
    }

    private fun launch(): ActivationPanelTestActivity {
        val started = Robolectric.buildActivity(ActivationPanelTestActivity::class.java).setup()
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
    private fun roots(activity: ComponentActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun allTexts(activity: ComponentActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun awaitLoaded(activity: ComponentActivity): List<String> {
        var texts = allTexts(activity)
        var tries = 0
        while (texts.none { it == "Código deste aparelho" } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            texts = allTexts(activity)
        }
        assertTrue("ActivationPanel deveria terminar de carregar; textos: $texts", texts.any { it == "Código deste aparelho" })
        return texts
    }

    @Test(timeout = 30_000)
    fun `when device code is missing shows error once and hides activation form`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, null)

        val activity = launch()
        val texts = awaitLoaded(activity)
        val noDeviceMessage = activationMessage(ActivationResult.NO_DEVICE_ID)

        assertEquals(
            "A mensagem de código do aparelho ausente deve aparecer uma única vez; textos: $texts",
            1,
            texts.count { it == noDeviceMessage },
        )
        assertTrue(
            "Deve explicar que não dá para ativar sem o código do aparelho; textos: $texts",
            texts.any { it == ACTIVATION_NO_DEVICE_CODE_HINT },
        )
        assertFalse("Campo Código de ativação deve ficar escondido sem deviceCode; textos: $texts", texts.any { it == "Código de ativação" })
        assertFalse("Botão Colar deve ficar escondido sem deviceCode; textos: $texts", texts.any { it == "Colar" })
        assertFalse("Botão Ativar deve ficar escondido sem deviceCode; textos: $texts", texts.any { it == "Ativar" })
        assertTrue(
            "Não deve existir campo editável sem deviceCode",
            roots(activity).flatMap { it.walk().toList() }.none { it.config.contains(SemanticsActions.SetText) },
        )
    }

    @Test(timeout = 30_000)
    fun `when device code is available shows device code and activation form`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val expectedCode = DeviceCode.format(DeviceCode.deviceIdFor("0123456789abcdef", context.packageName))

        val activity = launch()
        val texts = awaitLoaded(activity)

        assertTrue("Deve exibir o código do aparelho; textos: $texts", texts.any { it == expectedCode })
        assertFalse(
            "Não deve exibir erro de código ausente quando há deviceCode; textos: $texts",
            texts.any { it == activationMessage(ActivationResult.NO_DEVICE_ID) },
        )
        assertFalse(
            "Não deve exibir aviso de bloqueio sem deviceCode; textos: $texts",
            texts.any { it == ACTIVATION_NO_DEVICE_CODE_HINT },
        )
        assertTrue("Campo Código de ativação deve aparecer com deviceCode; textos: $texts", texts.any { it == "Código de ativação" })
        assertTrue("Botão Colar deve aparecer com deviceCode; textos: $texts", texts.any { it == "Colar" })
        assertTrue("Botão Ativar deve aparecer com deviceCode; textos: $texts", texts.any { it == "Ativar" })
        assertTrue(
            "Campo editável deve existir com deviceCode",
            roots(activity).flatMap { it.walk().toList() }.any { it.config.contains(SemanticsActions.SetText) },
        )
    }
}
