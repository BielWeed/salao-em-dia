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
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CompletableDeferred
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private class RotationCommitPrefs(
    private val delegate: SharedPreferences,
    @Volatile var failCommit: Boolean = false,
) : SharedPreferences by delegate {
    val commitCalls = AtomicInteger(0)
    val commitOnMainThread = AtomicBoolean(false)
    val committedValues: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())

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
                val ok = if (failCommit) false else realEditor.commit()
                if (ok && value != null) committedValues += value
                commitCalls.incrementAndGet()
                return ok
            }
        }
    }
}

private fun wrapContextWithRotationPrefs(base: Context, prefs: SharedPreferences): Context =
    object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == "barber_flow_agenda") prefs else super.getSharedPreferences(name, mode)
    }

class EncaixeRotationTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val provided = requireNotNull(testContext)
        val database = testDb
        setContent {
            BarberTheme {
                CompositionLocalProvider(LocalContext provides provided) {
                    val (permitir, setPermitir) = rememberPermitirEncaixeControl(database)
                    Button(onClick = { setPermitir(!permitir) }) {
                        Text(if (permitir) "ENCAIXE_LIGADO" else "ENCAIXE_DESLIGADO")
                    }
                }
            }
        }
    }

    companion object {
        var testContext: Context? = null
        var testDb: AppDatabase? = null
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class EncaixeRotationSync05114Test {
    private val appContext: Context get() = ApplicationProvider.getApplicationContext()
    private val activeControllers = mutableListOf<ActivityController<EncaixeRotationTestActivity>>()
    private val cleanupReleases = mutableListOf<CompletableDeferred<Unit>>()
    private var db: AppDatabase? = null

    @After
    fun tearDown() {
        beforeToggleWriteLockForTest = null
        cleanupReleases.forEach { it.complete(Unit) }
        cleanupReleases.clear()
        val deadline = System.currentTimeMillis() + 5_000L
        while (pendingEncaixeToggleWritesForTest() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
        activeControllers.toList().forEach { destroyController(it) }
        activeControllers.clear()
        resetEncaixeToggleSyncForTest()
        EncaixeRotationTestActivity.testContext = null
        EncaixeRotationTestActivity.testDb = null
        db?.close()
        db = null
        limparPermitirEncaixe(appContext)
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun launchActivity(
        prefs: SharedPreferences,
        database: AppDatabase? = null,
    ): ActivityController<EncaixeRotationTestActivity> {
        EncaixeRotationTestActivity.testContext = wrapContextWithRotationPrefs(appContext, prefs)
        EncaixeRotationTestActivity.testDb = database
        val started = Robolectric.buildActivity(EncaixeRotationTestActivity::class.java).setup()
        activeControllers += started
        settle(started)
        return started
    }

    private fun destroyController(controller: ActivityController<EncaixeRotationTestActivity>) {
        runCatching { controller.pause().stop().destroy() }
        activeControllers.remove(controller)
    }

    private fun awaitCondition(
        controller: ActivityController<EncaixeRotationTestActivity>?,
        description: String,
        condition: () -> Boolean,
    ) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle(controller)
        }
        assertTrue(description, condition())
    }

    private fun settle(controller: ActivityController<EncaixeRotationTestActivity>?) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            if (controller != null) {
                flushPendingLayout(controller.get())
            }
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout(activity: ComponentActivity) {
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

    private fun click(controller: ActivityController<EncaixeRotationTestActivity>, label: String) {
        val activity = controller.get()
        val node = rootNode(activity).walk().firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("botão '$label' não encontrado; tem: ${texts(activity)}")
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle(controller)
    }

    @Test(timeout = 30_000)
    fun `stale toggle from destroyed composition cannot overwrite post-rotation true or dismiss copy sentinel`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().putBoolean("permitir_encaixe", true).commit()
        val database = openInMemoryDb()
        val prefsA = RotationCommitPrefs(realPrefs)
        val prefsB = RotationCommitPrefs(realPrefs)

        val aPaused = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val aResumed = AtomicBoolean(false)
        val pausedOnce = AtomicBoolean(false)
        beforeToggleWriteLockForTest = { novoValor ->
            if (!novoValor && pausedOnce.compareAndSet(false, true)) {
                aPaused.complete(Unit)
                releaseA.await()
                aResumed.set(true)
            }
        }

        // Composição A (antes da rotação) inicia true -> false e pausa antes de toggleWriteMutex.withLock.
        val controllerA = launchActivity(prefsA, database)
        assertTrue("Estado inicial de A deve ser ligado", "ENCAIXE_LIGADO" in texts(controllerA.get()))
        click(controllerA, "ENCAIXE_LIGADO")
        awaitCondition(controllerA, "Corrotina de A deve pausar antes de toggleWriteMutex.withLock") {
            aPaused.isCompleted
        }
        assertEquals(1, pendingEncaixeToggleWritesForTest())

        // Rotação: desmonta A e monta B com um ContextWrapper/SharedPreferences distinto sobre o mesmo PREFS_NAME.
        destroyController(controllerA)
        val controllerB = launchActivity(prefsB, database)
        assertTrue("Estado inicial de B deve ler true do disco", "ENCAIXE_LIGADO" in texts(controllerB.get()))

        // Em B, alterna true -> false -> true até commit(true).
        click(controllerB, "ENCAIXE_LIGADO")
        awaitCondition(controllerB, "1º commit de B (false) deve concluir") {
            prefsB.commitCalls.get() == 1 && "ENCAIXE_DESLIGADO" in texts(controllerB.get())
        }
        click(controllerB, "ENCAIXE_DESLIGADO")
        awaitCondition(controllerB, "2º commit de B (true) deve concluir") {
            prefsB.commitCalls.get() == 2 &&
                pendingEncaixeToggleWritesForTest() == 1 &&
                "ENCAIXE_LIGADO" in texts(controllerB.get())
        }
        assertEquals(listOf(false, true), prefsB.committedValues.toList())
        assertTrue(permitirEncaixe(appContext))

        // Simula nova pendência de cópia gravada após o commit(true) de B: A obsoleta não pode dispensá-la.
        val inserted = runBlocking {
            database.dao().insertEvent(
                InboundEventEntity(
                    CopiaLimpezaPendente.CHAVE_ENCAIXE,
                    CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE,
                ),
            )
        }
        assertTrue("copia_limpeza:encaixe deve ser inserida antes de liberar A", inserted > 0L)

        // Libera A e aguarda a corrotina atrasada entrar/sair do bloco de toggleWriteMutex e do finally.
        releaseA.complete(Unit)
        awaitCondition(controllerB, "Corrotina atrasada de A deve concluir e decrementar pendingWrites") {
            aResumed.get() && pendingEncaixeToggleWritesForTest() == 0
        }

        assertEquals("false obsoleto de A nunca deve chamar commit()", 0, prefsA.commitCalls.get())
        assertTrue("false obsoleto de A nunca deve ser gravado", prefsA.committedValues.isEmpty())
        assertEquals(listOf(false, true), prefsB.committedValues.toList())
        assertFalse("commit() de A não deve rodar na Main Thread", prefsA.commitOnMainThread.get())
        assertFalse("commit() de B não deve rodar na Main Thread", prefsB.commitOnMainThread.get())
        assertTrue("permitirEncaixe deve permanecer true após liberar A", permitirEncaixe(appContext))
        assertTrue(
            "Tela de B deve permanecer ligada",
            "ENCAIXE_LIGADO" in texts(controllerB.get()) && "ENCAIXE_DESLIGADO" !in texts(controllerB.get()),
        )
        val sentinelaAposA = runBlocking { database.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE) }
        assertEquals(
            "A obsoleta não deve dispensar copia_limpeza:encaixe",
            CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_FALSE,
            sentinelaAposA,
        )
    }

    @Test(timeout = 30_000)
    fun `post-rotation toggle failure reconciles immediately with disk while stale write is still paused`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().putBoolean("permitir_encaixe", false).commit()
        val prefsA = RotationCommitPrefs(realPrefs, failCommit = false)
        val prefsB = RotationCommitPrefs(realPrefs, failCommit = true)

        val aPaused = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val aResumed = AtomicBoolean(false)
        val pausedOnce = AtomicBoolean(false)
        beforeToggleWriteLockForTest = {
            if (pausedOnce.compareAndSet(false, true)) {
                aPaused.complete(Unit)
                releaseA.await()
                aResumed.set(true)
            }
        }

        val controllerA = launchActivity(prefsA)
        assertTrue("ENCAIXE_DESLIGADO" in texts(controllerA.get()))
        click(controllerA, "ENCAIXE_DESLIGADO")
        awaitCondition(controllerA, "A deve pausar antes de toggleWriteMutex.withLock") { aPaused.isCompleted }
        destroyController(controllerA)

        val controllerB = launchActivity(prefsB)
        assertTrue("ENCAIXE_DESLIGADO" in texts(controllerB.get()))
        click(controllerB, "ENCAIXE_DESLIGADO")
        awaitCondition(controllerB, "Commit falho de B deve concluir enquanto A segue pausada") {
            prefsB.commitCalls.get() == 1 && pendingEncaixeToggleWritesForTest() == 1
        }
        awaitCondition(controllerB, "Tela de B deve voltar para false mesmo com escrita obsoleta de A pendente") {
            "ENCAIXE_DESLIGADO" in texts(controllerB.get()) && "ENCAIXE_LIGADO" !in texts(controllerB.get())
        }
        assertFalse("A ainda não deve ter retomado", aResumed.get())
        assertFalse(permitirEncaixe(appContext))

        releaseA.complete(Unit)
        awaitCondition(controllerB, "A deve concluir e zerar pendingWrites") {
            aResumed.get() && pendingEncaixeToggleWritesForTest() == 0
        }
        assertEquals(0, prefsA.commitCalls.get())
        assertFalse(permitirEncaixe(appContext))
        assertTrue(
            "ENCAIXE_DESLIGADO" in texts(controllerB.get()) && "ENCAIXE_LIGADO" !in texts(controllerB.get()),
        )
    }

    @Test(timeout = 30_000)
    fun `multiple stale compositions paused before lock never overwrite latest rotation commit`() {
        val realPrefs = appContext.getSharedPreferences("barber_flow_agenda", Context.MODE_PRIVATE)
        realPrefs.edit().clear().putBoolean("permitir_encaixe", true).commit()
        val prefsA = RotationCommitPrefs(realPrefs)
        val prefsB = RotationCommitPrefs(realPrefs)
        val prefsC = RotationCommitPrefs(realPrefs)

        val pausedCount = AtomicInteger(0)
        val aPaused = CompletableDeferred<Unit>()
        val bPaused = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val releaseB = CompletableDeferred<Unit>().also { cleanupReleases += it }
        val aResumed = AtomicBoolean(false)
        val bResumed = AtomicBoolean(false)
        beforeToggleWriteLockForTest = {
            when (pausedCount.incrementAndGet()) {
                1 -> {
                    aPaused.complete(Unit)
                    releaseA.await()
                    aResumed.set(true)
                }
                2 -> {
                    bPaused.complete(Unit)
                    releaseB.await()
                    bResumed.set(true)
                }
                else -> Unit
            }
        }

        val controllerA = launchActivity(prefsA)
        click(controllerA, "ENCAIXE_LIGADO")
        awaitCondition(controllerA, "A deve pausar") { aPaused.isCompleted }
        destroyController(controllerA)

        val controllerB = launchActivity(prefsB)
        click(controllerB, "ENCAIXE_LIGADO")
        awaitCondition(controllerB, "B deve pausar") { bPaused.isCompleted }
        destroyController(controllerB)
        assertEquals(2, pendingEncaixeToggleWritesForTest())

        val controllerC = launchActivity(prefsC)
        click(controllerC, "ENCAIXE_LIGADO")
        awaitCondition(controllerC, "1º commit de C (false) deve concluir") {
            prefsC.commitCalls.get() == 1 && "ENCAIXE_DESLIGADO" in texts(controllerC.get())
        }
        click(controllerC, "ENCAIXE_DESLIGADO")
        awaitCondition(controllerC, "2º commit de C (true) deve concluir") {
            prefsC.commitCalls.get() == 2 &&
                pendingEncaixeToggleWritesForTest() == 2 &&
                "ENCAIXE_LIGADO" in texts(controllerC.get())
        }

        releaseB.complete(Unit)
        awaitCondition(controllerC, "B deve concluir") {
            bResumed.get() && pendingEncaixeToggleWritesForTest() == 1
        }
        releaseA.complete(Unit)
        awaitCondition(controllerC, "A deve concluir") {
            aResumed.get() && pendingEncaixeToggleWritesForTest() == 0
        }

        assertEquals(0, prefsA.commitCalls.get())
        assertEquals(0, prefsB.commitCalls.get())
        assertEquals(listOf(false, true), prefsC.committedValues.toList())
        assertFalse(prefsA.commitOnMainThread.get())
        assertFalse(prefsB.commitOnMainThread.get())
        assertFalse(prefsC.commitOnMainThread.get())
        assertTrue(permitirEncaixe(appContext))
        assertTrue(
            "ENCAIXE_LIGADO" in texts(controllerC.get()) && "ENCAIXE_DESLIGADO" !in texts(controllerC.get()),
        )
    }
}
