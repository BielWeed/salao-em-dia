package com.barberflow.app.testing

import android.content.Context
import android.database.CursorWindow
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.pluginapi.NativeRuntimeLoader
import org.robolectric.util.inject.Injector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class SerializedNativeRuntimeLoaderTest {
    @Test(timeout = 30_000)
    fun serviceProviderResolvesSerializedNativeRuntimeLoader() {
        val loader = Injector.Builder(CursorWindow::class.java.classLoader)
            .build()
            .getInstance(NativeRuntimeLoader::class.java)

        assertEquals(SerializedNativeRuntimeLoader::class.java, loader.javaClass)
    }

    @Test(timeout = 30_000)
    fun opensSqliteWithPendingDiskIoWork() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val started = CountDownLatch(1)
        ArchTaskExecutor.getInstance().executeOnDiskIO {
            started.countDown()
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        assertTrue("trabalho em diskIO deveria iniciar", started.await(5, TimeUnit.SECONDS))

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            assertTrue(db.openHelper.writableDatabase.isOpen)
        } finally {
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun opensSqliteCleanlyInNextFreshSandbox() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            assertTrue(db.openHelper.writableDatabase.isOpen)
        } finally {
            db.close()
        }
    }
}
