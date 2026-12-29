package com.barberflow.app.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.clientesconversas.AVISO_DESFAZER_MS
import com.barberflow.app.clientesconversas.AvisoDesfazer
import com.barberflow.app.clientesconversas.FabOuAvisoDesfazer
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.instalacao.EtapaInstalacao
import com.barberflow.app.instalacao.rememberEtapasPendentes
import com.barberflow.app.messaging.RobotStatusPollState
import com.barberflow.app.messaging.rememberRobotStatusSamples
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Garante que os 4 `delay(...)` do lote 05115 rodam sob `Dispatchers.Main.immediate`,
 * acordando imediatamente com `ShadowLooper.idleFor(...)` sem esperar tempo de parede.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class UiDelaysMainImmediate05115Test : ClientesHarness() {
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        ActivationRuntime.resetForTest()
    }

    @After
    fun limparRecursos() {
        fechaHarness()
        db?.close()
        db = null
        ActivationRuntime.resetForTest()
    }

    private fun openInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }
    }

    private fun countingMessagingPrefsContext(
        base: Context,
        calls: AtomicInteger,
        secondRead: CountDownLatch,
        failFirstRead: Boolean,
        failFromSecondRead: AtomicBoolean = AtomicBoolean(failFirstRead),
        firstTickAnchorNanos: AtomicLong = AtomicLong(0L),
        secondCallNanos: AtomicLong = AtomicLong(0L),
        recordPowerServiceAnchor: Boolean = false,
    ): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            if (name == "messaging_safety") {
                val n = calls.incrementAndGet()
                if (n == 1 && !recordPowerServiceAnchor) {
                    firstTickAnchorNanos.compareAndSet(0L, System.nanoTime())
                }
                if (n == 2) {
                    secondCallNanos.compareAndSet(0L, System.nanoTime())
                    secondRead.countDown()
                }
                val shouldFail = if (n == 1) failFirstRead else failFromSecondRead.get()
                if (shouldFail) throw IllegalStateException("falha controlada $n")
            }
            return super.getSharedPreferences(name, mode)
        }

        override fun getSystemService(name: String): Any? {
            if (recordPowerServiceAnchor && name == Context.POWER_SERVICE && calls.get() == 1) {
                firstTickAnchorNanos.compareAndSet(0L, System.nanoTime())
            }
            return super.getSystemService(name)
        }
    }

    private fun assertSecondReadBeforeDefaultExecutorDeadline(
        label: String,
        secondRead: CountDownLatch,
        firstTickAnchorNanos: AtomicLong,
        secondCallNanos: AtomicLong,
        calls: AtomicInteger,
    ) {
        val anchorNanos = firstTickAnchorNanos.get()
        assertTrue("$label: âncora do 1º tick não foi registrada", anchorNanos > 0L)
        // Sem Main.immediate, o delay(1500) no DefaultExecutor só pode acordar em >= anchorNanos + 1_500 ms.
        // Usar janela até anchorNanos + 1_200 ms dá margem maior ao Dispatchers.IO no CI (~1_195 ms livres)
        // e preserva 300 ms de folga contra falso-positivo do DefaultExecutor.
        val maxWindowNanos = TimeUnit.MILLISECONDS.toNanos(1_200L)
        val remainingNanos = (maxWindowNanos - (System.nanoTime() - anchorNanos)).coerceAtLeast(0L)
        val arrived = secondRead.await(remainingNanos, TimeUnit.NANOSECONDS)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(
            (secondCallNanos.get().takeIf { it > 0L } ?: System.nanoTime()) - anchorNanos,
        )
        assertTrue(
            "$label deve iniciar a 2ª leitura logo após idleFor(1_500ms) e antes do DefaultExecutor " +
                "(elapsed=${elapsedMs}ms, calls=${calls.get()})",
            arrived && elapsedMs < 1_200L,
        )
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayoutLocal() {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRootForTest(it) }.forEach {
            it.measureAndLayoutForTest()
        }
    }

    private fun awaitWithoutAdvancingClock(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 500) {
            shadowOf(Looper.getMainLooper()).idle()
            flushPendingLayoutLocal()
            Thread.sleep(10)
        }
        assertTrue(description, condition())
    }

    @Test(timeout = 30_000)
    fun `OnboardingPanel polling wakes immediately under ShadowLooper idleFor`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val database = openInMemoryDb()
        val calls = AtomicInteger(0)
        val secondRead = CountDownLatch(1)
        val firstTickAnchorNanos = AtomicLong(0L)
        val secondCallNanos = AtomicLong(0L)
        val countingContext = countingMessagingPrefsContext(
            base = base,
            calls = calls,
            secondRead = secondRead,
            failFirstRead = true,
            firstTickAnchorNanos = firstTickAnchorNanos,
            secondCallNanos = secondCallNanos,
        )
        val expectedError = "Não foi possível verificar a ativação e o estado do robô."

        mostrar {
            CompositionLocalProvider(LocalContext provides countingContext) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OnboardingPanel(
                        db = database,
                        onNavigate = {},
                        onOpenBarbearia = {},
                        onFinish = {},
                    )
                }
            }
        }

        awaitWithoutAdvancingClock("esperava 1ª leitura do OnboardingPanel concluir; textos=${texts()}") {
            calls.get() == 1 && texts().contains(expectedError)
        }

        // Antes de completar 1,5 s virtuais, o polling não pode disparar novamente.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("OnboardingPanel não deve reler antes de 1,5 s", 1, calls.get())

        // Completando 1,5 s virtuais (+100 ms de folga), o delay acorda sem esperar tempo de parede.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200L))
        shadowOf(Looper.getMainLooper()).idle()
        assertSecondReadBeforeDefaultExecutorDeadline(
            label = "OnboardingPanel",
            secondRead = secondRead,
            firstTickAnchorNanos = firstTickAnchorNanos,
            secondCallNanos = secondCallNanos,
            calls = calls,
        )
    }

    @Test(timeout = 30_000)
    fun `FabOuAvisoDesfazer default delay wakes immediately under ShadowLooper idleFor`() {
        var sumiu = 0

        mostrar {
            FabOuAvisoDesfazer(
                aviso = "Bruno Lima bloqueado.",
                onDesfazer = {},
                onSumir = { sumiu++ },
                fab = {},
            )
        }

        assertEquals(0, sumiu)
        // mostrar() já roda settle() (300 ms virtuais); +9_000 ms fica em 9_300 ms < 10_000 ms.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AVISO_DESFAZER_MS - 1_000L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("FabOuAvisoDesfazer não deve sumir antes de 10 s", 0, sumiu)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("FabOuAvisoDesfazer default deve acordar sob idleFor(10 s)", 1, sumiu)
    }

    @Test(timeout = 30_000)
    fun `AvisoDesfazer default delay wakes immediately under ShadowLooper idleFor and cancels when ocupado becomes true`() {
        var ocupado by mutableStateOf(false)
        var sumiu = 0

        mostrar {
            AvisoDesfazer(
                mensagem = "Bruno Lima bloqueado.",
                onDesfazer = {},
                onSumir = { sumiu++ },
                ocupado = ocupado,
            )
        }

        assertEquals(0, sumiu)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5_000L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, sumiu)

        // Entrar em ocupado cancela o delay agendado no Main.immediate e impede o fechamento após 10 s.
        ocupado = true
        settle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(6_000L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("AvisoDesfazer ocupado não deve sumir", 0, sumiu)

        // Sair de ocupado reinicia um novo delay completo de 10 s no Main.immediate.
        ocupado = false
        settle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AVISO_DESFAZER_MS - 1_000L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("AvisoDesfazer deve esperar os 10 s inteiros após sair de ocupado", 0, sumiu)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("AvisoDesfazer default deve acordar sob idleFor(10 s)", 1, sumiu)
    }

    @Test(timeout = 30_000)
    fun `rememberEtapasPendentes polling wakes immediately under ShadowLooper idleFor`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val calls = AtomicInteger(0)
        val secondRead = CountDownLatch(1)
        val firstTickAnchorNanos = AtomicLong(0L)
        val secondCallNanos = AtomicLong(0L)
        val countingContext = countingMessagingPrefsContext(
            base = base,
            calls = calls,
            secondRead = secondRead,
            failFirstRead = false,
            failFromSecondRead = AtomicBoolean(true),
            firstTickAnchorNanos = firstTickAnchorNanos,
            secondCallNanos = secondCallNanos,
            recordPowerServiceAnchor = true,
        )
        val observed = AtomicReference<List<EtapaInstalacao>?>(null)

        mostrar {
            CompositionLocalProvider(LocalContext provides countingContext) {
                observed.set(rememberEtapasPendentes())
            }
        }

        awaitWithoutAdvancingClock("esperava 1ª leitura de rememberEtapasPendentes concluir") {
            calls.get() == 1 && observed.get() != null
        }

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("rememberEtapasPendentes não deve reler antes de 1,5 s", 1, calls.get())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200L))
        shadowOf(Looper.getMainLooper()).idle()
        assertSecondReadBeforeDefaultExecutorDeadline(
            label = "rememberEtapasPendentes",
            secondRead = secondRead,
            firstTickAnchorNanos = firstTickAnchorNanos,
            secondCallNanos = secondCallNanos,
            calls = calls,
        )

        // A 2ª leitura falha antes de ActivationRuntime.get; drenar o retorno para null garante
        // que nenhuma thread de IO siga ativa antes de resetForTest() no teardown.
        awaitWithoutAdvancingClock("esperava 2ª leitura de rememberEtapasPendentes encerrar") {
            observed.get() == null
        }
    }

    @Test(timeout = 30_000)
    fun `rememberRobotStatusSamples polling wakes immediately under ShadowLooper idleFor`() {
        val database = openInMemoryDb()
        val pollStateRef = AtomicReference<RobotStatusPollState?>(null)
        val latestTick = AtomicLong(0L)

        mostrar {
            val pollState = rememberRobotStatusSamples(database)
            pollStateRef.set(pollState)
            latestTick.set(pollState.sample.value.pollTick)
        }

        awaitWithoutAdvancingClock("esperava 1º poll de rememberRobotStatusSamples concluir") {
            latestTick.get() == 1L
        }
        val pollState = requireNotNull(pollStateRef.get())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("rememberRobotStatusSamples não deve iniciar o 2º poll antes de 1,5 s", 1L, pollState.currentStartedSeq())

        // startedSeq.incrementAndGet() roda na main thread logo após o delay(1500), sem depender de IO.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            "rememberRobotStatusSamples deve iniciar o 2º poll imediatamente após idleFor(1_500ms)",
            2L,
            pollState.currentStartedSeq(),
        )

        // Drena a 2ª leitura de IO antes de encerrar a Activity e fechar o banco em memória.
        awaitWithoutAdvancingClock("esperava 2º poll de rememberRobotStatusSamples concluir antes de fechar o banco") {
            latestTick.get() >= 2L
        }
    }
}
