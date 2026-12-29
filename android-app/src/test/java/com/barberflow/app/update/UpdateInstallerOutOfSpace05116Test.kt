package com.barberflow.app.update

import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateInstallerOutOfSpace05116Test {
    private fun assertStorageFull(error: Throwable) {
        assertTrue(
            "Esperava isOutOfSpaceError == true para ${error::class.java.simpleName}(${error.message})",
            isOutOfSpaceError(error),
        )
        assertEquals(UpdateFailureReason.STORAGE_FULL, classifyInstallException(error))
    }

    private fun assertInstallFailed(error: Throwable) {
        assertFalse(
            "Esperava isOutOfSpaceError == false para ${error::class.java.simpleName}(${error.message})",
            isOutOfSpaceError(error),
        )
        assertEquals(UpdateFailureReason.INSTALL_FAILED, classifyInstallException(error))
    }

    @Test(timeout = 30_000)
    fun `allocate bytes out of space IOException messages classify as STORAGE_FULL`() {
        assertStorageFull(IOException("Failed to allocate 52428800 because only 0 allocatable"))
        assertStorageFull(IOException("Failed to allocate 52428800 because only 10485760 allocatable"))
        assertStorageFull(IOException("FAILED TO ALLOCATE -1 BECAUSE ONLY 0 ALLOCATABLE"))
    }

    @Test(timeout = 30_000)
    fun `allocate bytes out of space matches nested and direct RuntimeException`() {
        assertStorageFull(
            RuntimeException("binder unwrap", IOException("Failed to allocate 100 because only 0 allocatable")),
        )
        assertStorageFull(RuntimeException("Failed to allocate 100 because only 0 allocatable"))
    }

    @Test(timeout = 30_000)
    fun `INSTALL_FAILED_INSUFFICIENT_STORAGE matches on IOException and non-IOException`() {
        assertStorageFull(IOException("Session failed: INSTALL_FAILED_INSUFFICIENT_STORAGE"))
        assertStorageFull(IllegalStateException("INSTALL_FAILED_INSUFFICIENT_STORAGE"))
    }

    @Test(timeout = 30_000)
    fun `regression - requested internal only not enough space IOException stays STORAGE_FULL`() {
        assertStorageFull(IOException("Requested internal only, but not enough space"))
        assertStorageFull(IOException("ENOSPC"))
        assertStorageFull(IOException("No space left on device"))
    }

    @Test(timeout = 30_000)
    fun `suppressed allocate bytes error and suppressed ENOSPC classify as STORAGE_FULL`() {
        assertStorageFull(
            IOException("stream abort").apply {
                addSuppressed(IOException("Failed to allocate 1024 because only 0 allocatable"))
            },
        )
        assertStorageFull(
            IOException("close failed").apply {
                addSuppressed(ErrnoException("write", OsConstants.ENOSPC))
            },
        )
        assertStorageFull(
            RuntimeException("wrapper").apply {
                initCause(
                    IOException("cause").apply {
                        addSuppressed(
                            IllegalStateException("nested suppressed").apply {
                                initCause(ErrnoException("fsync", OsConstants.ENOSPC))
                            },
                        )
                    },
                )
            },
        )
    }

    @Test(timeout = 30_000)
    fun `ART OOM and partial allocate messages do not trigger false positive`() {
        assertInstallFailed(IOException("Failed to allocate a 1048588 byte allocation with 524288 free bytes"))
        assertInstallFailed(IOException("Failed to allocate memory"))
        assertInstallFailed(IOException("allocatable quota unknown"))
        assertInstallFailed(IOException("xFailed to allocate 10 because only 0 allocatable"))
        assertInstallFailed(IOException("Failed to allocate 10 because only 0 allocatablebytes"))
    }

    @Test(timeout = 30_000)
    fun `generic space strings outside IOException and non-ENOSPC errno stay INSTALL_FAILED`() {
        assertInstallFailed(IllegalStateException("not enough space in layout"))
        assertInstallFailed(IllegalStateException("ENOSPC"))
        assertInstallFailed(IllegalStateException("no space left on device"))
        assertInstallFailed(IOException("pipe quebrado", ErrnoException("write", OsConstants.EPIPE)))
    }

    @Test(timeout = 30_000)
    fun `cause and suppressed cycle without ENOSPC terminates cleanly as INSTALL_FAILED`() {
        val rootCauseFirst = IOException("root-cause-first")
        val childCauseFirst = IOException("child-cause-first")
        rootCauseFirst.initCause(childCauseFirst)
        childCauseFirst.addSuppressed(rootCauseFirst)
        assertInstallFailed(rootCauseFirst)

        val rootSuppressedFirst = IOException("root-suppressed-first")
        val childSuppressedFirst = IOException("child-suppressed-first")
        rootSuppressedFirst.addSuppressed(childSuppressedFirst)
        childSuppressedFirst.initCause(rootSuppressedFirst)
        assertInstallFailed(rootSuppressedFirst)
    }

    @Test(timeout = 30_000)
    fun `cause and suppressed cycle still reaches ENOSPC or allocate message after back-edge`() {
        val rootCauseFirst = IOException("root-cause-first")
        val childCauseFirst = IOException("child-cause-first")
        rootCauseFirst.initCause(childCauseFirst)
        childCauseFirst.addSuppressed(rootCauseFirst)
        childCauseFirst.addSuppressed(ErrnoException("write", OsConstants.ENOSPC))
        assertStorageFull(rootCauseFirst)

        val rootSuppressedFirst = IOException("root-suppressed-first")
        val childSuppressedFirst = IOException("child-suppressed-first")
        rootSuppressedFirst.addSuppressed(childSuppressedFirst)
        childSuppressedFirst.initCause(rootSuppressedFirst)
        childSuppressedFirst.addSuppressed(IOException("Failed to allocate 64 because only 0 allocatable"))
        assertStorageFull(rootSuppressedFirst)
    }

    @Test(timeout = 30_000)
    fun `deep cause chain traverses iteratively without StackOverflowError`() {
        val deepNoSpace: Throwable = ErrnoException("write", OsConstants.ENOSPC)
        var headWithEnospc: Throwable = deepNoSpace
        repeat(5_000) {
            headWithEnospc = RuntimeException("layer", headWithEnospc)
        }
        assertStorageFull(headWithEnospc)

        var headWithoutEnospc: Throwable = IOException("pipe quebrado")
        repeat(5_000) {
            headWithoutEnospc = RuntimeException("layer", headWithoutEnospc)
        }
        assertInstallFailed(headWithoutEnospc)
    }
}
