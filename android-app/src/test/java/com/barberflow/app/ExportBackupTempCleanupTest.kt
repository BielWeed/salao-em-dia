package com.barberflow.app

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ServiceEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExportBackupTempCleanupTest {

    @Test(timeout = 30_000)
    fun `exportBackupToUri purges stale orphan export temps before creating a new temp and preserves recent or unrelated entries`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val cacheDir = context.cacheDir.apply { mkdirs() }
        // Arredondado ao segundo para evitar truncamento de mtime em sistemas de arquivos com granularidade de 1s.
        val nowMs = (System.currentTimeMillis() / 1_000L) * 1_000L

        val staleOrphan = File.createTempFile("barber-flow-export-", ".json.tmp", cacheDir)
        val recentTemp = File.createTempFile("barber-flow-export-", ".json.tmp", cacheDir)
        val boundaryTemp = File.createTempFile("barber-flow-export-", ".json.tmp", cacheDir)
        val unrelatedPrefix = File(cacheDir, "other-export-${System.nanoTime()}.json.tmp")
        val unrelatedSuffix = File(cacheDir, "barber-flow-export-${System.nanoTime()}.json")
        val samePatternDir = File(cacheDir, "barber-flow-export-dir-${System.nanoTime()}.json.tmp")
        val outFile = File(cacheDir, "dest-export-${System.nanoTime()}.json")

        try {
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            db.dao().saveClient(ClientEntity("client", "Cliente Teste", "+5511999999999"))

            staleOrphan.writeText("""{"orphan":"old"}""", Charsets.UTF_8)
            recentTemp.writeText("""{"orphan":"recent"}""", Charsets.UTF_8)
            boundaryTemp.writeText("""{"orphan":"boundary"}""", Charsets.UTF_8)
            unrelatedPrefix.writeText("keep-prefix", Charsets.UTF_8)
            unrelatedSuffix.writeText("keep-suffix", Charsets.UTF_8)
            assertTrue(samePatternDir.mkdir())

            assertTrue(staleOrphan.setLastModified(nowMs - EXPORT_TEMP_MAX_AGE_MS - 60_000L))
            assertTrue(recentTemp.setLastModified(nowMs - 5 * 60_000L))
            assertTrue(boundaryTemp.setLastModified(nowMs - EXPORT_TEMP_MAX_AGE_MS))
            assertTrue(unrelatedPrefix.setLastModified(nowMs - 3 * EXPORT_TEMP_MAX_AGE_MS))
            assertTrue(unrelatedSuffix.setLastModified(nowMs - 3 * EXPORT_TEMP_MAX_AGE_MS))
            assertTrue(samePatternDir.setLastModified(nowMs - 3 * EXPORT_TEMP_MAX_AGE_MS))

            var staleStillPresentDuringExport = true
            var recentStillPresentDuringExport = false
            val supportsRestore = exportBackupToUri(
                context = context,
                db = db,
                uri = Uri.fromFile(outFile),
                exportToStream = { output ->
                    staleStillPresentDuringExport = staleOrphan.exists()
                    recentStillPresentDuringExport = recentTemp.exists()
                    LocalDataTransfer(db).exportToStream(output, context)
                },
                openOutputStream = { _, _ -> FileOutputStream(outFile) },
                deleteDocument = { _, _ -> error("sucesso não pode apagar o destino") },
                now = { nowMs },
            )

            assertTrue(supportsRestore)
            assertFalse("Temporário órfão antigo deve ser apagado antes de exportar", staleStillPresentDuringExport)
            assertTrue("Temporário recente deve permanecer durante a nova exportação", recentStillPresentDuringExport)
            assertFalse("Temporário órfão antigo (>1h) deve ter sumido", staleOrphan.exists())
            assertTrue("Temporário recente (<1h) deve continuar existindo", recentTemp.exists())
            assertTrue("Temporário exatamente no limite de 1h deve continuar existindo", boundaryTemp.exists())
            assertTrue("Arquivo antigo com outro prefixo deve continuar existindo", unrelatedPrefix.exists())
            assertTrue("Arquivo antigo sem sufixo .json.tmp deve continuar existindo", unrelatedSuffix.exists())
            assertTrue("Diretório com o mesmo padrão não deve ser apagado", samePatternDir.exists())

            val parsed = JSONObject(outFile.readText(Charsets.UTF_8))
            assertEquals("Salão em Dia", parsed.getString("application"))
            assertEquals("Cliente Teste", parsed.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).getString("name"))
        } finally {
            staleOrphan.delete()
            recentTemp.delete()
            boundaryTemp.delete()
            unrelatedPrefix.delete()
            unrelatedSuffix.delete()
            samePatternDir.delete()
            outFile.delete()
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun `exportBackupToUri default clock removes two-hour-old orphan and keeps fresh temp`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val cacheDir = context.cacheDir.apply { mkdirs() }
        val twoHoursAgoMs = ((System.currentTimeMillis() - 2 * EXPORT_TEMP_MAX_AGE_MS) / 1_000L) * 1_000L

        val oldOrphan = File.createTempFile("barber-flow-export-", ".json.tmp", cacheDir)
        val freshTemp = File.createTempFile("barber-flow-export-", ".json.tmp", cacheDir)
        val outFile = File(cacheDir, "dest-default-clock-${System.nanoTime()}.json")

        try {
            oldOrphan.writeText("""{"stale":true}""", Charsets.UTF_8)
            freshTemp.writeText("""{"fresh":true}""", Charsets.UTF_8)
            assertTrue(oldOrphan.setLastModified(twoHoursAgoMs))

            val supportsRestore = exportBackupToUri(
                context = context,
                db = db,
                uri = Uri.fromFile(outFile),
                openOutputStream = { _, _ -> FileOutputStream(outFile) },
                deleteDocument = { _, _ -> error("sucesso não pode apagar o destino") },
            )

            assertTrue(supportsRestore)
            assertFalse("Órfão de 2 horas atrás deve sumir com o relógio padrão", oldOrphan.exists())
            assertTrue("Temporário recém-criado deve permanecer com o relógio padrão", freshTemp.exists())
        } finally {
            oldOrphan.delete()
            freshTemp.delete()
            outFile.delete()
            db.close()
        }
    }
}
