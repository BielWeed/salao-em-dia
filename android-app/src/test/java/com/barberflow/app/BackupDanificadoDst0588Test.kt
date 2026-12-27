package com.barberflow.app

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.AgendaTimelineRow
import com.barberflow.app.agenda.AgendaViewMode
import com.barberflow.app.agenda.buildDayTimeline
import com.barberflow.app.agenda.filterAgendaAppointments
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class BackupDanificadoDst0588Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val renomearOriginal = BancoDanificado.renomear
    private var aberto: AppDatabase? = null

    @After
    fun limpar() {
        aberto?.close()
        aberto = null
        BancoDanificado.renomear = renomearOriginal
    }

    private class TrackingInputStream(
        private val delegate: InputStream,
        private val closeFailure: IOException? = null,
    ) : InputStream() {
        var closeCalls: Int = 0
            private set

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun close() {
            closeCalls += 1
            delegate.close()
            if (closeFailure != null) {
                throw closeFailure
            }
        }
    }

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun seedBackup(db: AppDatabase) {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Barbeiro", false))
        db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 1, 540, 1080))
        db.dao().saveTimeBlock(TimeBlockEntity("block", "barber", 5000, 8000, "Folga"))
        db.dao().insertAppointment(AppointmentEntity("booking", "client", "barber", "cut", 1000L, 2701000L, "CONFIRMED"))
        db.dao().saveSettings(BotSettingsEntity())
    }

    private fun semearArquivoBanco() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        try {
            db.dao().saveClient(ClientEntity("cli-1", "Cliente Inventado", "(11) 90000-1001"))
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        } finally {
            db.close()
        }
    }

    @Test
    fun `single UTF-8 BOM is accepted in readBackupStream validateBackupStream restoreStream and validateBackup`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val valid = transfer.exportJson()
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + valid.toByteArray(Charsets.UTF_8)

        assertEquals(valid, LocalDataTransfer.readBackupStream(ByteArrayInputStream(bomBytes)))
        transfer.validateBackup("\uFEFF$valid")
        transfer.validateBackupStream(ByteArrayInputStream(bomBytes))

        transfer.erase()
        assertTrue(db.dao().clients().first().isEmpty())

        transfer.restoreStream(ByteArrayInputStream(bomBytes))
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
        assertNotNull(db.dao().appointment("booking"))
    }

    @Test
    fun `double UTF-8 BOM is rejected and readBackupStream strips only one BOM`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val valid = transfer.exportJson()
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val doubleBomBytes = bom + bom + valid.toByteArray(Charsets.UTF_8)

        assertEquals("\uFEFF$valid", LocalDataTransfer.readBackupStream(ByteArrayInputStream(doubleBomBytes)))

        val fromValidate = runCatching {
            transfer.validateBackup("\uFEFF\uFEFF$valid")
        }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NOT_BARBER_FLOW, fromValidate?.error)

        val fromStream = runCatching {
            transfer.validateBackupStream(ByteArrayInputStream(doubleBomBytes))
        }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NOT_BARBER_FLOW, fromStream?.error)

        val fromRestore = runCatching {
            transfer.restoreStream(ByteArrayInputStream(doubleBomBytes))
        }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NOT_BARBER_FLOW, fromRestore?.error)

        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
    }

    @Test
    fun `BOM counts toward MAX_RESTORE_BYTES on raw byte streams`() = withDatabase { db ->
        val transfer = LocalDataTransfer(db)
        fun bomOverLimitStream(): InputStream = object : InputStream() {
            private val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
            private var emitted = 0L
            private val limit = LocalDataTransfer.MAX_RESTORE_BYTES.toLong() + 1L

            override fun read(): Int {
                if (emitted >= limit) return -1
                val value = if (emitted < bom.size) bom[emitted.toInt()].toInt() and 0xFF else ' '.code
                emitted += 1L
                return value
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (emitted >= limit) return -1
                val remaining = (limit - emitted).coerceAtMost(len.toLong()).toInt()
                var index = 0
                while (index < remaining && emitted < bom.size) {
                    b[off + index] = bom[emitted.toInt()]
                    emitted += 1L
                    index += 1
                }
                while (index < remaining) {
                    b[off + index] = ' '.code.toByte()
                    emitted += 1L
                    index += 1
                }
                return remaining
            }
        }

        val readErr = runCatching {
            LocalDataTransfer.readBackupStream(bomOverLimitStream())
        }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.FILE_TOO_LARGE, readErr?.error)

        val streamErr = runCatching {
            transfer.validateBackupStream(bomOverLimitStream())
        }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.FILE_TOO_LARGE, streamErr?.error)
    }

    @Test
    fun `validateBackupStream and restoreStream close input stream on success validation error OOM and close failure`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val validBytes = transfer.exportJson().toByteArray(Charsets.UTF_8)

        val okStream = TrackingInputStream(ByteArrayInputStream(validBytes))
        transfer.validateBackupStream(okStream)
        assertEquals(1, okStream.closeCalls)

        val corruptedStream = TrackingInputStream(ByteArrayInputStream("""{"application":"Salão em Dia",}""".toByteArray(Charsets.UTF_8)))
        val corruptedErr = runCatching { transfer.validateBackupStream(corruptedStream) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.CORRUPTED_DATA, corruptedErr?.error)
        assertEquals(1, corruptedStream.closeCalls)

        val foreignStream = TrackingInputStream(ByteArrayInputStream("""{"application":"Outro"}""".toByteArray(Charsets.UTF_8)))
        val foreignErr = runCatching { transfer.validateBackupStream(foreignStream) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NOT_BARBER_FLOW, foreignErr?.error)
        assertEquals(1, foreignStream.closeCalls)

        val oomStream = TrackingInputStream(
            object : InputStream() {
                override fun read(): Int = throw OutOfMemoryError("simulated OOM")
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw OutOfMemoryError("simulated OOM")
            },
        )
        val oomErr = runCatching { transfer.validateBackupStream(oomStream) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.OUT_OF_MEMORY, oomErr?.error)
        assertEquals(1, oomStream.closeCalls)

        val closeFailStream = TrackingInputStream(ByteArrayInputStream(validBytes), closeFailure = IOException("close error"))
        val closeFailErr = runCatching { transfer.validateBackupStream(closeFailStream) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.READ_FAILED, closeFailErr?.error)
        assertEquals(1, closeFailStream.closeCalls)

        val restoreOkStream = TrackingInputStream(ByteArrayInputStream(validBytes))
        transfer.restoreStream(restoreOkStream)
        assertEquals(1, restoreOkStream.closeCalls)

        val restoreErrStream = TrackingInputStream(ByteArrayInputStream("""{"application":"Outro"}""".toByteArray(Charsets.UTF_8)))
        val restoreErr = runCatching { transfer.restoreStream(restoreErrStream) }.exceptionOrNull() as? BackupValidationException
        assertEquals(BackupValidationError.NOT_BARBER_FLOW, restoreErr?.error)
        assertEquals(1, restoreErrStream.closeCalls)
    }

    @Test
    fun `unpaired surrogates in readStrictString fail closed as CORRUPTED_DATA while valid emoji passes`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val marker = "\"Pessoa fictícia\""
        assertTrue("Esperava $marker no JSON exportado", marker in exported)

        // Controle positivo: par surrogate válido (emoji 😀).
        val validEmojiEscapeJson = exported.replace(marker, "\"José \\uD83D\\uDE00\"")
        transfer.validateBackupStream(ByteArrayInputStream(validEmojiEscapeJson.toByteArray(Charsets.UTF_8)))
        transfer.restoreJson(validEmojiEscapeJson)
        assertEquals("José \uD83D\uDE00", db.dao().client("client")?.name)

        // Restaura estado conhecido para garantir preservação em rejeições.
        transfer.restoreJson(exported)

        val badLiterals = listOf(
            "\"Pessoa \\uD800\"",
            "\"Pessoa \\uD800X\"",
            "\"Pessoa \\uD800\\uD800\"",
            "\"Pessoa \\uDC00\"",
            "\"Pessoa \\uDC00\\uD83D\\uDE00\"",
            "\"Pessoa \\uD83D\\uDE00\\uD800\"",
        )
        for (badLiteral in badLiterals) {
            val badJson = exported.replace(marker, badLiteral)
            val fromJson = runCatching { transfer.restoreJson(badJson) }.exceptionOrNull() as? BackupValidationException
            assertEquals("restoreJson deveria rejeitar $badLiteral", BackupValidationError.CORRUPTED_DATA, fromJson?.error)

            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(badJson.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertEquals("validateBackupStream deveria rejeitar $badLiteral", BackupValidationError.CORRUPTED_DATA, fromStream?.error)
        }

        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
    }

    @Test
    fun `unpaired surrogates in readHumanSessions fail closed as CORRUPTED_DATA while valid emoji passes`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val exported = JSONObject(transfer.exportJson()).toString()
        val marker = """"conversation_sessions":[]"""
        assertTrue("Esperava $marker no JSON exportado", marker in exported)
        val chatId = "wa:" + "a".repeat(64)

        val validEmojiSessions = """"conversation_sessions":[{"conversationId":"$chatId","clientId":"c-\uD83D\uDE00","step":"HUMAN","updatedAt":1000},{"conversationId":"$chatId","clientId":"ok","step":"\uD83D\uDE00","updatedAt":1000}]"""
        val validJson = exported.replace(marker, validEmojiSessions)
        transfer.validateBackupStream(ByteArrayInputStream(validJson.toByteArray(Charsets.UTF_8)))
        transfer.restoreJson(validJson)

        val badSessionsList = listOf(
            "conversationId high surrogate" to """"conversation_sessions":[{"conversationId":"wa:\uD800","clientId":"client","step":"HUMAN","updatedAt":1000}]""",
            "clientId low surrogate" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"c-\uDC00","step":"HUMAN","updatedAt":1000}]""",
            "step high surrogate" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"client","step":"H\uD800","updatedAt":1000}]""",
            "non-HUMAN clientId surrogate" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"c-\uD800","step":"SERVICE","updatedAt":1000}]""",
        )
        for ((reason, badSessions) in badSessionsList) {
            val badJson = exported.replace(marker, badSessions)
            val fromJson = runCatching { transfer.restoreJson(badJson) }.exceptionOrNull() as? BackupValidationException
            assertEquals("restoreJson deveria rejeitar ($reason)", BackupValidationError.CORRUPTED_DATA, fromJson?.error)

            val fromStream = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(badJson.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertEquals("validateBackupStream deveria rejeitar ($reason)", BackupValidationError.CORRUPTED_DATA, fromStream?.error)
        }
    }

    @Test
    fun `BancoDanificado mover rollback uses renomear and copyTo overwrite deleting destino after copy`() {
        semearArquivoBanco()
        val db = AppDatabase.open(context).also { aberto = it }
        val conexao = db.openHelper.writableDatabase
        val journal = File(principal.path + "-journal")
        var destinoCapturado: File? = null
        var journalDestinoCapturado: File? = null
        var bytesMovidos: ByteArray? = null
        var rollbackChamouRenomear = false

        BancoDanificado.renomear = { de, para ->
            when {
                de.name == principal.name -> {
                    destinoCapturado = para
                    if (!journal.exists()) journal.writeText("journal-extra")
                    val ok = de.renameTo(para)
                    if (ok) bytesMovidos = para.readBytes()
                    ok
                }
                de.name == journal.name -> {
                    journalDestinoCapturado = para
                    File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
                    false
                }
                destinoCapturado != null && de.name == destinoCapturado!!.name && para.name == principal.name -> {
                    rollbackChamouRenomear = true
                    // Simula arquivo parcial pré-existente para comprovar overwrite = true.
                    principal.writeText("parcial")
                    false
                }
                else -> false
            }
        }

        try {
            val tentativa = runCatching { BancoDanificado.guardar(context, conexao) }

            assertTrue("esperava SQLiteException; veio $tentativa", tentativa.exceptionOrNull() is SQLiteException)
            assertTrue("rollback deveria chamar renomear(destino, original)", rollbackChamouRenomear)
            val destino = requireNotNull(destinoCapturado)
            assertArrayEquals(requireNotNull(bytesMovidos), principal.readBytes())
            assertFalse("destino não pode sobrar após copyTo concluído com sucesso", destino.exists())
        } finally {
            journalDestinoCapturado?.deleteRecursively()
            journal.delete()
        }
    }

    @Test
    fun `BancoDanificado mover rollback preserves destino when copyTo fails`() {
        semearArquivoBanco()
        val db = AppDatabase.open(context).also { aberto = it }
        val conexao = db.openHelper.writableDatabase
        val journal = File(principal.path + "-journal")
        var destinoCapturado: File? = null
        var journalDestinoCapturado: File? = null
        var bytesMovidos: ByteArray? = null
        var rollbackTentouRenomear = false

        BancoDanificado.renomear = { de, para ->
            when {
                de.name == principal.name -> {
                    destinoCapturado = para
                    if (!journal.exists()) journal.writeText("journal-extra")
                    val ok = de.renameTo(para)
                    if (ok) bytesMovidos = para.readBytes()
                    ok
                }
                de.name == journal.name -> {
                    journalDestinoCapturado = para
                    File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
                    false
                }
                destinoCapturado != null && de.name == destinoCapturado!!.name && para.name == principal.name -> {
                    rollbackTentouRenomear = true
                    // Pasta não vazia impede copyTo(principal, overwrite = true).
                    File(principal, "bloqueio").mkdirs()
                    false
                }
                else -> false
            }
        }

        try {
            val tentativa = runCatching { BancoDanificado.guardar(context, conexao) }

            assertTrue("esperava SQLiteException; veio $tentativa", tentativa.exceptionOrNull() is SQLiteException)
            assertTrue(rollbackTentouRenomear)
            val destino = requireNotNull(destinoCapturado)
            assertTrue("destino precisa continuar intacto se copyTo falhar", destino.isFile)
            assertArrayEquals(requireNotNull(bytesMovidos), destino.readBytes())
        } finally {
            journalDestinoCapturado?.deleteRecursively()
            journal.delete()
            principal.deleteRecursively()
            destinoCapturado?.delete()
        }
    }

    @Test
    fun `BancoDanificado mover rollback for copiados uses renomear and deletes copia after copyTo`() {
        semearArquivoBanco()
        val db = AppDatabase.open(context).also { aberto = it }
        val conexao = db.openHelper.writableDatabase
        val journal = File(principal.path + "-journal")
        var copiaCapturada: File? = null
        var journalDestinoCapturado: File? = null
        var bytesOriginais: ByteArray? = null
        var rollbackCopiaChamouRenomear = false

        BancoDanificado.renomear = { de, para ->
            when {
                de.name == principal.name -> {
                    copiaCapturada = para
                    bytesOriginais = de.readBytes()
                    File(journal, "preso").mkdirs()
                    false
                }
                de.name == journal.name -> {
                    journalDestinoCapturado = para
                    false
                }
                copiaCapturada != null && de.name == copiaCapturada!!.name && para.name == principal.name -> {
                    rollbackCopiaChamouRenomear = true
                    false
                }
                else -> false
            }
        }

        try {
            val tentativa = runCatching { BancoDanificado.guardar(context, conexao) }

            assertTrue("esperava SQLiteException; veio $tentativa", tentativa.exceptionOrNull() is SQLiteException)
            assertTrue("rollback de copiados deveria chamar renomear(copia, original)", rollbackCopiaChamouRenomear)
            val copia = requireNotNull(copiaCapturada)
            assertArrayEquals(requireNotNull(bytesOriginais), principal.readBytes())
            assertFalse("cópia não pode sobrar após copyTo concluído com sucesso", copia.exists())
            assertFalse("diretório de cópia do journal vazio não deve sobrar", requireNotNull(journalDestinoCapturado).exists())
        } finally {
            journalDestinoCapturado?.deleteRecursively()
            journal.deleteRecursively()
        }
    }

    @Test
    fun `buildDayTimeline in America New York fall back DST keeps 01 30 EDT before 01 00 EST`() {
        val nyZone = ZoneId.of("America/New_York")
        val dstDate = LocalDate.of(2026, 11, 1)
        val t0000Edt = Instant.parse("2026-11-01T04:00:00Z").toEpochMilli()
        val t0130Edt = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val t0100Est = Instant.parse("2026-11-01T06:00:00Z").toEpochMilli()
        val t0130Est = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
        val nowMs = Instant.parse("2026-11-01T03:00:00Z").toEpochMilli()

        val pro = ProfessionalEntity("pro-1", "Rafael", active = true)
        val cli = ClientEntity("cli-1", "Cliente", "")
        val svc = ServiceEntity("svc-1", "Corte", 30, 3500L, active = true)
        val wh = listOf(WorkingHoursEntity("wh-1", pro.id, dstDate.dayOfWeek.value, 0, 240))

        // Caso A: dois agendamentos na hora repetida (01:30 -04:00 antes de 01:00 -05:00).
        val apptFirst = AppointmentEntity("appt-first", cli.id, pro.id, svc.id, t0130Edt, t0100Est, "CONFIRMED")
        val apptSecond = AppointmentEntity("appt-second", cli.id, pro.id, svc.id, t0100Est, t0130Est, "CONFIRMED")
        val itemsA = filterAgendaAppointments(
            appointments = listOf(apptSecond, apptFirst),
            clients = listOf(cli),
            professionals = listOf(pro),
            services = listOf(svc),
            selectedDate = dstDate,
            mode = AgendaViewMode.DAY,
            zone = nyZone,
            nowEpochMs = nowMs,
        )
        val rowsA = buildDayTimeline(
            dayAppointments = itemsA,
            date = dstDate,
            focusedProfessionalId = pro.id,
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = nowMs,
            zone = nyZone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = listOf(apptFirst, apptSecond),
        )
        assertEquals(4, rowsA.size)
        assertEquals(listOf(t0000Edt, t0130Edt, t0100Est, t0130Est), rowsA.map { it.sortEpochMs })
        assertEquals("appt-first", (rowsA[1] as AgendaTimelineRow.Booked).item.id)
        assertEquals(LocalTime.of(1, 30), rowsA[1].sortTime)
        assertEquals("appt-second", (rowsA[2] as AgendaTimelineRow.Booked).item.id)
        assertEquals(LocalTime.of(1, 0), rowsA[2].sortTime)

        // Caso B: horário livre em 01:30 -04:00 antes de agendamento em 01:00 -05:00.
        val apptEarly = AppointmentEntity("appt-early", cli.id, pro.id, svc.id, t0000Edt, t0130Edt, "CONFIRMED")
        val itemsB = filterAgendaAppointments(
            appointments = listOf(apptSecond, apptEarly),
            clients = listOf(cli),
            professionals = listOf(pro),
            services = listOf(svc),
            selectedDate = dstDate,
            mode = AgendaViewMode.DAY,
            zone = nyZone,
            nowEpochMs = nowMs,
        )
        val rowsB = buildDayTimeline(
            dayAppointments = itemsB,
            date = dstDate,
            focusedProfessionalId = pro.id,
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = nowMs,
            zone = nyZone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = listOf(apptEarly, apptSecond),
        )
        assertEquals(4, rowsB.size)
        assertEquals(listOf(t0000Edt, t0130Edt, t0100Est, t0130Est), rowsB.map { it.sortEpochMs })
        assertEquals("appt-early", (rowsB[0] as AgendaTimelineRow.Booked).item.id)
        assertEquals(
            AgendaTimelineRow.FreeSlot(dstDate, LocalTime.of(1, 30), LocalTime.of(1, 0), pro.id, bookingTime = null),
            rowsB[1],
        )
        assertEquals(t0130Edt, rowsB[1].sortEpochMs)
        assertEquals("appt-second", (rowsB[2] as AgendaTimelineRow.Booked).item.id)
    }
}
