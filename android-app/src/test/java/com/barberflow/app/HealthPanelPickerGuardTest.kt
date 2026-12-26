package com.barberflow.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

class HealthPanelPickerGuardTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent {
            BarberTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    content()
                }
            }
        }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

private const val SAVE_DIAGNOSTIC_LABEL = "Salvar diagnóstico sem dados pessoais"
private const val PICKER_FAILURE_MESSAGE =
    "Não foi possível abrir os arquivos deste celular. Tente novamente."

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HealthPanelPickerGuardTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private var controller: ActivityController<HealthPanelPickerGuardTestActivity>? = null

    @Before
    fun setUp() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        shadowOf(Looper.getMainLooper()).idle()
        HealthPanelPickerGuardTestActivity.contentProvider = null
        db.close()
    }

    private fun launch(content: @Composable () -> Unit): HealthPanelPickerGuardTestActivity {
        HealthPanelPickerGuardTestActivity.contentProvider = content
        val started = Robolectric.buildActivity(HealthPanelPickerGuardTestActivity::class.java).setup()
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

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun nodes(): List<SemanticsNode> {
        val activity = controller?.get() ?: return emptyList()
        return findRoot(activity.window.decorView)?.semanticsOwner?.rootSemanticsNode?.walk()?.toList().orEmpty()
    }

    private fun texts(): List<String> =
        nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    private fun waitUntil(message: () -> String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message(), condition())
    }

    private fun waitForHealthPanelReady() {
        waitUntil({ "esperava diagnóstico carregado; textos: ${texts()}" }) {
            val currentTexts = texts()
            currentTexts.any { it.contains("Banco v") } &&
                currentTexts.any { it == "Estado atualizado localmente." } &&
                nodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
        }
    }

    private fun clickButton(label: String) {
        fun findButton() = nodes().asReversed().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }
        waitUntil({ "botão '$label' não encontrado; textos: ${texts()}" }) { findButton() != null }
        findButton()!!.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    @Test
    fun `duplo toque em salvar diagnostico abre apenas um seletor e libera ao cancelar ou retomar`() {
        val activity = launch { HealthPanel(db = db) }
        waitForHealthPanelReady()

        clickButton(SAVE_DIAGNOSTIC_LABEL)
        val firstRequest = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("primeiro toque deve abrir o seletor", firstRequest)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, firstRequest.intent.action)
        assertEquals("application/json", firstRequest.intent.type)

        clickButton(SAVE_DIAGNOSTIC_LABEL)
        assertNull("segundo toque imediato não pode abrir outro seletor", shadowOf(activity).nextStartedActivityForResult)

        // Cancelar o seletor libera a guarda para nova tentativa.
        shadowOf(activity).receiveResult(firstRequest.intent, Activity.RESULT_CANCELED, null)
        settle()
        clickButton(SAVE_DIAGNOSTIC_LABEL)
        assertNotNull("cancelar deve liberar nova abertura do seletor", shadowOf(activity).nextStartedActivityForResult)

        // Retomar a tela (ON_RESUME) sem callback também libera a guarda.
        requireNotNull(controller).pause().resume()
        settle()
        clickButton(SAVE_DIAGNOSTIC_LABEL)
        assertNotNull("ON_RESUME deve liberar nova abertura do seletor", shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun `falha sincrona ao abrir seletor exibe aviso seguro assertive e libera nova tentativa`() {
        var launchCalls = 0
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launchCalls++
                if (launchCalls == 1) {
                    throw SecurityException("detalhe interno secreto")
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }

        launch {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                HealthPanel(db = db)
            }
        }
        waitForHealthPanelReady()

        clickButton(SAVE_DIAGNOSTIC_LABEL)
        assertEquals(1, launchCalls)
        val afterFailureTexts = texts()
        assertTrue(
            "falha ao abrir seletor deve mostrar aviso seguro; textos: $afterFailureTexts",
            afterFailureTexts.contains(PICKER_FAILURE_MESSAGE),
        )
        assertFalse(
            "aviso não pode vazar texto da exceção",
            afterFailureTexts.any { it.contains("detalhe interno secreto") || it.contains("SecurityException") },
        )
        val hasAssertiveRegion = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == PICKER_FAILURE_MESSAGE }
                }
        }
        assertTrue("aviso de falha ao abrir seletor deve ser Assertive", hasAssertiveRegion)

        clickButton(SAVE_DIAGNOSTIC_LABEL)
        assertEquals("falha síncrona deve liberar a guarda para nova tentativa", 2, launchCalls)

        clickButton(SAVE_DIAGNOSTIC_LABEL)
        assertEquals("terceiro toque sem retorno deve continuar bloqueado pela guarda", 2, launchCalls)
    }
}
