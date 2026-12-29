package com.barberflow.app.update

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.BadParcelableException
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateInstallReceiverSafety05113Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.selfUpdateEnabled = { true }
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        UpdateRuntime.resetForTest()
        ShadowLog.clear()
    }

    private fun newPendingResult(): BroadcastReceiver.PendingResult {
        val ctor = BroadcastReceiver.PendingResult::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            String::class.java,
            Bundle::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            IBinder::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        return ctor.newInstance(0, null, null, 0, false, false, null, 0, 0)
    }

    private fun attachPendingResult(receiver: BroadcastReceiver, pending: BroadcastReceiver.PendingResult) {
        val setter = BroadcastReceiver::class.java.getDeclaredMethod(
            "setPendingResult",
            BroadcastReceiver.PendingResult::class.java,
        )
        setter.isAccessible = true
        setter.invoke(receiver, pending)
    }

    private fun isPendingFinished(pending: BroadcastReceiver.PendingResult): Boolean {
        val shadow = shadowOf(pending)
        val future = shadow.javaClass.getMethod("getFuture").invoke(shadow) as Future<*>
        return future.isDone
    }

    private class CorruptedExtraIntent(
        action: String,
        private val failure: RuntimeException,
    ) : Intent(action) {
        override fun getIntExtra(name: String?, defaultValue: Int): Int = throw failure
    }

    @Test(timeout = 30_000)
    fun `onReceive handles eventListener IllegalStateException without throwing logs only simpleName and finishes pending once`() {
        UpdateInstaller.setEventListener {
            throw IllegalStateException("segredo-11999999999-maria")
        }
        val receiver = UpdateInstallReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)

        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 513)
            putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.513"))
        }

        receiver.onReceive(app, broadcast)

        assertTrue(shadowOf(receiver).wentAsync())
        assertTrue("pending.finish() deve rodar ao concluir com falha no listener", isPendingFinished(pending))
        val logs = ShadowLog.getLogsForTag("BarberFlow")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertEquals("update install receiver: IllegalStateException", logs.single().msg)
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("segredo") || msg.contains("11999999999") || msg.contains("maria")
            },
        )
    }

    @Test(timeout = 30_000)
    fun `onReceive handles BadParcelableException from corrupted intent extras without throwing and finishes pending once`() {
        val receiver = UpdateInstallReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        val broken = CorruptedExtraIntent(
            UpdateInstaller.ACTION_INSTALL_RESULT,
            BadParcelableException("segredo-extra-corrompido"),
        )

        receiver.onReceive(app, broken)

        assertTrue(shadowOf(receiver).wentAsync())
        assertTrue("pending.finish() deve rodar em BadParcelableException", isPendingFinished(pending))
        val logs = ShadowLog.getLogsForTag("BarberFlow")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertEquals("update install receiver: BadParcelableException", logs.single().msg)
        assertFalse(logs.single().msg.orEmpty().contains("segredo"))
    }

    @Test(timeout = 30_000)
    fun `onReceive handles RejectedExecutionException before and after running task and finishes pending exactly once`() {
        // 1) Falha síncrona antes de executar a tarefa.
        UpdateInstaller.receiverBackground = {
            throw RejectedExecutionException("segredo-executor-saturado")
        }
        val syncReceiver = UpdateInstallReceiver()
        val syncPending = newPendingResult()
        attachPendingResult(syncReceiver, syncPending)

        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 514)
        }

        syncReceiver.onReceive(app, broadcast)

        assertTrue(shadowOf(syncReceiver).wentAsync())
        assertTrue("pending.finish() deve rodar em RejectedExecutionException", isPendingFinished(syncPending))
        val syncLogs = ShadowLog.getLogsForTag("BarberFlow")
        assertEquals(1, syncLogs.size)
        assertEquals(Log.WARN, syncLogs.single().type)
        assertEquals("update install receiver: RejectedExecutionException", syncLogs.single().msg)
        assertFalse(syncLogs.single().msg.orEmpty().contains("segredo"))

        // 2) Tarefa roda e depois receiverBackground lança RejectedExecutionException: não pode chamar finish() duas vezes.
        ShadowLog.clear()
        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }
        var taskRan = false
        UpdateInstaller.receiverBackground = { task ->
            task()
            taskRan = true
            throw RejectedExecutionException("segredo-apos-execucao")
        }
        val afterRunReceiver = UpdateInstallReceiver()
        val afterRunPending = newPendingResult()
        attachPendingResult(afterRunReceiver, afterRunPending)

        afterRunReceiver.onReceive(app, broadcast)

        assertTrue(taskRan)
        assertEquals(listOf(InstallCallbackEvent.Succeeded(514)), events)
        assertTrue(shadowOf(afterRunReceiver).wentAsync())
        assertTrue(
            "se finish() rodasse duas vezes ShadowBroadcastPendingResult lançaria Broadcast already finished",
            isPendingFinished(afterRunPending),
        )
        val afterLogs = ShadowLog.getLogsForTag("BarberFlow")
        assertEquals(1, afterLogs.size)
        assertEquals(Log.WARN, afterLogs.single().type)
        assertEquals("update install receiver: RejectedExecutionException", afterLogs.single().msg)
        assertFalse(afterLogs.single().msg.orEmpty().contains("segredo"))

        // 3) Concorrência real entre thread de fundo concluindo task() e RejectedExecutionException no caller.
        ShadowLog.clear()
        val started = CountDownLatch(1)
        val workerError = AtomicReference<Throwable?>()
        val workerDone = AtomicBoolean(false)
        var worker: Thread? = null
        UpdateInstaller.receiverBackground = { task ->
            worker = Thread {
                try {
                    started.countDown()
                    task()
                } catch (t: Throwable) {
                    workerError.set(t)
                } finally {
                    workerDone.set(true)
                }
            }.also { it.start() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            throw RejectedExecutionException("segredo-corrida")
        }
        val raceReceiver = UpdateInstallReceiver()
        val racePending = newPendingResult()
        attachPendingResult(raceReceiver, racePending)

        raceReceiver.onReceive(app, broadcast)

        requireNotNull(worker).join(5_000L)
        assertTrue(workerDone.get())
        assertNull("thread de fundo não pode receber Broadcast already finished: ${workerError.get()}", workerError.get())
        assertTrue(isPendingFinished(racePending))
    }

    @Test(timeout = 30_000)
    fun `onReceive does not swallow Error and still finishes pending exactly once`() {
        val workerError = AssertionError("fatal-in-worker")
        UpdateInstaller.setEventListener { throw workerError }
        val workerReceiver = UpdateInstallReceiver()
        val workerPending = newPendingResult()
        attachPendingResult(workerReceiver, workerPending)
        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 515)
        }

        val thrownFromWorker = try {
            workerReceiver.onReceive(app, broadcast)
            null
        } catch (error: Throwable) {
            error
        }
        assertSame(workerError, thrownFromWorker)
        assertTrue(isPendingFinished(workerPending))

        val dispatchError = AssertionError("fatal-in-dispatch")
        UpdateInstaller.receiverBackground = { throw dispatchError }
        val dispatchReceiver = UpdateInstallReceiver()
        val dispatchPending = newPendingResult()
        attachPendingResult(dispatchReceiver, dispatchPending)

        val thrownFromDispatch = try {
            dispatchReceiver.onReceive(app, broadcast)
            null
        } catch (error: Throwable) {
            error
        }
        assertSame(dispatchError, thrownFromDispatch)
        assertTrue(isPendingFinished(dispatchPending))
    }
}
