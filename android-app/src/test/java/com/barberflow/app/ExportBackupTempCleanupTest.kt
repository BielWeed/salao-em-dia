package com.barberflow.app

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ServiceEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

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

    @Test(timeout = 30_000)
    fun `exportBackupToUri preserves supportsRestore false and IOException when caller is cancelled and skips commit on flush failure`() = runBlocking {
        withTimeout(15_000) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            val cacheDir = context.cacheDir.apply { mkdirs() }
            val outLimit = File(cacheDir, "dest-limit-${System.nanoTime()}.json")
            val outFlushFail = File(cacheDir, "dest-flush-${System.nanoTime()}.json")
            try {
                // 1) supportsRestore = false com cancelamento durante exportação: retorna false e chama onWriteCommitted(false) uma vez.
                val readingStarted = CompletableDeferred<Unit>()
                val allowFinish = CompletableDeferred<Unit>()
                val committedCalls = mutableListOf<Boolean>()
                var returnedSupportsRestore: Boolean? = null
                var caughtLimit: Throwable? = null
                val limitJob = launch(Dispatchers.Default) {
                    try {
                        returnedSupportsRestore = exportBackupToUri(
                            context = context,
                            db = db,
                            uri = Uri.fromFile(outLimit),
                            exportToStream = { output ->
                                readingStarted.complete(Unit)
                                allowFinish.await()
                                output.write("""{"big":true}""".toByteArray(Charsets.UTF_8))
                                LocalDataTransfer.ExportSummary(byteCount = 26_000_000L, restorableRecordCount = 61_000L, supportsRestore = false)
                            },
                            openOutputStream = { _, _ -> FileOutputStream(outLimit) },
                            deleteDocument = { _, _ -> error("sucesso não pode apagar o destino") },
                            onWriteCommitted = { committedCalls += it },
                        )
                    } catch (error: Throwable) {
                        caughtLimit = error
                    }
                }
                readingStarted.await()
                limitJob.cancel()
                allowFinish.complete(Unit)
                limitJob.join()
                assertTrue("não deveria trocar supportsRestore=false por cancelamento; erro=$caughtLimit", caughtLimit == null)
                assertEquals(false, returnedSupportsRestore)
                assertEquals(listOf(false), committedCalls)
                assertTrue(outLimit.length() > 0L)

                // 2) IOException em exportToStream com cancelamento do chamador: relança IOException e não chama onWriteCommitted.
                val ioStarted = CompletableDeferred<Unit>()
                val ioAllowFail = CompletableDeferred<Unit>()
                val ioCommitted = AtomicInteger(0)
                var caughtIo: Throwable? = null
                val ioJob = launch(Dispatchers.Default) {
                    try {
                        exportBackupToUri(
                            context = context,
                            db = db,
                            uri = Uri.fromFile(outFlushFail),
                            exportToStream = {
                                ioStarted.complete(Unit)
                                ioAllowFail.await()
                                throw IOException("falha de leitura")
                            },
                            openOutputStream = { _, _ -> error("não deve abrir destino") },
                            deleteDocument = { _, _ -> error("não deve apagar destino") },
                            onWriteCommitted = { ioCommitted.incrementAndGet() },
                        )
                    } catch (error: Throwable) {
                        caughtIo = error
                    }
                }
                ioStarted.await()
                ioJob.cancel()
                ioAllowFail.complete(Unit)
                ioJob.join()
                assertTrue("esperava IOException, veio $caughtIo", caughtIo is IOException)
                assertEquals(0, ioCommitted.get())

                // 3) Falha no flush do destino: apaga destino truncado e não chama onWriteCommitted.
                var deletedOnFlushFailure = false
                var flushCommitCount = 0
                var flushError: Throwable? = null
                try {
                    exportBackupToUri(
                        context = context,
                        db = db,
                        uri = Uri.fromFile(outFlushFail),
                        exportToStream = { output ->
                            output.write("{}".toByteArray(Charsets.UTF_8))
                            LocalDataTransfer.ExportSummary(byteCount = 2L, restorableRecordCount = 1L, supportsRestore = true)
                        },
                        openOutputStream = { _, _ ->
                            object : java.io.OutputStream() {
                                override fun write(b: Int) = Unit
                                override fun flush() = throw IOException("falha no flush")
                            }
                        },
                        deleteDocument = { _, _ ->
                            deletedOnFlushFailure = true
                            true
                        },
                        onWriteCommitted = { flushCommitCount += 1 },
                    )
                } catch (error: IOException) {
                    flushError = error
                }
                assertTrue(flushError is IOException)
                assertTrue(deletedOnFlushFailure)
                assertEquals(0, flushCommitCount)
            } finally {
                outLimit.delete()
                outFlushFail.delete()
                db.close()
            }
        }
    }
}
