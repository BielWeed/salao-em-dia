package com.barberflow.app.agenda

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private class ToggleableCommitPrefs(
    private val delegate: SharedPreferences,
    @Volatile var failCommit: Boolean = true,
) : SharedPreferences by delegate {
    val commitCalls = AtomicInteger(0)
    val commitOnMainThread = AtomicBoolean(false)
    val committedValues: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
    @Volatile var beforeCommitHook: ((Boolean) -> Unit)? = null

    override fun edit(): SharedPreferences.Editor {
        val realEditor = delegate.edit()
        var pendingBoolean: Boolean? = null
        return object : SharedPreferences.Editor by realEditor {
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key == "permitir_encaixe") pendingBoolean = value
                if (!failCommit) realEditor.putBoolean(key, value)
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (!failCommit) realEditor.remove(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                if (!failCommit) realEditor.clear()
                return this
            }

            override fun commit(): Boolean {
                if (Thread.currentThread() === Looper.getMainLooper().thread) {
                    commitOnMainThread.set(true)
                }
                val value = pendingBoolean
                if (value != null) beforeCommitHook?.invoke(value)
                val ok = if (failCommit) false else realEditor.commit()
                if (ok && value != null) committedValues += value
                commitCalls.incrementAndGet()
                return ok
            }
        }
    }
}

private fun wrapContextWithPrefs(base: Context, prefs: SharedPreferences): Context =
    object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == "barber_flow_agenda") prefs else super.getSharedPreferences(name, mode)
    }

class EncaixePrefsTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val provided = requireNotNull(testContext)
        setContent {
            BarberTheme {
                CompositionLocalProvider(LocalContext provides provided) {
                    val (permitir, setPermitir) = rememberPermitirEncaixeControl()
                    SideEffect { onStateChange?.invoke(permitir) }
                    Button(onClick = { setPermitir(!permitir) }) {
                        Text(if (permitir) "ENCAIXE_LIGADO" else "ENCAIXE_DESLIGADO")
                    }
                }
            }
        }
    }

    companion object {
        var testContext: Context? = null
        var onStateChange: ((Boolean) -> Unit)? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class EncaixePrefsTest {
    private val appContext: Context get() = ApplicationProvider.getApplicationContext()
    private var controller: ActivityController<EncaixePrefsTestActivity>? = null

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        EncaixePrefsTestActivity.testContext = null
        EncaixePrefsTestActivity.onStateChange = null
        limparPermitirEncaixe(appContext)
    }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(description, condition())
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
        val root = findRoot(activity.window.decorView) ?: return
        if (activity.window.decorView.isAttachedToWindow) {
            root.measureAndLayoutForTest()
        }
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
        requireNotNull(findRoot(activity.window.decorView)?.semanticsOwner?.rootSemanticsNode)

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: ComponentActivity): List<String> =
        rootNode(activity).walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    private fun click(activity: ComponentActivity, label: String) {
        val node = rootNode(activity).walk().firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("botão '$label' não encontrado; tem: ${texts(activity)}")
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    @Test(timeout = 30_000)
    fun `salvarPermitirEncaixe reports false when commit fails and aplicarToggleEncaixe keeps saved value`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().commit()
        val controlledPrefs = ToggleableCommitPrefs(realPrefs, failCommit = true)
        val wrapped = wrapContextWithPrefs(appContext, controlledPrefs)

        assertTrue(permitirEncaixe(wrapped))
        assertFalse("commit() falhando deve retornar false", salvarPermitirEncaixe(wrapped, false))
        assertTrue(
            "Quando commit() retorna false, aplicarToggleEncaixe deve manter o valor realmente salvo",
            aplicarToggleEncaixe(wrapped, valorAtual = true, novoValor = false),
        )
        assertTrue(permitirEncaixe(wrapped))

        // Se outro escritor mudou o disco para false enquanto commit() falha, relê o disco em vez de devolver valorAtual.
        realPrefs.edit().putBoolean("permitir_encaixe", false).commit()
        assertFalse(
            "Em falha de commit(), aplicarToggleEncaixe deve reler o valor atual do disco",
            aplicarToggleEncaixe(wrapped, valorAtual = true, novoValor = false),
        )
        realPrefs.edit().putBoolean("permitir_encaixe", true).commit()

        controlledPrefs.failCommit = false
        assertFalse(aplicarToggleEncaixe(wrapped, valorAtual = true, novoValor = false))
        assertFalse(permitirEncaixe(wrapped))

        assertTrue(limparPermitirEncaixe(wrapped))
        assertTrue("Após limpar, preferência volta ao padrão true", permitirEncaixe(wrapped))
    }

    @Test(timeout = 30_000)
    fun `rememberPermitirEncaixeControl reflects only what was actually saved when commit fails`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().commit()
        val controlledPrefs = ToggleableCommitPrefs(realPrefs, failCommit = true)
        EncaixePrefsTestActivity.testContext = wrapContextWithPrefs(appContext, controlledPrefs)

        val started = Robolectric.buildActivity(EncaixePrefsTestActivity::class.java).setup()
        controller = started
        settle()
        val activity = started.get()

        assertTrue("Estado inicial deve ser ligado; tem ${texts(activity)}", "ENCAIXE_LIGADO" in texts(activity))

        // Com commit() retornando false (em Dispatchers.IO), a tela reverte para o valor realmente salvo.
        click(activity, "ENCAIXE_LIGADO")
        awaitCondition("commit() deve ser chamado ao alternar") { controlledPrefs.commitCalls.get() == 1 }
        awaitCondition("Tela deve voltar para o valor realmente salvo") {
            "ENCAIXE_LIGADO" in texts(activity) && "ENCAIXE_DESLIGADO" !in texts(activity)
        }
        assertFalse("commit() não deve rodar na Main Thread", controlledPrefs.commitOnMainThread.get())
        assertTrue(permitirEncaixe(appContext))

        // Quando commit() passa a ter sucesso, a tela atualiza para desligado e grava fora da Main Thread.
        controlledPrefs.failCommit = false
        click(activity, "ENCAIXE_LIGADO")
        awaitCondition("segundo commit() deve ser chamado") { controlledPrefs.commitCalls.get() == 2 }
        awaitCondition("Após commit() bem-sucedido, tela deve mostrar desligado") {
            "ENCAIXE_DESLIGADO" in texts(activity) && "ENCAIXE_LIGADO" !in texts(activity)
        }
        assertFalse("commit() não deve rodar na Main Thread", controlledPrefs.commitOnMainThread.get())
        assertFalse(permitirEncaixe(appContext))
    }

    @Test(timeout = 30_000)
    fun `rememberPermitirEncaixeControl prevents flash back when toggling rapidly with slow commit`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().putBoolean("permitir_encaixe", false).commit()
        val controlledPrefs = ToggleableCommitPrefs(realPrefs, failCommit = false)
        val firstCommitEntered = CountDownLatch(1)
        val releaseFirstCommit = CountDownLatch(1)
        val attempts = AtomicInteger(0)
        val observedAfterSecondClick = Collections.synchronizedList(mutableListOf<Boolean>())
        controlledPrefs.beforeCommitHook = {
            if (attempts.incrementAndGet() == 1) {
                firstCommitEntered.countDown()
                check(releaseFirstCommit.await(10, TimeUnit.SECONDS)) { "first commit latch timed out" }
            }
        }
        EncaixePrefsTestActivity.testContext = wrapContextWithPrefs(appContext, controlledPrefs)
        EncaixePrefsTestActivity.onStateChange = { value -> observedAfterSecondClick += value }

        try {
            val started = Robolectric.buildActivity(EncaixePrefsTestActivity::class.java).setup()
            controller = started
            settle()
            val activity = started.get()

            assertTrue("Estado inicial deve ser desligado; tem ${texts(activity)}", "ENCAIXE_DESLIGADO" in texts(activity))

            // 1º toque (false -> true): entra no commit() em IO e fica segurado.
            click(activity, "ENCAIXE_DESLIGADO")
            assertTrue("1º commit() deve iniciar em background", firstCommitEntered.await(10, TimeUnit.SECONDS))
            assertTrue("Resposta imediata ao 1º toque", "ENCAIXE_LIGADO" in texts(activity))

            // 2º toque (true -> false) enquanto o 1º commit() ainda está em curso.
            click(activity, "ENCAIXE_LIGADO")
            assertTrue("Resposta imediata ao 2º toque", "ENCAIXE_DESLIGADO" in texts(activity))
            observedAfterSecondClick.clear()

            releaseFirstCommit.countDown()
            awaitCondition("Os dois commits devem concluir em ordem") { controlledPrefs.commitCalls.get() == 2 }
            awaitCondition("Tela final deve permanecer desligada") {
                "ENCAIXE_DESLIGADO" in texts(activity) && "ENCAIXE_LIGADO" !in texts(activity)
            }
            assertFalse("commit() não deve rodar na Main Thread", controlledPrefs.commitOnMainThread.get())
            assertEquals(listOf(true, false), controlledPrefs.committedValues.toList())
            val snapshot = synchronized(observedAfterSecondClick) { observedAfterSecondClick.toList() }
            assertTrue(
                "Não pode haver flash de volta para true após o 2º toque; observou $snapshot",
                snapshot.none { it },
            )
            assertFalse(permitirEncaixe(appContext))
        } finally {
            releaseFirstCommit.countDown()
            controlledPrefs.beforeCommitHook = null
        }
    }

    @Test(timeout = 30_000)
    fun `rememberPermitirEncaixeControl skips intermediate writes while previous commit is in flight`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().commit()
        val controlledPrefs = ToggleableCommitPrefs(realPrefs, failCommit = false)
        val firstCommitEntered = CountDownLatch(1)
        val releaseFirstCommit = CountDownLatch(1)
        val attempts = AtomicInteger(0)
        controlledPrefs.beforeCommitHook = {
            if (attempts.incrementAndGet() == 1) {
                firstCommitEntered.countDown()
                check(releaseFirstCommit.await(10, TimeUnit.SECONDS)) { "first commit latch timed out" }
            }
        }
        EncaixePrefsTestActivity.testContext = wrapContextWithPrefs(appContext, controlledPrefs)

        try {
            val started = Robolectric.buildActivity(EncaixePrefsTestActivity::class.java).setup()
            controller = started
            settle()
            val activity = started.get()

            assertTrue("ENCAIXE_LIGADO" in texts(activity))

            // Toque 1: true -> false (segurado no commit()).
            click(activity, "ENCAIXE_LIGADO")
            assertTrue("1º commit() deve iniciar em background", firstCommitEntered.await(10, TimeUnit.SECONDS))
            // Toque 2 (intermediário -> true) e toque 3 (final -> false) enquanto o 1º ainda não acabou.
            click(activity, "ENCAIXE_DESLIGADO")
            click(activity, "ENCAIXE_LIGADO")

            releaseFirstCommit.countDown()
            awaitCondition("Apenas o 1º e o último commit devem gravar") { controlledPrefs.commitCalls.get() == 2 }
            awaitCondition("Tela final deve ficar desligada") {
                "ENCAIXE_DESLIGADO" in texts(activity) && "ENCAIXE_LIGADO" !in texts(activity)
            }
            assertFalse("commit() não deve rodar na Main Thread", controlledPrefs.commitOnMainThread.get())
            assertEquals(listOf(false, false), controlledPrefs.committedValues.toList())
            assertFalse(permitirEncaixe(appContext))
        } finally {
            releaseFirstCommit.countDown()
            controlledPrefs.beforeCommitHook = null
        }
    }

    @Test(timeout = 30_000)
    fun `rememberPermitirEncaixeControl reconciles with external write occurring during failing commit`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().putBoolean("permitir_encaixe", true).commit()
        val controlledPrefs = ToggleableCommitPrefs(realPrefs, failCommit = true)
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        controlledPrefs.beforeCommitHook = {
            commitEntered.countDown()
            check(releaseCommit.await(10, TimeUnit.SECONDS)) { "commit latch timed out" }
        }
        EncaixePrefsTestActivity.testContext = wrapContextWithPrefs(appContext, controlledPrefs)

        try {
            val started = Robolectric.buildActivity(EncaixePrefsTestActivity::class.java).setup()
            controller = started
            settle()
            val activity = started.get()

            assertTrue("ENCAIXE_LIGADO" in texts(activity))

            // Toque tenta gravar false, mas o commit() fica segurado e vai falhar.
            click(activity, "ENCAIXE_LIGADO")
            assertTrue("commit() deve iniciar em background", commitEntered.await(10, TimeUnit.SECONDS))

            // Escritor externo altera o disco para false enquanto pendingWrites > 0 (prefListener ignorado).
            assertTrue(realPrefs.edit().putBoolean("permitir_encaixe", false).commit())

            releaseCommit.countDown()
            awaitCondition("commit() deve concluir") { controlledPrefs.commitCalls.get() == 1 }
            // Dá tempo para a continuação na Main Thread rodar após o commit() falhar.
            repeat(5) {
                Thread.sleep(25)
                settle()
            }
            assertTrue(
                "Tela deve reconciliar com o disco em false, não com o valorAtual obsoleto true; tem ${texts(activity)}",
                "ENCAIXE_DESLIGADO" in texts(activity) && "ENCAIXE_LIGADO" !in texts(activity),
            )
            assertFalse("commit() não deve rodar na Main Thread", controlledPrefs.commitOnMainThread.get())
            assertFalse(permitirEncaixe(appContext))
        } finally {
            releaseCommit.countDown()
            controlledPrefs.beforeCommitHook = null
        }
    }
}
