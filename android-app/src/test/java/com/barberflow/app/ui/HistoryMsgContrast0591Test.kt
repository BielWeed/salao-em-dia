package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.SettingsPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ConversationMetricsEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.instalacao.GuiaAllDoneBannerBackground
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.app.ui.theme.BarberColors
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class HistoryMsgContrast0591TestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = requireNotNull(database)
        setContent {
            BarberTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    SettingsPanel(db = db)
                }
            }
        }
    }

    companion object {
        var database: AppDatabase? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HistoryMsgContrast0591Test {
    private var controller: ActivityController<HistoryMsgContrast0591TestActivity>? = null
    private var db: AppDatabase? = null
    private var backingExecutor = Executors.newSingleThreadExecutor()
    private val pendingQueries = ConcurrentLinkedQueue<Runnable>()

    @Volatile
    private var pauseQueries = false

    @After
    fun tearDown() {
        pauseQueries = false
        drainPendingQueries()
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        HistoryMsgContrast0591TestActivity.database = null
        db?.close()
        db = null
        backingExecutor.shutdownNow()
    }

    private fun drainPendingQueries() {
        while (true) {
            val task = pendingQueries.poll() ?: break
            backingExecutor.execute(task)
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

    private fun texts(activity: ComponentActivity): List<String> =
        rootNode(activity).walk().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }.toList()

    private fun awaitText(activity: ComponentActivity, expected: String) {
        var tries = 0
        while (texts(activity).none { it.contains(expected) } && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("esperava '$expected'; textos=${texts(activity)}", texts(activity).any { it.contains(expected) })
    }

    @Test
    fun `history and messages interactive borders meet WCAG 3 to 1 and text meets 4_5 to 1`() {
        // 1) HistoryErrorCard: OutlinedButton("Tentar de novo") usa error sólido sobre errorContainer (#F9DEDC).
        val errorOnErrorContainer = contrastRatio(BarberColorScheme.error, BarberColorScheme.errorContainer)
        val errorOnSurface = contrastRatio(BarberColorScheme.error, BarberColorScheme.surface)
        val errorOnBackground = contrastRatio(BarberColorScheme.error, BarberColorScheme.background)
        val onErrorContainerContrast = contrastRatio(BarberColorScheme.onErrorContainer, BarberColorScheme.errorContainer)

        assertTrue("error sobre errorContainer deve ser >= 4.5:1; veio $errorOnErrorContainer", errorOnErrorContainer >= 4.5)
        assertTrue("error sobre surface deve ser >= 3:1; veio $errorOnSurface", errorOnSurface >= 3.0)
        assertTrue("error sobre background deve ser >= 3:1; veio $errorOnBackground", errorOnBackground >= 3.0)
        assertTrue("onErrorContainer sobre errorContainer deve ser >= 4.5:1; veio $onErrorContainerContrast", onErrorContainerContrast >= 4.5)

        // 2 e 4) LeadTimeChip, BookingPickerDialog e FilterChip (ExemploConversaDialog) não selecionados usam outline.
        val outlineOnSurface = contrastRatio(BarberColorScheme.outline, BarberColorScheme.surface)
        val outlineOnBackground = contrastRatio(BarberColorScheme.outline, BarberColorScheme.background)

        assertTrue("outline sobre surface deve ser >= 3:1; veio $outlineOnSurface", outlineOnSurface >= 3.0)
        assertTrue("outline sobre background deve ser >= 3:1; veio $outlineOnBackground", outlineOnBackground >= 3.0)

        // 3) HistoryFeedbackCard e MensagensStatusBanner clicáveis de sucesso usam BarberColors.Ok na borda e OkText no texto.
        val okBorderOnBannerBg = contrastRatio(BarberColors.Ok, GuiaAllDoneBannerBackground)
        val okBorderOnSurface = contrastRatio(BarberColors.Ok, BarberColorScheme.surface)
        val okBorderOnBackground = contrastRatio(BarberColors.Ok, BarberColorScheme.background)
        val okTextOnBannerBg = contrastRatio(BarberColors.OkText, GuiaAllDoneBannerBackground)

        assertTrue("BarberColors.Ok sobre GuiaAllDoneBannerBackground deve ser >= 3:1; veio $okBorderOnBannerBg", okBorderOnBannerBg >= 3.0)
        assertTrue("BarberColors.Ok sobre surface deve ser >= 3:1; veio $okBorderOnSurface", okBorderOnSurface >= 3.0)
        assertTrue("BarberColors.Ok sobre background deve ser >= 3:1; veio $okBorderOnBackground", okBorderOnBackground >= 3.0)
        assertTrue("BarberColors.OkText sobre GuiaAllDoneBannerBackground deve ser >= 4.5:1; veio $okTextOnBannerBg", okTextOnBannerBg >= 4.5)
    }

    @Test
    fun `SettingsPanel keeps metricsConsent and counts across rotation without flashing disabled message`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao = true)
        val pausableExecutor = Executor { command ->
            if (pauseQueries) {
                pendingQueries.add(command)
            } else {
                backingExecutor.execute(command)
            }
        }
        val openedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(pausableExecutor)
            .build()
        openedDb.openHelper.writableDatabase
        db = openedDb
        HistoryMsgContrast0591TestActivity.database = openedDb

        runBlocking {
            openedDb.dao().saveConversationPreferences(ConversationPreferencesEntity(metricsConsent = true))
            openedDb.dao().saveConversationMetrics(
                ConversationMetricsEntity(
                    source = "operational",
                    started = 5L,
                    completed = 3L,
                    failed = 1L,
                    human = 2L,
                ),
            )
        }

        val started = Robolectric.buildActivity(HistoryMsgContrast0591TestActivity::class.java).setup()
        controller = started
        settle()

        val initialActivity = started.get()
        awaitText(initialActivity, "Mais opções")
        val moreOptions = rootNode(initialActivity).walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Mais opções" } }
        }
        check(moreOptions.config[SemanticsActions.OnClick].action!!.invoke())
        settle()

        awaitText(initialActivity, "Atendimentos no WhatsApp")
        awaitText(initialActivity, "Agendamentos iniciados: 5")

        try {
            // Congela as leituras do Room durante a recriação para inspecionar o quadro transitório após o giro.
            pauseQueries = true
            started.recreate()
            settle()
            val rotated = started.get()

            val transientTexts = texts(rotated)
            assertFalse(
                "não pode piscar 'Desativadas...' enquanto relê o banco após rotação; textos=$transientTexts",
                transientTexts.any { it.contains("Desativadas.") },
            )
            assertTrue(
                "cartão 'Atendimentos no WhatsApp' precisa continuar visível durante a releitura; textos=$transientTexts",
                transientTexts.any { it == "Atendimentos no WhatsApp" },
            )
            assertTrue(
                "contagem salva precisa continuar visível durante a releitura; textos=$transientTexts",
                transientTexts.any { it.contains("Agendamentos iniciados: 5") },
            )
            val transientCheckbox = rootNode(rotated).walk().first {
                it.config.contains(SemanticsProperties.ToggleableState)
            }
            assertEquals(
                "checkbox de contagens precisa permanecer marcado durante a releitura",
                ToggleableState.On,
                transientCheckbox.config.getOrNull(SemanticsProperties.ToggleableState),
            )
        } finally {
            pauseQueries = false
            drainPendingQueries()
        }

        settle()
        val rotated = started.get()
        awaitText(rotated, "Atendimentos no WhatsApp")
        assertFalse(texts(rotated).any { it.contains("Desativadas.") })
    }
}
