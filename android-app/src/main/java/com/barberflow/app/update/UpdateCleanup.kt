package com.barberflow.app.update

import android.content.Context
import java.io.File

/**
 * Faxina da pasta `filesDir/updates/`:
 * remove arquivos `.part` de downloads interrompidos e APKs cuja versão seja menor ou igual à instalada,
 * preservando APKs de versões mais novas.
 */
object UpdateCleanup {
    const val UPDATES_DIR_NAME: String = "updates"

    fun updatesDir(context: Context): File = File(context.filesDir, UPDATES_DIR_NAME)

    fun cleanOldUpdates(
        updatesDir: File,
        installedVersionCode: Int,
        keepFutureVersionCodes: Set<Int>? = null,
    ): Int {
        if (!updatesDir.isDirectory) return 0
        val files = updatesDir.listFiles() ?: return 0
        var removed = 0
        val installed = installedVersionCode.toLong()
        val keepLongs = keepFutureVersionCodes?.map { it.toLong() }?.toSet()
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            val shouldDelete = when {
                name.endsWith(".part") -> true
                name.endsWith(".apk") -> {
                    val version = name.removeSuffix(".apk").toLongOrNull()
                    when {
                        version == null -> false
                        version <= installed -> true
                        keepLongs != null -> version !in keepLongs
                        else -> false
                    }
                }
                else -> false
            }
            if (shouldDelete && file.delete()) {
                removed += 1
            }
        }
        return removed
    }
}
