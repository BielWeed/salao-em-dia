package com.barberflow.app.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

/** Activity de teste: sobe o app inteiro no estado pedido, como a MainActivity faz com o banco real. */
class ShellTestActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val scale = fontScale
        if (scale != null) {
            val overrideConfig = Configuration(newBase.resources.configuration).apply {
                this.fontScale = scale
            }
            applyOverrideConfiguration(overrideConfig)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = requireNotNull(database)
        val flows = dataFlows
        val scale = fontScale
        setContent {
            val currentDensity = LocalDensity.current
            val currentConfig = LocalConfiguration.current
            val renderApp: @Composable () -> Unit = {
                if (flows != null) {
                    OperationalApp(db, initialState = initial, dataFlows = flows)
                } else {
                    OperationalApp(db, initialState = initial)
                }
            }
            if (scale != null && currentDensity.fontScale != scale) {
                val scaledConfig = Configuration(currentConfig).apply { this.fontScale = scale }
                CompositionLocalProvider(
                    LocalConfiguration provides scaledConfig,
                    LocalDensity provides Density(currentDensity.density, scale),
                ) {
                    BarberTheme { renderApp() }
                }
            } else {
                BarberTheme { renderApp() }
            }
        }
    }
    companion object {
        var database: AppDatabase? = null
        var initial: AppNavigationState? = null
        var fontScale: Float? = null
        internal var dataFlows: OperationalDataFlows? = null
    }
}

/**
 * Lê a tela pela árvore de acessibilidade do Compose, sem biblioteca de teste nova.
 */
abstract class ShellHarness {
    protected lateinit var db: AppDatabase
    protected var controller: ActivityController<ShellTestActivity>? = null

