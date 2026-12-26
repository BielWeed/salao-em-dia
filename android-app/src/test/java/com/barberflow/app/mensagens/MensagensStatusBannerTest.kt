package com.barberflow.app.mensagens

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

class MensagensStatusBannerTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent {
            BarberTheme {
                Column { content() }
            }
        }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class MensagensStatusBannerTest {
    private var controller: ActivityController<MensagensStatusBannerTestActivity>? = null

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        MensagensStatusBannerTestActivity.contentProvider = null
    }

    private fun launch(content: @Composable () -> Unit): MensagensStatusBannerTestActivity {
        MensagensStatusBannerTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(MensagensStatusBannerTestActivity::class.java).setup()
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
        findRoot(activity.window.decorView)?.measureAndLayoutForTest()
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
    private fun rootNode(activity: ComponentActivity): SemanticsNode =
        checkNotNull(findRoot(activity.window.decorView)?.semanticsOwner?.rootSemanticsNode) {
            "Compose não montou"
        }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    @Test
    fun `dismissible success banner has at least 48dp height, Button role, Polite liveRegion and dismisses on click`() {
        var dismissals = 0
        val activity = launch {
            MensagensStatusBanner(
                message = "OK",
                isError = false,
                onDismiss = { dismissals++ },
            )
        }
        val density = activity.resources.displayMetrics.density
        val banner = rootNode(activity).walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "OK" } }
        }

        val heightDp = banner.boundsInRoot.height / density
        assertTrue("faixa dispensável de sucesso deve ter >= 48dp; veio ${heightDp}dp", heightDp >= 47.5f)
        assertEquals(Role.Button, banner.config.getOrNull(SemanticsProperties.Role))
        assertEquals(LiveRegionMode.Polite, banner.config.getOrNull(SemanticsProperties.LiveRegion))

        check(banner.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        assertEquals(1, dismissals)
    }

    @Test
    fun `dismissible error banner has at least 48dp height, Button role and Assertive liveRegion`() {
        var dismissals = 0
        val activity = launch {
            MensagensStatusBanner(
                message = "Erro",
                isError = true,
                onDismiss = { dismissals++ },
            )
        }
        val density = activity.resources.displayMetrics.density
        val banner = rootNode(activity).walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Erro" } }
        }

        val heightDp = banner.boundsInRoot.height / density
        assertTrue("faixa dispensável de erro deve ter >= 48dp; veio ${heightDp}dp", heightDp >= 47.5f)
        assertEquals(Role.Button, banner.config.getOrNull(SemanticsProperties.Role))
        assertEquals(LiveRegionMode.Assertive, banner.config.getOrNull(SemanticsProperties.LiveRegion))

        check(banner.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        assertEquals(1, dismissals)
    }

    @Test
    fun `non-dismissible banner has no OnClick or Button role and keeps liveRegion`() {
        val activity = launch {
            MensagensStatusBanner(
                message = "Aviso fixo",
                isError = true,
                onDismiss = null,
            )
        }
        val nodes = rootNode(activity).walk().toList()
        assertFalse(nodes.any { it.config.contains(SemanticsActions.OnClick) })
        val liveNode = nodes.first { it.config.contains(SemanticsProperties.LiveRegion) }
        assertNull(liveNode.config.getOrNull(SemanticsProperties.Role))
        assertEquals(LiveRegionMode.Assertive, liveNode.config.getOrNull(SemanticsProperties.LiveRegion))
    }
}
