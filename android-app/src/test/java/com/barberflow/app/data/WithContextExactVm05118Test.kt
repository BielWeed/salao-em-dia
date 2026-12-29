package com.barberflow.app.data

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Garante que [withContextExactVm] preserva a instancia exata de [VirtualMachineError] ao cruzar
 * fronteiras de despacho, mantem propagacao de [CancellationException] e excecoes comuns, e trata
 * retornos anulaveis e nao-anulaveis sem perda.
 */
class WithContextExactVm05118Test {

    @Test(timeout = 30_000)
    fun `outOfMemoryError em Dispatchers IO com NonCancellable preserva instancia exata`() =
        runBlocking {
            val boom = OutOfMemoryError("oom-io-noncancellable")
            try {
                withContextExactVm<Unit>(Dispatchers.IO + NonCancellable) {
                    throw boom
                }
                fail("Era esperado OutOfMemoryError")
            } catch (thrown: OutOfMemoryError) {
                assertSame(boom, thrown)
            }
        }

    @Test(timeout = 30_000)
    fun `outOfMemoryError em Dispatchers IO preserva instancia exata`() = runBlocking {
        val boom = OutOfMemoryError("oom-io")
        try {
            withContextExactVm<Unit>(Dispatchers.IO) {
                throw boom
            }
            fail("Era esperado OutOfMemoryError")
        } catch (thrown: OutOfMemoryError) {
            assertSame(boom, thrown)
        }
    }

    @Test(timeout = 30_000)
    fun `stackOverflowError em Dispatchers IO preserva instancia exata`() = runBlocking {
        val boom = StackOverflowError("so-io")
        try {
            withContextExactVm<Unit>(Dispatchers.IO) {
                throw boom
            }
            fail("Era esperado StackOverflowError")
        } catch (thrown: StackOverflowError) {
            assertSame(boom, thrown)
        }
    }

    @Test(timeout = 30_000)
    fun `cancellationException e illegalStateException continuam propagando`() = runBlocking {
        val cancel = CancellationException("cancel-explicito")
        try {
            withContextExactVm<Unit>(Dispatchers.IO) {
                throw cancel
            }
            fail("Era esperado CancellationException")
        } catch (thrown: CancellationException) {
            assertEquals(cancel.message, thrown.message)
        }

        val illegal = IllegalStateException("estado-invalido")
        try {
            withContextExactVm<Unit>(Dispatchers.IO) {
                throw illegal
            }
            fail("Era esperado IllegalStateException")
        } catch (thrown: IllegalStateException) {
            assertEquals(illegal.message, thrown.message)
        }

        val blockRan = AtomicBoolean(false)
        val caught = AtomicReference<Throwable?>(null)
        val preCancelledJob = launch {
            cancel()
            try {
                withContextExactVm<Unit>(Dispatchers.IO) {
                    blockRan.set(true)
                }
            } catch (thrown: Throwable) {
                caught.set(thrown)
            }
        }
        preCancelledJob.join()
        assertFalse("Bloco nao devia rodar com corrotina cancelada", blockRan.get())
        assertTrue(
            "Era esperado CancellationException, veio: ${caught.get()}",
            caught.get() is CancellationException,
        )
    }

    @Test(timeout = 30_000)
    fun `cancellationException nao mascara virtualMachineError se ambos ocorrerem`() =
        runBlocking {
            val boom = OutOfMemoryError("oom-com-cancelamento")
            val entered = CompletableDeferred<Unit>()
            val neverComplete = CompletableDeferred<Unit>()
            val returned = AtomicBoolean(false)
            val caught = AtomicReference<Throwable?>(null)
            val job = launch {
                try {
                    withContextExactVm<Unit>(Dispatchers.IO) {
                        entered.complete(Unit)
                        try {
                            neverComplete.await()
                        } catch (_: CancellationException) {
                            throw boom
                        }
                    }
                    returned.set(true)
                } catch (thrown: Throwable) {
                    caught.set(thrown)
                }
            }
            entered.await()
            job.cancel()
            job.join()
            assertFalse("withContextExactVm nao deveria retornar normalmente", returned.get())
            assertSame(boom, caught.get())
        }

    @Test(timeout = 30_000)
    fun `retorno anulavel e nao anulavel funcionam normalmente`() = runBlocking {
        val nullableNull: String? = withContextExactVm<String?>(Dispatchers.IO) { null }
        assertNull(nullableNull)

        val nullableValue: String? = withContextExactVm<String?>(Dispatchers.IO) { "valor" }
        assertEquals("valor", nullableValue)

        val nonNullString: String = withContextExactVm(Dispatchers.IO) { "ok" }
        assertEquals("ok", nonNullString)

        val nonNullInt: Int = withContextExactVm(Dispatchers.IO + NonCancellable) { 42 }
        assertEquals(42, nonNullInt)
    }
}