    /** Ligue nas classes que seguram o banco com [segura]. Nas outras, sem animação, o teste corre à frente da tela que ainda carrega. */
    protected open val semAnimacao = false

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preparaTrava(context, semAnimacao)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        // Abre o banco já, na thread do teste: o Room abre sob demanda na primeira consulta, e um teste que termina
        // antes disso (só lê a primeira composição) fechava o banco enquanto outra thread ainda o abria. Resultado:
        // tearDown pendurado para sempre (deadlock entre ProcessLock e InvalidationTracker, visto em jstack).
        db.openHelper.writableDatabase
        ShellTestActivity.database = db
        ShellTestActivity.initial = null
        ShellTestActivity.fontScale = null
        ShellTestActivity.dataFlows = null
        finishOnboarding(true)
    }

    @After fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        ShellTestActivity.database = null
        ShellTestActivity.fontScale = null
        ShellTestActivity.dataFlows = null
        db.close()
        confereTrava()
    }

    protected fun finishOnboarding(done: Boolean) {
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean("completed", done).commit()
    }

    /** `null` = abre como o app abre de verdade (a orientação inicial vem das preferências). */
    protected fun launch(state: AppNavigationState?): ShellTestActivity =
        launchInternal(state, dataFlows = null)

    internal fun launchWithFlows(state: AppNavigationState?, dataFlows: OperationalDataFlows): ShellTestActivity =
        launchInternal(state, dataFlows = dataFlows)

    private fun launchInternal(state: AppNavigationState?, dataFlows: OperationalDataFlows?): ShellTestActivity {
        ShellTestActivity.initial = state
        ShellTestActivity.dataFlows = dataFlows
        val started = Robolectric.buildActivity(ShellTestActivity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    /**
     * Anda o relógio e esvazia a medida pendente do Compose. No aparelho, depois de uma recomposição o Compose
     * pede um quadro (`invalidate`) e mede no `dispatchDraw`; o Robolectric nunca desenha, então item novo de
     * LazyColumn/LazyRow/Pager (que só nasce na medida) não aparecia depois de um toque. Ver o laudo de 16/12/2026.
     */
    protected fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = controller?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    protected fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    /** A janela principal e cada diálogo aberto (o Compose põe cada diálogo numa janela própria, com raiz própria). */
    @OptIn(InternalComposeUiApi::class)
    protected fun roots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) + ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }.also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    protected fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence { yield(this@walk); children.forEach { yieldAll(it.walk()) } }

    protected fun texts(activity: ShellTestActivity): List<String> = roots(activity).flatMap { it.walk().toList() }
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    @OptIn(InternalComposeUiApi::class)
    protected fun unmergedTexts(activity: ShellTestActivity): List<String> {
        val windows = listOf(activity.window.decorView) + ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
            .flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
    }
    protected fun descriptions(activity: ShellTestActivity): List<String> = roots(activity).flatMap { it.walk().toList() }
        .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

    /** Os dados do Room chegam de outra thread: espera um pouco antes de dar a tela por errada. */
    protected fun ShellTestActivity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 200) { Thread.sleep(25); settle(); on = texts(this) }
        for (text in expected) assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
    }

    /** Espera até cada trecho aparecer em `ContentDescription` da árvore mesclada (ex.: cartões ativos sem Text duplicado). */
    protected fun ShellTestActivity.showsInDescription(vararg expected: String) {
        var on = descriptions(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 200) {
            Thread.sleep(25)
            settle()
            on = descriptions(this)
        }
        for (text in expected) assertTrue("esperava '$text' nas descrições da tela; tem: $on", on.any { it.contains(text) })
    }

    protected fun ShellTestActivity.showsUnmerged(vararg expected: String) {
        var on = unmergedTexts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 200) { Thread.sleep(25); settle(); on = unmergedTexts(this) }
        for (text in expected) assertTrue("esperava '$text' na árvore sem mesclar; tem: $on", on.any { it.contains(text) })
    }

    protected fun ShellTestActivity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
    }

    protected fun ShellTestActivity.doesNotShowUnmerged(vararg unexpected: String) {
        val on = unmergedTexts(this)
        for (text in unexpected) assertFalse("não esperava '$text' na árvore sem mesclar; tem: $on", on.any { it == text })
    }

    protected fun ShellTestActivity.clickLinha(name: String) {
        fun row() = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                    it == name || it.startsWith("$name, ")
                }
        }
        var found = row()
        var tries = 0
        while (found == null && tries++ < 200) { Thread.sleep(25); settle(); found = row() }
        val node = found ?: error("nenhuma linha de cliente '$name' na tela; descrições: ${descriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "a linha '$name' recusou o toque" }
        settle()
    }

    protected fun ShellTestActivity.click(label: String) {
        fun button() = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }
        // O botão pode depender do que ainda vem do banco: espera como o `shows`.
        var found = button()
        var tries = 0
        while (found == null && tries++ < 200) { Thread.sleep(25); settle(); found = button() }
        val node = found ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    /** Clica no primeiro nó tocável cuja `ContentDescription` contém [expected] (ex.: `AppointmentCard` ativo). */
    protected fun ShellTestActivity.clickByDescriptionContaining(expected: String) {
        fun button() = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { expected in it }
        }
        var found = button()
        var tries = 0
        while (found == null && tries++ < 200) { Thread.sleep(25); settle(); found = button() }
        val node = found ?: error("nenhum botão com descrição contendo '$expected' na tela; tem: ${descriptions(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão com descrição '$expected' recusou o toque" }
        settle()
    }

    protected val barLabels = MainTab.entries.map { it.label }

    protected fun relaunch(state: AppNavigationState?): ShellTestActivity {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        return launch(state)
    }

    /** Perto da meia-noite o 'hoje' do teste e o do app podem divergir: pula o teste nessa janela. */
    protected fun assumeNotNearMidnight(zone: ZoneId) {
        val now = ZonedDateTime.now(zone)
        val minutesToMidnight = Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toMinutes()
        Assume.assumeTrue("perto da meia-noite o 'hoje' do teste e o do app podem divergir", minutesToMidnight > 20)
    }
}

@Volatile private var travaVenceu = false

/**
 * Com a gravação em curso, o indicador de progresso anima sem fim e o `idleFor` do Robolectric só volta quando a trava
 * vence: o teste "girar durante a gravação" passava com a gravação já terminada. Sem animação, o controle volta na hora.
 */
internal fun preparaTrava(context: Context, semAnimacao: Boolean = true) {
    travaVenceu = false
    if (semAnimacao) Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
}

/** Segura o banco até o teste soltar. Se vencer sozinha, [confereTrava] reprova: nada foi testado durante a gravação. */
internal fun CountDownLatch.segura() {
    if (!await(20, TimeUnit.SECONDS)) travaVenceu = true
}

internal fun confereTrava() = check(!travaVenceu) { "A trava do banco venceu sozinha: o teste não agiu durante a gravação." }
