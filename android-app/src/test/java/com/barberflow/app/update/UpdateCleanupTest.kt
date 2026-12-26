package com.barberflow.app.update

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateCleanupTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test(timeout = 30_000)
    fun `deletes older equal and part files while preserving newer version apks`() {
        val updatesDir = tempFolder.newFolder("updates")
        val olderApk = File(updatesDir, "3.apk").apply { writeBytes(byteArrayOf(1)) }
        val equalApk = File(updatesDir, "5.apk").apply { writeBytes(byteArrayOf(2)) }
        val newerApk = File(updatesDir, "6.apk").apply { writeBytes(byteArrayOf(3)) }
        val muchNewerApk = File(updatesDir, "10.apk").apply { writeBytes(byteArrayOf(4)) }
        val olderPart = File(updatesDir, "4.apk.part").apply { writeBytes(byteArrayOf(5)) }
        val newerPart = File(updatesDir, "6.apk.part").apply { writeBytes(byteArrayOf(6)) }
        val strayPart = File(updatesDir, "tmp.part").apply { writeBytes(byteArrayOf(7)) }

        val removed = UpdateCleanup.cleanOldUpdates(updatesDir, installedVersionCode = 5)

        assertEquals(5, removed)
        assertFalse("versão menor deve ser apagada", olderApk.exists())
        assertFalse("versão igual à instalada deve ser apagada", equalApk.exists())
        assertFalse("arquivo .part antigo deve ser apagado", olderPart.exists())
        assertFalse("arquivo .part de versão maior deve ser apagado", newerPart.exists())
        assertFalse("qualquer .part deve ser apagado", strayPart.exists())
        assertTrue("APK de versão maior deve ser mantido", newerApk.exists())
        assertTrue("APK de versão bem maior deve ser mantido", muchNewerApk.exists())
    }

    @Test(timeout = 30_000)
    fun `missing updates directory is handled safely without creating it`() {
        val missing = File(tempFolder.root, "does-not-exist")
        assertEquals(0, UpdateCleanup.cleanOldUpdates(missing, installedVersionCode = 5))
        assertFalse(missing.exists())
    }

    @Test(timeout = 30_000)
    fun `cleanOldUpdates with keepFutureVersionCodes keeps cached future apk and deletes orphan future apks`() {
        val updatesDir = tempFolder.newFolder("updates")
        val olderApk = File(updatesDir, "4.apk").apply { writeBytes(byteArrayOf(1)) }
        val installedApk = File(updatesDir, "5.apk").apply { writeBytes(byteArrayOf(2)) }
        val orphanFutureApk = File(updatesDir, "6.apk").apply { writeBytes(byteArrayOf(3)) }
        val cachedFutureApk = File(updatesDir, "7.apk").apply { writeBytes(byteArrayOf(4)) }
        val activeSessionApk = File(updatesDir, "8.apk").apply { writeBytes(byteArrayOf(5)) }
        val strayPart = File(updatesDir, "7.apk.part").apply { writeBytes(byteArrayOf(6)) }
        val noteFile = File(updatesDir, "readme.txt").apply { writeText("keep") }

        val removed = UpdateCleanup.cleanOldUpdates(
            updatesDir = updatesDir,
            installedVersionCode = 5,
            keepFutureVersionCodes = setOf(7, 8),
        )

        assertEquals(4, removed)
        assertFalse(olderApk.exists())
        assertFalse(installedApk.exists())
        assertFalse("APK futuro órfão deve ser apagado", orphanFutureApk.exists())
        assertFalse(strayPart.exists())
        assertTrue("APK futuro válido em cache deve ser mantido", cachedFutureApk.exists())
        assertTrue("APK de sessão ativa deve ser mantido", activeSessionApk.exists())
        assertTrue("arquivo não-APK deve ser preservado", noteFile.exists())
    }

    @Test(timeout = 30_000)
    fun `cleanOldUpdates with empty keepFutureVersionCodes deletes all future apks while ignoring non-apk files`() {
        val updatesDir = tempFolder.newFolder("updates")
        val futureA = File(updatesDir, "6.apk").apply { writeBytes(byteArrayOf(1)) }
        val futureB = File(updatesDir, "9.apk").apply { writeBytes(byteArrayOf(2)) }
        val nonNumeric = File(updatesDir, "custom.apk").apply { writeBytes(byteArrayOf(3)) }

        val removed = UpdateCleanup.cleanOldUpdates(
            updatesDir = updatesDir,
            installedVersionCode = 5,
            keepFutureVersionCodes = emptySet(),
        )

        assertEquals(2, removed)
        assertFalse(futureA.exists())
        assertFalse(futureB.exists())
        assertTrue("APK com nome não numérico é ignorado", nonNumeric.exists())
    }
}
