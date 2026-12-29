package com.barberflow.app

import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import android.util.MalformedJsonException
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.contatos.DEVOLVIDA_EVENT_PREFIX
import com.barberflow.app.contatos.JUNTO_EVENT_PREFIX
import com.barberflow.app.contatos.MARCADO_EVENT_PREFIX
import com.barberflow.app.contatos.OUTRA_EVENT_PREFIX
import com.barberflow.app.contatos.SEPARADA_EVENT_PREFIX
import com.barberflow.app.contatos.SOLTA_EVENT_PREFIX
import com.barberflow.app.contatos.VARIOS_EVENT_PREFIX
import com.barberflow.app.contatos.devolvidaEventKey
import com.barberflow.app.contatos.ehConversaDaDonaSemCliente
import com.barberflow.app.contatos.ehConversaDevolvidaReconhecivel
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.data.*
import com.barberflow.app.data.withContextExactVm
import com.barberflow.app.messaging.FUTURE_GENERATION_TOLERANCE_MS
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.safeTake
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

enum class BackupValidationError(val userMessage: String) {
    FILE_TOO_LARGE("Arquivo grande demais para restaurar (limite de 25 MB)."),
    TOO_MANY_RECORDS("Esta cópia passa do limite de 60 mil registros e não pode ser restaurada nesta versão."),
    NOT_BARBER_FLOW("Arquivo não é uma cópia do Salão em Dia."),
    NEWER_APP_VERSION("Esta cópia foi feita numa versão mais nova do app."),
    OLDER_UNSUPPORTED_VERSION("Esta cópia é de uma versão antiga demais e não pode ser restaurada."),
    CORRUPTED_DATA("Arquivo de cópia inválido ou corrompido. Nada foi alterado."),
    READ_FAILED("Não foi possível ler o arquivo escolhido. Nada foi alterado."),
    OUT_OF_MEMORY("Faltou memória no celular para restaurar esta cópia. Feche outros apps e tente novamente. Nada foi alterado."),
}

class BackupValidationException(
    val error: BackupValidationError,
    detail: String = error.userMessage,
    cause: Throwable? = null,
) : IllegalArgumentException(detail, cause) {
    val userMessage: String get() = error.userMessage
}

class LocalDataTransfer(
    private val db: AppDatabase,
    private val now: () -> Long = { Instant.now().toEpochMilli() },
    private val context: Context? = null,
) {
    companion object {
        const val MAX_RESTORE_BYTES = 25 * 1024 * 1024
        const val MAX_RESTORE_RECORDS = 60_000
        private const val RESTORE_BATCH_SIZE = 500
        private const val MAX_HUMAN_SESSIONS = MAX_RESTORE_RECORDS
        private const val MIN_SUPPORTED_SCHEMA_VERSION = 2L
        private const val MAX_SUPPORTED_SCHEMA_VERSION = 19L
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private const val MAX_RESTORED_ID_LENGTH = 256
        private const val MAX_RESTORED_NAME_LENGTH = 240
        // Em 0.5.71 NovoAgendamentoScreen e ClienteEditarSheet não limitavam nome nem telefone de clientes;
        // bancos legados reexportados pela 0.5.93+ já saem em v17/v18/v19, então o teto ampliado vale para todas as versões.
        private const val MAX_RESTORED_CLIENT_NAME_LENGTH = 2048
        private const val MAX_RESTORED_CLIENT_PHONE_LENGTH = 256
        private const val MAX_RESTORED_TIME_BLOCK_REASON_LENGTH = 300
        private const val MAX_RESTORED_CLIENT_SOURCE_LENGTH = 512
        private const val MAX_RESTORED_SHORT_TOKEN_LENGTH = 64
        private const val MAX_RESTORED_TIMEZONE_LENGTH = 128
        private const val MAX_RESTORED_DISPLAY_LABEL_LENGTH = 1024
        private const val MAX_RESTORED_MESSAGE_TEXT_LENGTH = 240
        private const val MAX_RESTORED_FRAME_TITLE_LENGTH = 60
        private const val MAX_RESTORED_PIX_KEY_LENGTH = 77
        private const val MAX_RESTORED_OWNER_MARK_KEY_LENGTH = 512
        // 2100-01-01T00:00:00Z: hora além disso é absurda e faria `ultima + 1` estourar em gravarEscolhaDoDono.
        private const val MAX_OWNER_MARK_AT_MS = 4_102_444_800_000L
        private val WA_CONVERSATION_ID = Regex("wa:[0-9a-f]{64}")
        private val VALID_APPOINTMENT_STATUSES = setOf("CONFIRMED", "CANCELLED")
        private val EXPORT_TABLES = listOf(
            "services", "professionals", "professional_services", "clients", "working_hours", "time_blocks", "appointments",
            "bot_settings", "conversation_sessions", "outbox", "messaging_bindings",
            "conversation_preferences", "conversation_metrics", "reminders", "local_audit_events",
            "conversation_menus", "message_templates",
        )
        private val REQUIRED_TABLES = setOf(
            "services", "professionals", "clients", "working_hours", "time_blocks", "appointments",
            "bot_settings",
        )
        private val RESTORED_TABLES = REQUIRED_TABLES + setOf(
            "professional_services", "messaging_bindings", "conversation_preferences",
        )
        private val EMPTY_EXPORT_TABLES = setOf("outbox", "local_audit_events", "conversation_menus")
        private val ALLOWED_TABLES = EXPORT_TABLES.toSet()
        private val WIPE_TABLES = listOf(
            "conversation_menus", "message_templates", "reminders", "local_audit_events",
            "conversation_metrics", "conversation_preferences", "messaging_bindings",
            "conversation_sessions", "outbox", "inbound_events", "booking_operations",
            "appointments", "working_hours", "time_blocks", "professional_services", "clients",
            "professionals", "services", "bot_settings",
        )
        // Intervalos [prefixo, prefixo com ';' no lugar de ':') usam o índice da PK de inbound_events sem varrer mensagens.
        private val OWNER_MARK_KEY_RANGES = listOf(
            SOLTA_EVENT_PREFIX,
            MARCADO_EVENT_PREFIX,
            VARIOS_EVENT_PREFIX,
            JUNTO_EVENT_PREFIX,
            OUTRA_EVENT_PREFIX,
            SEPARADA_EVENT_PREFIX,
            DEVOLVIDA_EVENT_PREFIX,
        ).map { prefix ->
            require(prefix.endsWith(':'))
            prefix to (prefix.dropLast(1) + ';')
        }

        // Nunca usar DefaultDatabaseErrorHandler (null): ele apaga o arquivo .db em disco se detectar
        // corrupção, violando a preservação de BancoDanificado. Sem apagar nada, o SQLite propaga a exceção.
        private val NON_DELETING_ERROR_HANDLER = DatabaseErrorHandler { _ -> }

        private fun strictUtf8Decoder(): CharsetDecoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

        /** Lê o arquivo de cópia respeitando o teto de 25 MB antes de qualquer alteração local. */
        fun readBackupStream(input: InputStream): String = try {
            input.use { stream ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count == -1) break
                    if (bytes.size() + count > MAX_RESTORE_BYTES) {
                        throw BackupValidationException(BackupValidationError.FILE_TOO_LARGE)
                    }
                    bytes.write(buffer, 0, count)
                }
                strictUtf8Decoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString().removePrefix("\uFEFF")
            }
        } catch (e: BackupValidationException) {
            throw e
        } catch (e: CharacterCodingException) {
            throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
        } catch (e: java.io.IOException) {
            throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
        } catch (e: SecurityException) {
            throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
        } catch (oom: OutOfMemoryError) {
            throw BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = oom)
        }
    }

    /** Size/record eligibility for streaming export; restore still validates row contents before changing any data. */
    data class ExportSummary(
        val byteCount: Long,
        val restorableRecordCount: Long,
        val supportsRestore: Boolean,
    )

    /** Size/record eligibility only; restore still validates row contents before changing any data. */
    data class ExportReport(val json: String, val supportsRestore: Boolean)

    class ValidatedBackup internal constructor(
        internal val services: List<ServiceEntity>,
        internal val professionals: List<ProfessionalEntity>,
        internal val professionalServices: List<ProfessionalServiceEntity>,
        internal val clients: List<ClientEntity>,
        internal val hours: List<WorkingHoursEntity>,
        internal val blocks: List<TimeBlockEntity>,
        internal val appointments: List<AppointmentEntity>,
        internal val bindings: List<MessagingBindingEntity>,
        internal val humanSessions: List<ConversationSessionEntity>,
        internal val ownerMarkEvents: List<InboundEventEntity>,
        internal val restoredPreferences: ConversationPreferencesEntity?,
        internal val settings: BotSettingsEntity,
        internal val permitirEncaixe: Boolean?,
    )

    private enum class OwnerMarkKind { SOLTA, MARCADO, VARIOS, JUNTO, OUTRA, SEPARADA, DEVOLVIDA }

    private data class RawOwnerMark(
        val key: String,
        val kind: OwnerMarkKind,
        val targetId: String,
        val at: Long,
    )

    private data class RawAppointment(
        val id: String,
        val clientId: String,
        val professionalId: String,
        val serviceId: String,
        val startsAtEpochMs: Long,
        val endsAtEpochMs: Long,
        val status: String,
        val priceCents: Long?,
        /** null = cópia anterior à v16 do banco (sem o campo); false/true = indica se priceCents foi congelado na marcação. */
        val priceFrozen: Boolean? = null,
    )

    private data class RawBinding(
        val conversationId: String,
        val displayLabel: String,
        val clientId: String?,
        val wasPaused: Boolean,
        val blocked: Boolean,
        val lastSeenAt: Long,
        val automationSince: Long = 0L,
        val lastProcessedAt: Long = 0L,
        val invalidStreak: Int = 0,
        /** null = cópia anterior à v15 do banco (sem o campo); 0 = pausa que só sai com "Devolver"; > 0 = pausa de 1 hora. */
        val pausedAt: Long? = null,
    )

    private data class RawHumanSession(
        val clientId: String,
        val updatedAt: Long,
    )

    private class ParsedTables(
        val services: List<ServiceEntity>,
        val serviceIds: Set<String>,
        val professionals: List<ProfessionalEntity>,
        val professionalIds: Set<String>,
        /** null = cópia antiga sem a tabela de vínculos. */
        val professionalServices: List<ProfessionalServiceEntity>?,
        val clients: List<ClientEntity>,
        val clientIds: Set<String>,
        val hours: List<WorkingHoursEntity>,
        val blocks: List<TimeBlockEntity>,
        var rawAppointments: List<RawAppointment>,
        val rawBindings: List<RawBinding>,
        val rawHumanSessions: Map<String, RawHumanSession>,
        val restoredPreferences: ConversationPreferencesEntity?,
        val settings: BotSettingsEntity?,
    )

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var byteCount: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            byteCount += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            byteCount += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Int,
    ) : InputStream() {
        private var bytesRead: Long = 0L
        private var closed: Boolean = false

        override fun read(): Int {
            // Falha do stream vira READ_FAILED aqui para não se confundir com o IOException do JsonReader estrito.
            val value = try {
                delegate.read()
            } catch (e: java.io.IOException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            } catch (e: SecurityException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            }
            if (value != -1) {
                bytesRead += 1L
                if (bytesRead > maxBytes.toLong()) {
                    throw BackupValidationException(BackupValidationError.FILE_TOO_LARGE)
                }
            }
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = try {
                delegate.read(b, off, len)
            } catch (e: java.io.IOException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            } catch (e: SecurityException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            }
            if (count > 0) {
                bytesRead += count.toLong()
                if (bytesRead > maxBytes.toLong()) {
                    throw BackupValidationException(BackupValidationError.FILE_TOO_LARGE)
                }
            }
            return count
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                delegate.close()
            } catch (e: java.io.IOException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            } catch (e: SecurityException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            }
        }
    }

    private class JsonStream(private val reader: JsonReader) {
        var depth: Int = 0
            private set

        fun peek(): JsonToken = reader.peek()
        fun hasNext(): Boolean = reader.hasNext()
        fun nextName(): String = reader.nextName()
        fun nextString(): String = reader.nextString()
        fun nextBoolean(): Boolean = reader.nextBoolean()
        fun nextNull() = reader.nextNull()
        fun skipValue() = reader.skipValue()

        fun beginObject() {
            reader.beginObject()
            depth += 1
        }

        fun endObject() {
            reader.endObject()
            depth -= 1
        }

        fun beginArray() {
            reader.beginArray()
            depth += 1
        }

        fun endArray() {
            reader.endArray()
            depth -= 1
        }

        fun drainToDepth(targetDepth: Int) {
            while (depth > targetDepth) {
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> beginObject()
                    JsonToken.END_OBJECT -> endObject()
                    JsonToken.BEGIN_ARRAY -> beginArray()
                    JsonToken.END_ARRAY -> endArray()
                    JsonToken.NAME -> reader.nextName()
                    JsonToken.END_DOCUMENT -> return
                    else -> reader.skipValue()
                }
            }
        }
    }

    private fun resolveContext(override: Context?): Context? =
        override ?: context ?: AppDatabase.appContextFor(db)

    /** Explicit export contains customer data; caller must use a user-selected destination. */
    suspend fun exportJson(context: Context? = null): String = exportReport(context).json

    /** Exports all data even when the report must warn that restoration limits are exceeded. */
    suspend fun exportReport(context: Context? = null): ExportReport {
        val buffer = ByteArrayOutputStream()
        val summary = exportToStream(buffer, context)
        return ExportReport(
            json = buffer.toString("UTF-8"),
            supportsRestore = summary.supportsRestore,
        )
    }

    /**
     * Writes the full backup JSON directly to [output] using streaming [JsonWriter] inside a single
     * consistent read transaction, without building the whole document in memory.
     */
    suspend fun exportToStream(output: OutputStream, context: Context? = null): ExportSummary {
        coroutineContext.ensureActive()
        val targetContext = resolveContext(context)
        return withContextExactVm(Dispatchers.IO + NonCancellable) {
            val encaixeSetting = targetContext?.let { permitirEncaixe(it) }
            val exportedAt = Instant.ofEpochMilli(now().coerceAtLeast(0L)).toString()
            val counting = CountingOutputStream(output)
            val buffered = BufferedOutputStream(counting, STREAM_BUFFER_BYTES)
            val writer = JsonWriter(OutputStreamWriter(buffered, Charsets.UTF_8))
            val helperDb = db.openHelper.readableDatabase
            val walEnabled = helperDb.isWriteAheadLoggingEnabled
            val snapshotPath = helperDb.path?.takeIf {
                walEnabled && it.isNotBlank() && it != ":memory:" && isWalJournalMode(helperDb)
            }
            val restorableRecordCount = if (snapshotPath != null) {
                val roDb = SQLiteDatabase.openDatabase(
                    snapshotPath,
                    null,
                    SQLiteDatabase.OPEN_READONLY,
                    NON_DELETING_ERROR_HANDLER,
                )
                try {
                    if (Build.VERSION.SDK_INT >= 35) {
                        roDb.beginTransactionReadOnly()
                        try {
                            // Fixa o snapshot WAL antes de ler user_version e as tabelas.
                            roDb.rawQuery("SELECT 1 FROM sqlite_master LIMIT 1", null).use { it.moveToFirst() }
                            writeExportJson(
                                writer = writer,
                                databaseVersion = roDb.version.toLong(),
                                exportedAt = exportedAt,
                                encaixeSetting = encaixeSetting,
                                query = { sql, args -> roDb.rawQuery(sql, args) },
                            )
                        } finally {
                            roDb.endTransaction()
                        }
                    } else {
                        // Em API 26-34, execSQL("BEGIN DEFERRED") é interceptado por SQLiteSession.executeSpecial()
                        // e convertido em BEGIN EXCLUSIVE. SAVEPOINT evita a interceptação (STATEMENT_OTHER), é
                        // read-only no SQLite (sqlite3_stmt_readonly) e inicia transação DEFERRED na conexão única
                        // de OPEN_READONLY; RELEASE encerra sem usar ROLLBACK TO (confundido com STATEMENT_ABORT em API < 28).
                        roDb.execSQL("SAVEPOINT export_snap")
                        try {
                            // Em SQLite WAL, a transação DEFERRED só fixa o snapshot na primeira leitura de tabela.
                            roDb.rawQuery("SELECT 1 FROM sqlite_master LIMIT 1", null).use { it.moveToFirst() }
                            writeExportJson(
                                writer = writer,
                                databaseVersion = roDb.version.toLong(),
                                exportedAt = exportedAt,
                                encaixeSetting = encaixeSetting,
                                query = { sql, args -> roDb.rawQuery(sql, args) },
                            )
                        } finally {
                            try {
                                roDb.execSQL("RELEASE SAVEPOINT export_snap")
                            } catch (_: RuntimeException) {
                            }
                        }
                    }
                } finally {
                    roDb.close()
                }
            } else {
                if (walEnabled) {
                    helperDb.beginTransactionNonExclusive()
                } else {
                    helperDb.beginTransaction()
                }
                try {
                    val count = writeExportJson(
                        writer = writer,
                        databaseVersion = helperDb.version.toLong(),
                        exportedAt = exportedAt,
                        encaixeSetting = encaixeSetting,
                        query = { sql, args ->
                            if (args == null) helperDb.query(sql)
                            else helperDb.query(SimpleSQLiteQuery(sql, arrayOf<Any>(*args)))
                        },
                    )
                    helperDb.setTransactionSuccessful()
                    count
                } finally {
                    helperDb.endTransaction()
                }
            }
            writer.flush()
            buffered.flush()
            val totalBytes = counting.byteCount
            ExportSummary(
                byteCount = totalBytes,
                restorableRecordCount = restorableRecordCount,
                supportsRestore = restorableRecordCount <= MAX_RESTORE_RECORDS.toLong() &&
                    totalBytes <= MAX_RESTORE_BYTES.toLong(),
            )
        }
    }

    private fun isWalJournalMode(database: SupportSQLiteDatabase): Boolean = try {
        database.query("PRAGMA journal_mode").use { cursor ->
            cursor.moveToFirst() && cursor.getString(0)?.equals("wal", ignoreCase = true) == true
        }
    } catch (_: RuntimeException) {
        false
    }

    private fun writeExportJson(
        writer: JsonWriter,
        databaseVersion: Long,
        exportedAt: String,
        encaixeSetting: Boolean?,
        query: (sql: String, args: Array<String>?) -> Cursor,
    ): Long {
        var restorableCount = 0L
        writer.beginObject()
        writer.name("application").value("Salão em Dia")
        writer.name("databaseVersion").value(databaseVersion)
        writer.name("exportedAt").value(exportedAt)
        writer.name("tables").beginObject()
        for (name in EXPORT_TABLES) {
            val countsForRestore = name in RESTORED_TABLES
            writer.name(name).beginArray()
            if (name in EMPTY_EXPORT_TABLES) {
                // A fila de respostas do robô, os eventos de auditoria e os menus efêmeros crescem sem purga e nunca são restaurados;
                // manter as chaves vazias preserva compatibilidade sem estourar o limite de 25 MB.
                writer.endArray()
                continue
            }
            val sql = if (name == "conversation_sessions") {
                // A restauração só aproveita sessões HUMAN (quem pediu atendimento); as demais etapas crescem sem purga e são descartadas.
                "SELECT * FROM conversation_sessions WHERE step = 'HUMAN'"
            } else {
                "SELECT * FROM $name"
            }
            query(sql, null).use { cursor ->
                val columns = cursor.columnNames
                val columnCount = columns.size
                while (cursor.moveToNext()) {
                    writer.beginObject()
                    for (index in 0 until columnCount) {
                        writer.name(columns[index])
                        when (cursor.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> writer.nullValue()
                            Cursor.FIELD_TYPE_INTEGER -> writer.value(cursor.getLong(index))
                            Cursor.FIELD_TYPE_FLOAT -> {
                                val value = cursor.getDouble(index)
                                if (value.isFinite()) writer.value(value) else writer.nullValue()
                            }
                            else -> writer.value(cursor.getString(index))
                        }
                    }
                    writer.endObject()
                    if (countsForRestore) {
                        restorableCount += 1L
                    }
                }
            }
            writer.endArray()
        }
        writer.endObject()
        if (encaixeSetting != null) {
            writer.name("settings").beginObject()
            writer.name("permitirEncaixe").value(encaixeSetting)
            writer.endObject()
        }
        writer.name("ownerMarks").beginArray()
        for ((lower, upper) in OWNER_MARK_KEY_RANGES) {
            query(
                "SELECT eventKey, receivedAt FROM inbound_events WHERE eventKey >= ? AND eventKey < ? ORDER BY eventKey",
                arrayOf(lower, upper),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    writer.beginObject()
                    writer.name("key").value(cursor.getString(0))
                    writer.name("at").value(cursor.getLong(1))
                    writer.endObject()
                    restorableCount += 1L
                }
            }
        }
        writer.endArray()
        writer.endObject()
        return restorableCount
    }

    /** Valida a cópia inteira sem alterar o banco nem pausar nada. Lança [BackupValidationException] se inválida. */
    fun validateBackup(json: String) {
        parseAndValidate(json)
    }

    /**
     * Valida a cópia diretamente de [input] em streaming (sem carregar a string inteira em memória)
     * e devolve o resultado pronto para [restoreValidated] sem precisar fazer parse uma segunda vez.
     */
    internal fun validateBackupStream(input: InputStream): ValidatedBackup = try {
        val bounded = BoundedInputStream(input, MAX_RESTORE_BYTES)
        bounded.use { stream ->
            BufferedReader(InputStreamReader(stream, strictUtf8Decoder()), STREAM_BUFFER_BYTES).use { reader ->
                parseAndValidateReader(reader)
            }
        }
    } catch (e: CharacterCodingException) {
        throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
    } catch (oom: OutOfMemoryError) {
        throw BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = oom)
    }

    /** Replaces business data atomically from a stream in a single parse pass. */
    suspend fun restoreStream(input: InputStream, context: Context? = null) {
        withContextExactVm(Dispatchers.IO) {
            val validated = validateBackupStream(input)
            restoreValidated(validated, context)
        }
    }

    /** Replaces business data atomically. Runtime delivery state is never replayed from a backup. */
    suspend fun restoreJson(json: String, context: Context? = null) {
        withContextExactVm(Dispatchers.IO) {
            val validated = parseAndValidate(json)
            restoreValidated(validated, context)
        }
    }

    internal suspend fun restoreValidated(
        validated: ValidatedBackup,
        context: Context? = null,
        beforeTransactionCommit: () -> Unit = {},
        onCleanupOutcome: (encaixeOk: Boolean, cutoffOk: Boolean) -> Unit = { _, _ -> },
    ): RestoreCompletion = withContextExactVm(Dispatchers.IO) {
        val targetContext = resolveContext(context)
        DataMaintenanceLock.withMaintenance {
            try {
                db.withTransaction {
                    // Table identifiers are fixed in code; no SQL is ever assembled from backup keys.
                    val writable = db.openHelper.writableDatabase
                    for (name in WIPE_TABLES) {
                        writable.execSQL("DELETE FROM $name")
                    }
                    val dao = db.dao()
                    validated.services.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveServices(it) }
                    validated.professionals.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveProfessionals(it) }
                    validated.professionalServices.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveProfessionalServices(it) }
                    validated.clients.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveClients(it) }
                    validated.hours.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveWorkingHoursList(it) }
                    validated.blocks.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveTimeBlocks(it) }
                    // Historical intervals survive changes to service duration, active flags and working hours.
                    validated.appointments.chunked(RESTORE_BATCH_SIZE).forEach { dao.insertAppointments(it) }
                    validated.bindings.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveMessagingBindings(it) }
                    validated.humanSessions.chunked(RESTORE_BATCH_SIZE).forEach { dao.saveConversations(it) }
                    validated.ownerMarkEvents.chunked(RESTORE_BATCH_SIZE).forEach { dao.insertEvents(it) }
                    validated.restoredPreferences?.let { dao.saveConversationPreferences(it) }
                    dao.saveSettings(validated.settings)
                    beforeTransactionCommit()
                }
            } catch (oom: OutOfMemoryError) {
                throw BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = oom)
            }
            if (targetContext != null) {
                val encaixeSaved = try {
                    val restoredPermitirEncaixe = validated.permitirEncaixe
                    if (restoredPermitirEncaixe != null) {
                        salvarPermitirEncaixe(targetContext, restoredPermitirEncaixe)
                    } else {
                        limparPermitirEncaixe(targetContext)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // The database transaction has already committed. Never claim rollback here. Qualquer Error (não só OOM)
                    // cai aqui: se subisse, undoPauseIfItFailed o trataria como falha ANTES de gravar (desfaria a pausa e
                    // pularia o reset da memória do robô) com o banco já trocado.
                    false
                }
                // Esvaziou `outbox`: registra o corte em "robot_watch" para ecos velhos do robô não pausarem conversas novas.
                val cutoffSaved = try {
                    RobotWatchState(targetContext).recordOwnSpeechCutoff(now().coerceAtLeast(0L))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                onCleanupOutcome(encaixeSaved, cutoffSaved)
                if (encaixeSaved && cutoffSaved) {
                    RestoreCompletion.COMPLETE
                } else {
                    RestoreCompletion.PREFERENCES_CLEANUP_PENDING
                }
            } else {
                RestoreCompletion.COMPLETE
            }
        }
    }

    private fun parseAndValidate(json: String): ValidatedBackup {
        if (json.length > MAX_RESTORE_BYTES || utf8ByteLength(json) > MAX_RESTORE_BYTES.toLong()) {
            throw BackupValidationException(BackupValidationError.FILE_TOO_LARGE)
        }
        return parseAndValidateReader(StringReader(json))
    }

    private fun parseAndValidateReader(inputReader: Reader): ValidatedBackup {
        var identifiedBarberFlow = false
        try {
            val reader = if (inputReader.markSupported()) {
                inputReader
            } else {
                BufferedReader(inputReader, STREAM_BUFFER_BYTES)
            }
            try {
                reader.mark(1)
                val firstChar = reader.read()
                if (firstChar == '\uFEFF'.code) {
                    reader.mark(1)
                    val secondChar = reader.read()
                    if (secondChar == '\uFEFF'.code) {
                        throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW)
                    }
                    if (secondChar != -1) {
                        reader.reset()
                    }
                } else if (firstChar != -1) {
                    reader.reset()
                }
            } catch (e: BackupValidationException) {
                throw e
            } catch (e: CharacterCodingException) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
            } catch (e: java.io.IOException) {
                throw BackupValidationException(BackupValidationError.READ_FAILED, cause = e)
            }
            val stream = JsonStream(JsonReader(reader))
            val firstToken = try {
                stream.peek()
            } catch (e: CharacterCodingException) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
            } catch (e: MalformedJsonException) {
                throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW, cause = e)
            } catch (e: EOFException) {
                throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW, cause = e)
            } catch (e: java.io.IOException) {
                // android.util.JsonReader (modo estrito) recusa documento que não começa com { ou [
                // ("null", número, texto) com IOException simples, não MalformedJsonException.
                throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW, cause = e)
            }
            if (firstToken != JsonToken.BEGIN_OBJECT) {
                throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW)
            }

            val nowMs = now().coerceAtLeast(0L)
            var seenApplication = false
            var application: String? = null
            var seenVersion = false
            var databaseVersion: Long? = null
            var versionInvalid = false
            var seenExportedAt = false
            var exportedAt: String? = null
            var exportedAtInvalid = false
            var seenTables = false
            var tablesData: ParsedTables? = null
            var deferredTablesError: BackupValidationException? = null
            var seenSettings = false
            var permitirEncaixe: Boolean? = null
            var deferredSettingsError: BackupValidationException? = null
            var ownerMarks: List<RawOwnerMark> = emptyList()
            var deferredOwnerMarksError: BackupValidationException? = null
            var restorableCount = 0
            val seenRootKeys = HashSet<String>(8)

            fun countRestorableRow() {
                restorableCount += 1
                if (restorableCount > MAX_RESTORE_RECORDS) {
                    throw BackupValidationException(BackupValidationError.TOO_MANY_RECORDS)
                }
            }

            fun headerKnownInvalid(): Boolean {
                val version = databaseVersion
                return (seenApplication && application != "Salão em Dia") ||
                    (seenVersion && (versionInvalid || version == null ||
                        version > MAX_SUPPORTED_SCHEMA_VERSION ||
                        version < MIN_SUPPORTED_SCHEMA_VERSION))
            }

            fun headerKnownValid(): Boolean {
                val version = databaseVersion
                return seenApplication && application == "Salão em Dia" &&
                    seenVersion && !versionInvalid && version != null &&
                    version in MIN_SUPPORTED_SCHEMA_VERSION..MAX_SUPPORTED_SCHEMA_VERSION
            }

            stream.beginObject()
            while (stream.hasNext()) {
                val key = stream.nextName()
                if (!seenRootKeys.add(key)) {
                    if (headerKnownValid()) {
                        throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
                    }
                    if (deferredTablesError == null) {
                        deferredTablesError = BackupValidationException(BackupValidationError.CORRUPTED_DATA)
                    }
                    stream.skipValue()
                    continue
                }
                when (key) {
                    "application" -> {
                        seenApplication = true
                        if (stream.peek() == JsonToken.STRING) {
                            application = stream.nextString()
                            if (application == "Salão em Dia") {
                                identifiedBarberFlow = true
                            }
                        } else {
                            stream.skipValue()
                            application = null
                        }
                    }
                    "databaseVersion" -> {
                        seenVersion = true
                        if (stream.peek() == JsonToken.NUMBER) {
                            val parsed = stream.nextString().toLongOrNull()
                            if (parsed != null) {
                                databaseVersion = parsed
                            } else {
                                versionInvalid = true
                            }
                        } else {
                            stream.skipValue()
                            versionInvalid = true
                        }
                    }
                    "exportedAt" -> {
                        seenExportedAt = true
                        if (stream.peek() == JsonToken.STRING) {
                            exportedAt = stream.nextString()
                        } else {
                            stream.skipValue()
                            exportedAtInvalid = true
                        }
                    }
                    "tables" -> {
                        seenTables = true
                        if (headerKnownInvalid()) {
                            stream.skipValue()
                        } else {
                            try {
                                tablesData = readTables(stream, nowMs, ::countRestorableRow)
                            } catch (e: BackupValidationException) {
                                if (e.error == BackupValidationError.FILE_TOO_LARGE ||
                                    e.error == BackupValidationError.OUT_OF_MEMORY ||
                                    e.error == BackupValidationError.READ_FAILED ||
                                    headerKnownValid()
                                ) {
                                    throw e
                                }
                                deferredTablesError = e
                                finishSkippedPropertyValue(stream)
                            } catch (e: IllegalArgumentException) {
                                val wrapped = BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
                                if (headerKnownValid()) {
                                    throw wrapped
                                }
                                deferredTablesError = wrapped
                                finishSkippedPropertyValue(stream)
                            }
                        }
                    }
                    "settings" -> {
                        seenSettings = true
                        if (headerKnownInvalid()) {
                            stream.skipValue()
                        } else {
                            try {
                                permitirEncaixe = readSettings(stream)
                            } catch (e: BackupValidationException) {
                                throw e
                            } catch (e: IllegalArgumentException) {
                                val wrapped = BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
                                if (headerKnownValid()) {
                                    throw wrapped
                                }
                                deferredSettingsError = wrapped
                                finishSkippedPropertyValue(stream)
                            }
                        }
                    }
                    "ownerMarks" -> {
                        if (headerKnownInvalid()) {
                            stream.skipValue()
                        } else {
                            try {
                                ownerMarks = readOwnerMarks(stream, ::countRestorableRow)
                            } catch (e: BackupValidationException) {
                                if (e.error == BackupValidationError.FILE_TOO_LARGE ||
                                    e.error == BackupValidationError.OUT_OF_MEMORY ||
                                    e.error == BackupValidationError.READ_FAILED ||
                                    headerKnownValid()
                                ) {
                                    throw e
                                }
                                deferredOwnerMarksError = e
                                finishSkippedPropertyValue(stream)
                            } catch (e: IllegalArgumentException) {
                                val wrapped = BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
                                if (headerKnownValid()) {
                                    throw wrapped
                                }
                                deferredOwnerMarksError = wrapped
                                finishSkippedPropertyValue(stream)
                            }
                        }
                    }
                    else -> stream.skipValue()
                }
            }
            stream.endObject()

            val trailingError = if (identifiedBarberFlow) {
                BackupValidationError.CORRUPTED_DATA
            } else {
                BackupValidationError.NOT_BARBER_FLOW
            }
            val trailing = try {
                stream.peek()
            } catch (e: BackupValidationException) {
                throw e
            } catch (e: CharacterCodingException) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
            } catch (e: MalformedJsonException) {
                throw BackupValidationException(trailingError, cause = e)
            } catch (e: java.io.IOException) {
                throw BackupValidationException(trailingError, cause = e)
            }
            if (trailing != JsonToken.END_DOCUMENT) {
                throw BackupValidationException(trailingError)
            }

            if (application != "Salão em Dia") {
                throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW)
            }
            val resolvedVersion = if (!seenVersion || versionInvalid) null else databaseVersion
            if (resolvedVersion == null) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
            }
            when {
                resolvedVersion > MAX_SUPPORTED_SCHEMA_VERSION ->
                    throw BackupValidationException(BackupValidationError.NEWER_APP_VERSION)
                resolvedVersion < MIN_SUPPORTED_SCHEMA_VERSION ->
                    throw BackupValidationException(BackupValidationError.OLDER_UNSUPPORTED_VERSION)
            }
            val resolvedExportedAt = exportedAt
            if (!seenExportedAt || exportedAtInvalid || resolvedExportedAt.isNullOrBlank()) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
            }
            val exportedAtMs = try {
                Instant.parse(resolvedExportedAt).toEpochMilli()
            } catch (e: java.time.DateTimeException) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
            } catch (e: ArithmeticException) {
                // Data valida para o Instant mas fora da faixa de milissegundos (ex.: "+300000000-01-01T00:00:00Z").
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
            }
            if (exportedAtMs < 0L) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
            }
            deferredTablesError?.let { throw it }
            val parsedTables = tablesData
            if (!seenTables || parsedTables == null) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
            }
            deferredSettingsError?.let { throw it }
            deferredOwnerMarksError?.let { throw it }

            return buildValidatedBackup(parsedTables, ownerMarks, if (seenSettings) permitirEncaixe else null, nowMs, resolvedVersion, exportedAtMs, restorableCount)
        } catch (e: BackupValidationException) {
            throw e
        } catch (e: CharacterCodingException) {
            throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
        } catch (oom: OutOfMemoryError) {
            throw BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = oom)
        } catch (e: MalformedJsonException) {
            throw BackupValidationException(
                if (identifiedBarberFlow) BackupValidationError.CORRUPTED_DATA else BackupValidationError.NOT_BARBER_FLOW,
                cause = e,
            )
        } catch (e: EOFException) {
            throw BackupValidationException(
                if (identifiedBarberFlow) BackupValidationError.CORRUPTED_DATA else BackupValidationError.NOT_BARBER_FLOW,
                cause = e,
            )
        } catch (e: IllegalArgumentException) {
            throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
        } catch (e: IllegalStateException) {
            throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
        }
    }

    private fun finishSkippedPropertyValue(stream: JsonStream) {
        if (stream.depth > 1) {
            stream.drainToDepth(1)
        } else {
            val next = stream.peek()
            if (next != JsonToken.NAME && next != JsonToken.END_OBJECT && next != JsonToken.END_DOCUMENT) {
                stream.skipValue()
            }
        }
    }

    private fun readTables(stream: JsonStream, nowMs: Long, countRestorableRow: () -> Unit): ParsedTables {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup tables" }
        val seenTables = HashSet<String>(EXPORT_TABLES.size)
        val rowSeenKeys = HashSet<String>(16)
        val services = ArrayList<ServiceEntity>()
        val serviceIds = HashSet<String>()
        val professionals = ArrayList<ProfessionalEntity>()
        val professionalIds = HashSet<String>()
        val professionalServices = ArrayList<ProfessionalServiceEntity>()
        val seenProfessionalServices = HashSet<ProfessionalServiceEntity>()
        val clients = ArrayList<ClientEntity>()
        val clientIds = HashSet<String>()
        val hours = ArrayList<WorkingHoursEntity>()
        val blocks = ArrayList<TimeBlockEntity>()
        val rawAppointments = ArrayList<RawAppointment>()
        val rawBindings = ArrayList<RawBinding>()
        val rawHumanSessions = HashMap<String, RawHumanSession>()
        var restoredPreferences: ConversationPreferencesEntity? = null
        var settings: BotSettingsEntity? = null

        stream.beginObject()
        while (stream.hasNext()) {
            val tableName = stream.nextName()
            require(tableName in ALLOWED_TABLES) { "Invalid backup tables" }
            require(seenTables.add(tableName)) { "Duplicate backup table" }
            require(stream.peek() == JsonToken.BEGIN_ARRAY) { "Invalid backup table" }
            when (tableName) {
                "services" -> {
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readServiceRow(stream, rowSeenKeys)
                        require(serviceIds.add(item.id)) { "Duplicate backup identity" }
                        services.add(item)
                    }
                    stream.endArray()
                }
                "professionals" -> {
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readProfessionalRow(stream, rowSeenKeys)
                        require(professionalIds.add(item.id)) { "Duplicate backup identity" }
                        professionals.add(item)
                    }
                    stream.endArray()
                }
                "professional_services" -> {
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readProfessionalServiceRow(stream, rowSeenKeys)
                        require(seenProfessionalServices.add(item)) { "Duplicate professional service link" }
                        professionalServices.add(item)
                    }
                    stream.endArray()
                }
                "clients" -> {
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readClientRow(stream, rowSeenKeys)
                        require(clientIds.add(item.id)) { "Duplicate backup identity" }
                        clients.add(item)
                    }
                    stream.endArray()
                }
                "working_hours" -> {
                    val seenIds = HashSet<String>()
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readWorkingHoursRow(stream, rowSeenKeys)
                        require(seenIds.add(item.id)) { "Duplicate backup identity" }
                        hours.add(item)
                    }
                    stream.endArray()
                }
                "time_blocks" -> {
                    val seenIds = HashSet<String>()
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readTimeBlockRow(stream, rowSeenKeys)
                        require(seenIds.add(item.id)) { "Duplicate backup identity" }
                        blocks.add(item)
                    }
                    stream.endArray()
                }
                "appointments" -> {
                    val seenIds = HashSet<String>()
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        val item = readAppointmentRow(stream, rowSeenKeys)
                        require(seenIds.add(item.id)) { "Duplicate backup identity" }
                        rawAppointments.add(item)
                    }
                    stream.endArray()
                }
                "bot_settings" -> {
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        require(settings == null) { "Duplicate bot settings" }
                        settings = readBotSettingsRow(stream, rowSeenKeys)
                    }
                    stream.endArray()
                }
                "messaging_bindings" -> {
                    val seenConversationIds = HashSet<String>()
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        readMessagingBindingRow(stream, seenConversationIds, nowMs, rowSeenKeys)?.let { rawBindings.add(it) }
                    }
                    stream.endArray()
                }
                "conversation_preferences" -> {
                    stream.beginArray()
                    while (stream.hasNext()) {
                        countRestorableRow()
                        require(restoredPreferences == null) { "Duplicate conversation preferences" }
                        restoredPreferences = readConversationPreferencesRow(stream, rowSeenKeys)
                    }
                    stream.endArray()
                }
                "conversation_metrics" -> {
                    // Counter rows are validated so a malformed backup is rejected as a whole, but never imported
                    // and never counted toward the restorable record limit: metrics consent is an act on this
                    // device (LGPD) and is not restored from a file.
                    val seenSources = HashSet<String>(4)
                    stream.beginArray()
                    while (stream.hasNext()) {
                        validateConversationMetricsRow(stream, seenSources, rowSeenKeys)
                    }
                    stream.endArray()
                }
                "conversation_sessions" -> {
                    // Só as sessões HUMAN voltam (para manter quem pediu o barbeiro); as demais e valores estranhos são descartados
                    // sem entrar em MAX_RESTORE_RECORDS (mantendo simetria com exportToStream e v2..v11), e o mapa HUMAN tem teto próprio.
                    readHumanSessions(stream, nowMs, rawHumanSessions, rowSeenKeys)
                }
                else -> {
                    // Runtime/audit tables (outbox, reminders, local_audit_events,
                    // conversation_menus, message_templates) are never restored and are skipped in streaming.
                    stream.skipValue()
                }
            }
        }
        stream.endObject()
        require(seenTables.containsAll(REQUIRED_TABLES)) { "Invalid backup tables" }
        return ParsedTables(
            services = services,
            serviceIds = serviceIds,
            professionals = professionals,
            professionalIds = professionalIds,
            professionalServices = if ("professional_services" in seenTables) professionalServices else null,
            clients = clients,
            clientIds = clientIds,
            hours = hours,
            blocks = blocks,
            rawAppointments = rawAppointments,
            rawBindings = rawBindings,
            rawHumanSessions = rawHumanSessions,
            restoredPreferences = restoredPreferences,
            settings = settings,
        )
    }

    private fun buildValidatedBackup(
        parsed: ParsedTables,
        ownerMarks: List<RawOwnerMark>,
        permitirEncaixe: Boolean?,
        nowMs: Long,
        databaseVersion: Long,
        exportedAtMs: Long,
        restorableCount: Int,
    ): ValidatedBackup {
        val serviceIds = parsed.serviceIds
        val professionalIds = parsed.professionalIds
        val clientIds = parsed.clientIds
        require(parsed.hours.all { it.professionalId in professionalIds } && parsed.blocks.all { it.professionalId in professionalIds }) {
            "Missing professional reference"
        }
        val servicesById = parsed.services.associateBy { it.id }
        val appointments = ArrayList<AppointmentEntity>(parsed.rawAppointments.size)
        val confirmedByProfessional = HashMap<String, ArrayList<AppointmentEntity>>()
        for (raw in parsed.rawAppointments) {
            require(
                raw.clientId in clientIds &&
                    raw.professionalId in professionalIds &&
                    raw.serviceId in serviceIds,
            ) { "Missing appointment reference" }
            val resolvedPriceFrozen = if (databaseVersion >= 16L) {
                requireField(raw.priceFrozen, "priceFrozen")
            } else {
                raw.priceFrozen ?: false
            }
            val resolvedPrice = if (resolvedPriceFrozen || databaseVersion >= 14L) {
                requireField(raw.priceCents, "priceCents")
            } else {
                raw.priceCents ?: servicesById[raw.serviceId]?.priceCents ?: 0L
            }
            val appointment = AppointmentEntity(
                id = raw.id,
                clientId = raw.clientId,
                professionalId = raw.professionalId,
                serviceId = raw.serviceId,
                startsAtEpochMs = raw.startsAtEpochMs,
                endsAtEpochMs = raw.endsAtEpochMs,
                status = raw.status,
                priceCents = resolvedPrice,
                priceFrozen = resolvedPriceFrozen,
            )
            appointments.add(appointment)
            if (appointment.status == "CONFIRMED") {
                confirmedByProfessional.getOrPut(appointment.professionalId) { ArrayList() }.add(appointment)
            }
        }
        parsed.rawAppointments = emptyList()
        for (bookings in confirmedByProfessional.values) {
            bookings.sortBy { it.startsAtEpochMs }
            for (i in 1 until bookings.size) {
                require(bookings[i - 1].endsAtEpochMs <= bookings[i].startsAtEpochMs) {
                    "Overlapping confirmed appointments"
                }
            }
        }
        val backupDevolvidaKeys = ownerMarks.asSequence()
            .filter { it.kind == OwnerMarkKind.DEVOLVIDA }
            .mapTo(HashSet()) { it.key }
        val ownerMarkEvents = ArrayList<InboundEventEntity>()
        val humanSessions = ArrayList<ConversationSessionEntity>()
        val bindings = parsed.rawBindings.mapNotNull { raw ->
            val resolvedClientId = raw.clientId?.takeIf { id -> id in clientIds }
            val matchingHumanSession = if (!raw.blocked && resolvedClientId != null) {
                parsed.rawHumanSessions[raw.conversationId]?.takeIf { it.clientId == resolvedClientId }
            } else {
                null
            }
            val loopBreakerHumanWait = !raw.blocked &&
                !raw.wasPaused &&
                matchingHumanSession != null &&
                raw.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT &&
                raw.pausedAt != null &&
                raw.pausedAt > 0L
            // Pedido de barbeiro ainda sem resposta pausado por limite nunca expira sozinho (mesma regra de isUnansweredHumanLimitPause).
            val unansweredHumanLimitPause = !raw.blocked &&
                raw.wasPaused &&
                matchingHumanSession != null &&
                raw.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT
            // Pausa de 1 hora que já tinha vencido quando a cópia foi feita: na tela ela já aparecia como "robô ativo"
            // (a volta no banco só acontece quando o cliente escreve). Restaurar não pode pausar de novo por mais 1 hora.
            // Bloqueada, pausa sem prazo (pausedAt = 0), pedido de barbeiro pausado por limite e cópia antiga sem o campo (null) seguem como estavam.
            val pauseAlreadyExpired = !raw.blocked &&
                (raw.wasPaused || loopBreakerHumanWait) &&
                !unansweredHumanLimitPause &&
                raw.pausedAt != null &&
                raw.pausedAt > 0L &&
                exportedAtMs >= raw.pausedAt &&
                exportedAtMs - raw.pausedAt >= PAUSE_AUTO_RESUME_MS
            val wasPaused = raw.wasPaused && !pauseAlreadyExpired
            val activeLoopBreakerWait = loopBreakerHumanWait && !pauseAlreadyExpired
            val rawPausedAt = when {
                raw.pausedAt != null -> raw.pausedAt
                raw.wasPaused && !raw.blocked && !unansweredHumanLimitPause -> nowMs
                else -> 0L
            }
            val rawEntity = MessagingBindingEntity(
                conversationId = raw.conversationId,
                displayLabel = raw.displayLabel,
                clientId = raw.clientId,
                paused = raw.wasPaused,
                lastSeenAt = raw.lastSeenAt,
                automationSince = raw.automationSince,
                lastProcessedAt = raw.lastProcessedAt,
                blocked = raw.blocked,
                pausedAt = rawPausedAt,
            )
            val hasMatchingDevolvidaMark = ehConversaDevolvidaReconhecivel(rawEntity) &&
                devolvidaEventKey(raw.conversationId, raw.automationSince) in backupDevolvidaKeys
            val manuallyPausedUnlinked = databaseVersion >= 11L && raw.clientId == null && wasPaused
            // Conversa devolvida ao robô (ou retomada após pausa) antes de a pessoa responder mantém o vínculo e a marca
            // devolvida: quando o rótulo não está em branco e não traz pausedAt anômalo enquanto despausada.
            val returnedRecognizableUnlinked = databaseVersion >= 11L &&
                nowMs > 0L &&
                raw.displayLabel.isNotBlank() &&
                hasMatchingDevolvidaMark &&
                ((!raw.wasPaused && rawPausedAt == 0L) || pauseAlreadyExpired)
            if (!raw.blocked && resolvedClientId == null && !manuallyPausedUnlinked && !returnedRecognizableUnlinked) return@mapNotNull null
            val restored = MessagingBindingEntity(
                conversationId = raw.conversationId,
                displayLabel = raw.displayLabel,
                clientId = resolvedClientId,
                paused = raw.blocked || wasPaused,
                lastSeenAt = raw.lastSeenAt,
                // Nunca herda automationSince no futuro (relógio adiantado) nem reprocessa histórico anterior ao restore.
                automationSince = nowMs,
                lastProcessedAt = 0L,
                blocked = raw.blocked,
                // Preserva o motivo "O robô não entendeu" só quando o vínculo restaurado continua pausado ou em espera da 3ª não entendida.
                invalidStreak = if (!raw.blocked && (wasPaused || activeLoopBreakerWait) && raw.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT) {
                    OperationalMessageProcessor.LOOP_BREAKER_LIMIT
                } else {
                    0
                },
                // Pausa de 1 hora restaurada recomeça o prazo a partir da restauração; pausa que só sai com "Devolver"
                // (pausedAt = 0 na cópia ou pedido de barbeiro pausado por limite) continua assim; cópia antiga sem o campo
                // trata a pausa comum como de 1 hora; bloqueada nunca expira.
                pausedAt = if (
                    !raw.blocked &&
                    ((wasPaused && !unansweredHumanLimitPause && (raw.pausedAt == null || raw.pausedAt > 0L)) || activeLoopBreakerWait)
                ) {
                    nowMs
                } else {
                    0L
                },
            )
            if (matchingHumanSession != null && !pauseAlreadyExpired && resolvedClientId != null) {
                humanSessions.add(
                    ConversationSessionEntity(
                        conversationId = raw.conversationId,
                        clientId = resolvedClientId,
                        step = "HUMAN",
                        service = null,
                        professional = null,
                        date = null,
                        time = null,
                        paused = false,
                        updatedAt = matchingHumanSession.updatedAt,
                        bookingKey = "",
                        mode = "BOOK",
                        targetAppointmentId = null,
                    ),
                )
            }
            // Conversa criada só pela fala da dona (ou já devolvida/restaurada antes, com marca devolvida: da mesma geração)
            // volta com automationSince = nowMs para não reprocessar histórico; a marca preserva o reconhecimento na primeira
            // mensagem sem confundir com conversa separada (automationSince > 0 sem marca devolvida: da geração).
            val wasOwnerOnlyUnlinked = ehConversaDaDonaSemCliente(rawEntity) || hasMatchingDevolvidaMark
            if (wasOwnerOnlyUnlinked && nowMs > 0L) {
                ownerMarkEvents.add(InboundEventEntity(devolvidaEventKey(raw.conversationId, nowMs), nowMs))
            }
            restored
        }
        val professionalServices = if (parsed.professionalServices != null) {
            // Vínculo de profissional ou serviço que não está na cópia é descartado (não recusa a cópia).
            parsed.professionalServices.filter { it.professionalId in professionalIds && it.serviceId in serviceIds }
        } else {
            // A partir da v12 a tabela existe no schema e na exportação; ausência é cópia corrompida, nunca "todos fazem tudo".
            require(databaseVersion < 12L) { "Missing professional_services table" }
            // Cópias anteriores à tabela de vínculos (v2..v11): todos fazem tudo, respeitando o teto antes de alocar.
            val professionalCount = parsed.professionals.size.toLong()
            val serviceCount = parsed.services.size.toLong()
            val remainingBudget = (MAX_RESTORE_RECORDS.toLong() - restorableCount.toLong()).coerceAtLeast(0L)
            if (professionalCount > 0L && serviceCount > remainingBudget / professionalCount) {
                throw BackupValidationException(BackupValidationError.TOO_MANY_RECORDS)
            }
            parsed.professionals.flatMap { professional ->
                parsed.services.map { service ->
                    ProfessionalServiceEntity(professionalId = professional.id, serviceId = service.id)
                }
            }
        }
        val restoredPreBlockIds = bindings.asSequence()
            .filter { isContactPreBlock(it) }
            .mapTo(HashSet()) { it.conversationId }
        for (mark in ownerMarks) {
            when (mark.kind) {
                // Hora original mantida sem limitar ao relógio local: o que vale é a ordem entre solta: e marcado:.
                OwnerMarkKind.SOLTA, OwnerMarkKind.SEPARADA ->
                    ownerMarkEvents.add(InboundEventEntity(mark.key, mark.at))
                OwnerMarkKind.MARCADO, OwnerMarkKind.VARIOS, OwnerMarkKind.JUNTO, OwnerMarkKind.OUTRA ->
                    if (mark.targetId in restoredPreBlockIds) {
                        ownerMarkEvents.add(InboundEventEntity(mark.key, mark.at))
                    }
                // A geração muda na restauração; a marca nova já foi gerada acima quando a conversa ainda era reconhecível.
                OwnerMarkKind.DEVOLVIDA -> Unit
            }
        }
        return ValidatedBackup(
            services = parsed.services,
            professionals = parsed.professionals,
            professionalServices = professionalServices,
            clients = parsed.clients,
            hours = parsed.hours,
            blocks = parsed.blocks,
            appointments = appointments,
            bindings = bindings,
            humanSessions = humanSessions,
            ownerMarkEvents = ownerMarkEvents,
            restoredPreferences = parsed.restoredPreferences,
            settings = parsed.settings ?: BotSettingsEntity(paused = true),
            permitirEncaixe = permitirEncaixe,
        )
    }

    private fun readServiceRow(stream: JsonStream, seenKeys: MutableSet<String>): ServiceEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var id: String? = null
        var name: String? = null
        var durationMinutes: Int? = null
        var priceCents: Long? = null
        var active: Boolean? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "id" -> id = readStrictString(stream, "id", maxLength = MAX_RESTORED_ID_LENGTH)
                "name" -> name = readStrictString(stream, "name", maxLength = MAX_RESTORED_NAME_LENGTH)
                "durationMinutes" -> durationMinutes = readStrictInt(stream, "durationMinutes")
                "priceCents" -> priceCents = readStrictLong(stream, "priceCents")
                "active" -> active = readStrictFlag(stream, "active")
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        return ServiceEntity(
            id = requireField(id, "id"),
            name = requireField(name, "name"),
            durationMinutes = requireField(durationMinutes, "durationMinutes"),
            priceCents = requireField(priceCents, "priceCents"),
            active = requireField(active, "active"),
        )
    }

    private fun readProfessionalRow(stream: JsonStream, seenKeys: MutableSet<String>): ProfessionalEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var id: String? = null
        var name: String? = null
        var active: Boolean? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "id" -> id = readStrictString(stream, "id", maxLength = MAX_RESTORED_ID_LENGTH)
                "name" -> name = readStrictString(stream, "name", maxLength = MAX_RESTORED_NAME_LENGTH)
                "active" -> active = readStrictFlag(stream, "active")
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        return ProfessionalEntity(
            id = requireField(id, "id"),
            name = requireField(name, "name"),
            active = requireField(active, "active"),
        )
    }

    private fun readProfessionalServiceRow(stream: JsonStream, seenKeys: MutableSet<String>): ProfessionalServiceEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var professionalId: String? = null
        var serviceId: String? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "professionalId" -> professionalId = readStrictString(stream, "professionalId", maxLength = MAX_RESTORED_ID_LENGTH)
                "serviceId" -> serviceId = readStrictString(stream, "serviceId", maxLength = MAX_RESTORED_ID_LENGTH)
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        return ProfessionalServiceEntity(
            professionalId = requireField(professionalId, "professionalId"),
            serviceId = requireField(serviceId, "serviceId"),
        )
    }

    private fun readClientRow(stream: JsonStream, seenKeys: MutableSet<String>): ClientEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var id: String? = null
        var name: String? = null
        var phone: String? = null
        var source: String? = null
        var nameConfirmed = true
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "id" -> id = readStrictString(stream, "id", maxLength = MAX_RESTORED_ID_LENGTH)
                "name" -> name = readStrictString(stream, "name", maxLength = MAX_RESTORED_CLIENT_NAME_LENGTH)
                "phone" -> phone = readStrictString(stream, "phone", allowBlank = true, maxLength = MAX_RESTORED_CLIENT_PHONE_LENGTH)
                "source" -> {
                    source = if (skipIfNull(stream)) {
                        null
                    } else {
                        readStrictString(stream, "source", allowBlank = true, maxLength = MAX_RESTORED_CLIENT_SOURCE_LENGTH).takeIf { it.isNotBlank() }
                    }
                }
                "nameConfirmed" -> {
                    nameConfirmed = if (skipIfNull(stream)) true else readStrictFlag(stream, "nameConfirmed")
                }
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        return ClientEntity(
            id = requireField(id, "id"),
            name = requireField(name, "name"),
            phone = requireField(phone, "phone"),
            source = source,
            nameConfirmed = nameConfirmed,
        )
    }

    private fun readWorkingHoursRow(stream: JsonStream, seenKeys: MutableSet<String>): WorkingHoursEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var id: String? = null
        var professionalId: String? = null
        var dayOfWeek: Int? = null
        var startMinute: Int? = null
        var endMinute: Int? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "id" -> id = readStrictString(stream, "id", maxLength = MAX_RESTORED_ID_LENGTH)
                "professionalId" -> professionalId = readStrictString(stream, "professionalId", maxLength = MAX_RESTORED_ID_LENGTH)
                "dayOfWeek" -> dayOfWeek = readStrictInt(stream, "dayOfWeek")
                "startMinute" -> startMinute = readStrictInt(stream, "startMinute")
                "endMinute" -> endMinute = readStrictInt(stream, "endMinute")
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        return WorkingHoursEntity(
            id = requireField(id, "id"),
            professionalId = requireField(professionalId, "professionalId"),
            dayOfWeek = requireField(dayOfWeek, "dayOfWeek"),
            startMinute = requireField(startMinute, "startMinute"),
            endMinute = requireField(endMinute, "endMinute"),
        )
    }

    private fun readTimeBlockRow(stream: JsonStream, seenKeys: MutableSet<String>): TimeBlockEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var id: String? = null
        var professionalId: String? = null
        var startsAtEpochMs: Long? = null
        var endsAtEpochMs: Long? = null
        var reason: String? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "id" -> id = readStrictString(stream, "id", maxLength = MAX_RESTORED_ID_LENGTH)
                "professionalId" -> professionalId = readStrictString(stream, "professionalId", maxLength = MAX_RESTORED_ID_LENGTH)
                "startsAtEpochMs" -> startsAtEpochMs = readStrictLong(stream, "startsAtEpochMs")
                "endsAtEpochMs" -> endsAtEpochMs = readStrictLong(stream, "endsAtEpochMs")
                "reason" -> reason = readStrictString(stream, "reason", allowBlank = true, maxLength = MAX_RESTORED_TIME_BLOCK_REASON_LENGTH)
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        val start = requireField(startsAtEpochMs, "startsAtEpochMs")
        val end = requireField(endsAtEpochMs, "endsAtEpochMs")
        require(start >= 0L && end > start) { "Invalid time block interval" }
        return TimeBlockEntity(
            id = requireField(id, "id"),
            professionalId = requireField(professionalId, "professionalId"),
            startsAtEpochMs = start,
            endsAtEpochMs = end,
            reason = requireField(reason, "reason"),
        )
    }

    private fun readAppointmentRow(stream: JsonStream, seenKeys: MutableSet<String>): RawAppointment {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var id: String? = null
        var clientId: String? = null
        var professionalId: String? = null
        var serviceId: String? = null
        var startsAtEpochMs: Long? = null
        var endsAtEpochMs: Long? = null
        var status: String? = null
        var priceCents: Long? = null
        var priceFrozen: Boolean? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "id" -> id = readStrictString(stream, "id", maxLength = MAX_RESTORED_ID_LENGTH)
                "clientId" -> clientId = readStrictString(stream, "clientId", maxLength = MAX_RESTORED_ID_LENGTH)
                "professionalId" -> professionalId = readStrictString(stream, "professionalId", maxLength = MAX_RESTORED_ID_LENGTH)
                "serviceId" -> serviceId = readStrictString(stream, "serviceId", maxLength = MAX_RESTORED_ID_LENGTH)
                "startsAtEpochMs" -> startsAtEpochMs = readStrictLong(stream, "startsAtEpochMs")
                "endsAtEpochMs" -> endsAtEpochMs = readStrictLong(stream, "endsAtEpochMs")
                "status" -> status = readStrictString(stream, "status", maxLength = MAX_RESTORED_SHORT_TOKEN_LENGTH)
                "priceCents" -> {
                    if (!skipIfNull(stream)) {
                        val parsedPrice = readStrictLong(stream, "priceCents")
                        require(parsedPrice >= 0L) { "Invalid appointment price" }
                        priceCents = parsedPrice
                    }
                }
                "priceFrozen" -> {
                    if (!skipIfNull(stream)) {
                        priceFrozen = readStrictFlag(stream, "priceFrozen")
                    }
                }
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        val start = requireField(startsAtEpochMs, "startsAtEpochMs")
        val end = requireField(endsAtEpochMs, "endsAtEpochMs")
        val resolvedStatus = requireField(status, "status")
        require(start >= 0L && end > start) { "Invalid appointment interval" }
        require(resolvedStatus in VALID_APPOINTMENT_STATUSES) { "Invalid appointment status" }
        return RawAppointment(
            id = requireField(id, "id"),
            clientId = requireField(clientId, "clientId"),
            professionalId = requireField(professionalId, "professionalId"),
            serviceId = requireField(serviceId, "serviceId"),
            startsAtEpochMs = start,
            endsAtEpochMs = end,
            status = resolvedStatus,
            priceCents = priceCents,
            priceFrozen = priceFrozen,
        )
    }

    private fun readBotSettingsRow(stream: JsonStream, seenKeys: MutableSet<String>): BotSettingsEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var singleton: Long? = null
        var pausedPresent = false
        var timezone: String? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "singleton" -> singleton = readStrictLong(stream, "singleton")
                "paused" -> {
                    readStrictFlag(stream, "paused") // Validate the stored value even though restored automation always stays paused.
                    pausedPresent = true
                }
                "timezone" -> timezone = readStrictString(stream, "timezone", allowBlank = true, maxLength = MAX_RESTORED_TIMEZONE_LENGTH)
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        require(requireField(singleton, "singleton") == 1L) { "Invalid settings identity" }
        require(pausedPresent) { "Invalid boolean field: paused" }
        val resolvedTimezone = requireField(timezone, "timezone").trim().ifEmpty { DEFAULT_STORE_ZONE.id }
        try {
            ZoneId.of(resolvedTimezone)
        } catch (_: java.time.DateTimeException) {
            throw IllegalArgumentException("Invalid business timezone")
        }
        return BotSettingsEntity(paused = true, timezone = resolvedTimezone)
    }

    private fun readMessagingBindingRow(
        stream: JsonStream,
        seenConversationIds: MutableSet<String>,
        nowMs: Long,
        seenKeys: MutableSet<String>,
    ): RawBinding? {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var conversationId: String? = null
        var displayLabel: String? = null
        var clientId: String? = null
        var wasPaused = false
        var blocked = false
        var lastSeenAt = 0L
        var automationSince = 0L
        var lastProcessedAt = 0L
        var invalidStreak = 0
        var pausedAt: Long? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "conversationId" -> conversationId = readStrictString(stream, "conversationId", maxLength = MAX_RESTORED_ID_LENGTH)
                "displayLabel" -> displayLabel = safeTake(readStrictString(stream, "displayLabel", allowBlank = true, maxLength = MAX_RESTORED_DISPLAY_LABEL_LENGTH), 120)
                "clientId" -> {
                    clientId = if (skipIfNull(stream)) {
                        null
                    } else {
                        readStrictString(stream, "clientId", allowBlank = true, maxLength = MAX_RESTORED_ID_LENGTH).takeIf { it.isNotBlank() }
                    }
                }
                "paused" -> wasPaused = if (skipIfNull(stream)) false else readStrictFlag(stream, "paused")
                "blocked" -> blocked = if (skipIfNull(stream)) false else readStrictFlag(stream, "blocked")
                "lastSeenAt" -> {
                    if (skipIfNull(stream)) {
                        lastSeenAt = 0L
                    } else {
                        val parsedLastSeenAt = readStrictLong(stream, "lastSeenAt")
                        require(parsedLastSeenAt >= 0L) { "Invalid lastSeenAt" }
                        lastSeenAt = parsedLastSeenAt.coerceAtMost(nowMs)
                    }
                }
                "automationSince" -> {
                    if (skipIfNull(stream)) {
                        automationSince = 0L
                    } else {
                        val parsedAutomationSince = readStrictLong(stream, "automationSince")
                        require(parsedAutomationSince >= 0L) { "Invalid automationSince" }
                        automationSince = parsedAutomationSince
                    }
                }
                "lastProcessedAt" -> {
                    if (skipIfNull(stream)) {
                        lastProcessedAt = 0L
                    } else {
                        val parsedLastProcessedAt = readStrictLong(stream, "lastProcessedAt")
                        require(parsedLastProcessedAt >= 0L) { "Invalid lastProcessedAt" }
                        lastProcessedAt = parsedLastProcessedAt
                    }
                }
                "invalidStreak" -> {
                    if (skipIfNull(stream)) {
                        invalidStreak = 0
                    } else {
                        val parsedInvalidStreak = readStrictInt(stream, "invalidStreak")
                        require(parsedInvalidStreak >= 0) { "Invalid invalidStreak" }
                        invalidStreak = parsedInvalidStreak
                    }
                }
                "pausedAt" -> {
                    if (skipIfNull(stream)) {
                        pausedAt = null
                    } else {
                        val parsedPausedAt = readStrictLong(stream, "pausedAt")
                        require(parsedPausedAt >= 0L) { "Invalid pausedAt" }
                        pausedAt = parsedPausedAt
                    }
                }
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        val resolvedId = requireField(conversationId, "conversationId")
        require(seenConversationIds.add(resolvedId)) { "Duplicate backup identity" }
        if (!WA_CONVERSATION_ID.matches(resolvedId)) return null
        return RawBinding(
            conversationId = resolvedId,
            displayLabel = requireField(displayLabel, "displayLabel"),
            clientId = clientId,
            wasPaused = wasPaused,
            blocked = blocked,
            lastSeenAt = lastSeenAt,
            automationSince = automationSince,
            lastProcessedAt = lastProcessedAt,
            invalidStreak = invalidStreak,
            pausedAt = pausedAt,
        )
    }

    private fun readHumanSessions(
        stream: JsonStream,
        nowMs: Long,
        out: MutableMap<String, RawHumanSession>,
        seenKeys: MutableSet<String>,
    ) {
        stream.beginArray()
        while (stream.hasNext()) {
            if (stream.peek() != JsonToken.BEGIN_OBJECT) {
                stream.skipValue()
                continue
            }
            stream.beginObject()
            seenKeys.clear()
            var conversationId: String? = null
            var clientId: String? = null
            var step: String? = null
            var updatedAt: Long? = null
            while (stream.hasNext()) {
                val fieldName = stream.nextName()
                require(seenKeys.add(fieldName)) { "Duplicate backup field" }
                when (fieldName) {
                    "conversationId" -> {
                        conversationId = if (stream.peek() == JsonToken.STRING) {
                            val value = stream.nextString()
                            require(!hasNulOrUnpairedSurrogate(value)) { "Invalid text field: conversationId" }
                            value.takeIf { it.length <= MAX_RESTORED_ID_LENGTH }
                        } else {
                            stream.skipValue()
                            null
                        }
                    }
                    "clientId" -> {
                        clientId = if (stream.peek() == JsonToken.STRING) {
                            val value = stream.nextString()
                            require(!hasNulOrUnpairedSurrogate(value)) { "Invalid text field: clientId" }
                            value.takeIf { it.length <= MAX_RESTORED_ID_LENGTH }
                        } else {
                            stream.skipValue()
                            null
                        }
                    }
                    "step" -> {
                        step = if (stream.peek() == JsonToken.STRING) {
                            val value = stream.nextString()
                            require(!hasNulOrUnpairedSurrogate(value)) { "Invalid text field: step" }
                            value.takeIf { it.length <= MAX_RESTORED_SHORT_TOKEN_LENGTH }
                        } else {
                            stream.skipValue()
                            null
                        }
                    }
                    "updatedAt" -> {
                        updatedAt = if (stream.peek() == JsonToken.NUMBER) {
                            stream.nextString().toLongOrNull()
                        } else {
                            stream.skipValue()
                            null
                        }
                    }
                    else -> stream.skipValue()
                }
            }
            stream.endObject()
            if (step == "HUMAN" &&
                conversationId != null &&
                WA_CONVERSATION_ID.matches(conversationId) &&
                !clientId.isNullOrBlank()
            ) {
                if (!out.containsKey(conversationId) && out.size >= MAX_HUMAN_SESSIONS) {
                    throw BackupValidationException(BackupValidationError.TOO_MANY_RECORDS)
                }
                val safeUpdatedAt = when {
                    updatedAt == null || updatedAt <= 0L -> 0L
                    updatedAt - nowMs > FUTURE_GENERATION_TOLERANCE_MS -> 0L
                    updatedAt > nowMs -> nowMs
                    else -> updatedAt
                }
                out.putIfAbsent(conversationId, RawHumanSession(clientId = clientId, updatedAt = safeUpdatedAt))
            }
        }
        stream.endArray()
    }

    private fun readConversationPreferencesRow(stream: JsonStream, seenKeys: MutableSet<String>): ConversationPreferencesEntity {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        val defaults = ConversationPreferencesEntity()
        var singleton: Long? = null
        var timeoutMinutes = defaults.timeoutMinutes
        var greeting = defaults.greeting
        var invalidInput = defaults.invalidInput
        var metricsConsent = defaults.metricsConsent
        var menusOnly = defaults.menusOnly
        var stylePresetId = defaults.stylePresetId
        var styleEmojis = defaults.styleEmojis
        var styleFormal = defaults.styleFormal
        var styleConcise = defaults.styleConcise
        var frameStyle = defaults.frameStyle
        var frameTitle = defaults.frameTitle
        var paymentMode = defaults.paymentMode
        var pixKey = defaults.pixKey
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "singleton" -> singleton = readStrictLong(stream, "singleton")
                "timeoutMinutes" -> if (!skipIfNull(stream)) timeoutMinutes = readStrictInt(stream, "timeoutMinutes")
                "greeting" -> if (!skipIfNull(stream)) greeting = readStrictString(stream, "greeting", maxLength = MAX_RESTORED_MESSAGE_TEXT_LENGTH)
                "invalidInput" -> if (!skipIfNull(stream)) invalidInput = readStrictString(stream, "invalidInput", maxLength = MAX_RESTORED_MESSAGE_TEXT_LENGTH)
                "metricsConsent" -> if (!skipIfNull(stream)) metricsConsent = readStrictFlag(stream, "metricsConsent")
                "menusOnly" -> if (!skipIfNull(stream)) menusOnly = readStrictFlag(stream, "menusOnly")
                "stylePresetId" -> if (!skipIfNull(stream)) stylePresetId = readStrictString(stream, "stylePresetId", maxLength = MAX_RESTORED_SHORT_TOKEN_LENGTH)
                "styleEmojis" -> if (!skipIfNull(stream)) styleEmojis = readStrictFlag(stream, "styleEmojis")
                "styleFormal" -> if (!skipIfNull(stream)) styleFormal = readStrictFlag(stream, "styleFormal")
                "styleConcise" -> if (!skipIfNull(stream)) styleConcise = readStrictFlag(stream, "styleConcise")
                "frameStyle" -> if (!skipIfNull(stream)) frameStyle = readStrictString(stream, "frameStyle", maxLength = MAX_RESTORED_SHORT_TOKEN_LENGTH)
                "frameTitle" -> if (!skipIfNull(stream)) frameTitle = readStrictString(stream, "frameTitle", allowBlank = true, maxLength = MAX_RESTORED_FRAME_TITLE_LENGTH)
                "paymentMode" -> if (!skipIfNull(stream)) paymentMode = readStrictString(stream, "paymentMode", maxLength = MAX_RESTORED_SHORT_TOKEN_LENGTH)
                "pixKey" -> if (!skipIfNull(stream)) pixKey = readStrictString(stream, "pixKey", allowBlank = true, maxLength = MAX_RESTORED_PIX_KEY_LENGTH)
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        require(requireField(singleton, "singleton") == 1L) { "Invalid conversation preferences identity" }
        // Legacy greeting/invalidInput texts are unused by the robot and stay default; metrics consent is LGPD per-device.
        return ConversationPreferencesEntity(
            singleton = 1,
            timeoutMinutes = timeoutMinutes,
            greeting = greeting,
            invalidInput = invalidInput,
            metricsConsent = metricsConsent,
            menusOnly = menusOnly,
            stylePresetId = stylePresetId,
            styleEmojis = styleEmojis,
            styleFormal = styleFormal,
            styleConcise = styleConcise,
            frameStyle = frameStyle,
            frameTitle = frameTitle,
            paymentMode = paymentMode,
            pixKey = pixKey,
        ).copy(
            metricsConsent = false,
            greeting = defaults.greeting,
            invalidInput = defaults.invalidInput,
        )
    }

    private fun validateConversationMetricsRow(
        stream: JsonStream,
        seenSources: MutableSet<String>,
        seenKeys: MutableSet<String>,
    ) {
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup row" }
        stream.beginObject()
        seenKeys.clear()
        var source: String? = null
        var started: Long? = null
        var completed: Long? = null
        var failed: Long? = null
        var human: Long? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "source" -> source = readStrictString(stream, "source", maxLength = MAX_RESTORED_SHORT_TOKEN_LENGTH)
                "started" -> started = readStrictLong(stream, "started")
                "completed" -> completed = readStrictLong(stream, "completed")
                "failed" -> failed = readStrictLong(stream, "failed")
                "human" -> human = readStrictLong(stream, "human")
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        val resolvedSource = requireField(source, "source")
        require(seenSources.add(resolvedSource)) { "Duplicate backup identity" }
        when (resolvedSource) {
            "simulator", "operational" -> ConversationMetricsEntity(
                source = resolvedSource,
                started = requireField(started, "started"),
                completed = requireField(completed, "completed"),
                failed = requireField(failed, "failed"),
                human = requireField(human, "human"),
            )
            else -> throw IllegalArgumentException("Invalid conversation metrics source")
        }
    }

    private fun readSettings(stream: JsonStream): Boolean? {
        if (skipIfNull(stream)) return null
        require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup settings" }
        stream.beginObject()
        val seenKeys = HashSet<String>()
        var permitirEncaixe: Boolean? = null
        while (stream.hasNext()) {
            val fieldName = stream.nextName()
            require(seenKeys.add(fieldName)) { "Duplicate backup field" }
            when (fieldName) {
                "permitirEncaixe" -> {
                    permitirEncaixe = if (skipIfNull(stream)) {
                        null
                    } else {
                        if (stream.peek() != JsonToken.BOOLEAN) {
                            throw IllegalArgumentException("Invalid boolean field: permitirEncaixe")
                        }
                        stream.nextBoolean()
                    }
                }
                else -> stream.skipValue()
            }
        }
        stream.endObject()
        return permitirEncaixe
    }

    private fun readOwnerMarks(
        stream: JsonStream,
        countRestorableRow: () -> Unit,
    ): List<RawOwnerMark> {
        if (skipIfNull(stream)) return emptyList()
        require(stream.peek() == JsonToken.BEGIN_ARRAY) { "Invalid backup ownerMarks" }
        val seenKeys = HashSet<String>()
        val rowSeenFields = HashSet<String>(4)
        val marks = ArrayList<RawOwnerMark>()
        stream.beginArray()
        while (stream.hasNext()) {
            countRestorableRow()
            require(stream.peek() == JsonToken.BEGIN_OBJECT) { "Invalid backup ownerMark row" }
            stream.beginObject()
            rowSeenFields.clear()
            var key: String? = null
            var at: Long? = null
            while (stream.hasNext()) {
                val fieldName = stream.nextName()
                require(rowSeenFields.add(fieldName)) { "Duplicate backup field" }
                when (fieldName) {
                    "key" -> key = readStrictString(stream, "key", maxLength = MAX_RESTORED_OWNER_MARK_KEY_LENGTH)
                    "at" -> {
                        val parsedAt = readStrictLong(stream, "at")
                        require(parsedAt >= 0L) { "Invalid ownerMark timestamp" }
                        at = parsedAt
                    }
                    else -> stream.skipValue()
                }
            }
            stream.endObject()
            val resolvedKey = requireField(key, "key")
            val resolvedAt = requireField(at, "at")
            require(seenKeys.add(resolvedKey)) { "Duplicate backup identity" }
            parseOwnerMark(resolvedKey, resolvedAt)?.let { marks.add(it) }
        }
        stream.endArray()
        return marks
    }

    private fun parseOwnerMark(key: String, at: Long): RawOwnerMark? {
        if (at > MAX_OWNER_MARK_AT_MS) return null
        fun singleId(prefix: String, kind: OwnerMarkKind): RawOwnerMark? {
            val id = key.removePrefix(prefix)
            return if (WA_CONVERSATION_ID.matches(id)) RawOwnerMark(key, kind, id, at) else null
        }
        fun pairId(prefix: String, kind: OwnerMarkKind): RawOwnerMark? {
            val rest = key.removePrefix(prefix)
            val sep = rest.lastIndexOf(":wa:")
            if (sep <= 0) return null
            val marcadorId = rest.substring(0, sep)
            if (!WA_CONVERSATION_ID.matches(marcadorId) || !WA_CONVERSATION_ID.matches(rest.substring(sep + 1))) return null
            return RawOwnerMark(key, kind, marcadorId, at)
        }
        return when {
            key.startsWith(SOLTA_EVENT_PREFIX) -> singleId(SOLTA_EVENT_PREFIX, OwnerMarkKind.SOLTA)
            key.startsWith(MARCADO_EVENT_PREFIX) -> singleId(MARCADO_EVENT_PREFIX, OwnerMarkKind.MARCADO)
            key.startsWith(VARIOS_EVENT_PREFIX) -> singleId(VARIOS_EVENT_PREFIX, OwnerMarkKind.VARIOS)
            key.startsWith(JUNTO_EVENT_PREFIX) -> pairId(JUNTO_EVENT_PREFIX, OwnerMarkKind.JUNTO)
            key.startsWith(OUTRA_EVENT_PREFIX) -> pairId(OUTRA_EVENT_PREFIX, OwnerMarkKind.OUTRA)
            key.startsWith(SEPARADA_EVENT_PREFIX) -> singleId(SEPARADA_EVENT_PREFIX, OwnerMarkKind.SEPARADA)
            key.startsWith(DEVOLVIDA_EVENT_PREFIX) -> {
                val rest = key.removePrefix(DEVOLVIDA_EVENT_PREFIX)
                val sep = rest.lastIndexOf(':')
                if (sep <= 0) return null
                val conversationId = rest.substring(0, sep)
                val generationText = rest.substring(sep + 1)
                val generation = generationText.toLongOrNull() ?: return null
                if (generation <= 0L || generation.toString() != generationText) return null
                if (!WA_CONVERSATION_ID.matches(conversationId)) return null
                RawOwnerMark(key, OwnerMarkKind.DEVOLVIDA, conversationId, at)
            }
            else -> null
        }
    }

    private fun skipIfNull(stream: JsonStream): Boolean {
        if (stream.peek() == JsonToken.NULL) {
            stream.nextNull()
            return true
        }
        return false
    }

    private fun <T> requireField(value: T?, fieldName: String): T =
        value ?: throw IllegalArgumentException("Missing field: $fieldName")

    private fun readStrictString(
        stream: JsonStream,
        fieldName: String,
        allowBlank: Boolean = false,
        maxLength: Int = Int.MAX_VALUE,
    ): String {
        if (stream.peek() != JsonToken.STRING) {
            throw IllegalArgumentException("Invalid text field: $fieldName")
        }
        val value = stream.nextString()
        require(!hasNulOrUnpairedSurrogate(value)) { "Invalid text field: $fieldName" }
        require(allowBlank || value.isNotBlank()) { "Invalid text field: $fieldName" }
        require(value.length <= maxLength) { "Invalid text field: $fieldName" }
        return value
    }

    private fun hasNulOrUnpairedSurrogate(text: String): Boolean {
        var i = 0
        val length = text.length
        while (i < length) {
            val ch = text[i]
            if (ch == '\u0000') {
                return true
            } else if (ch.isHighSurrogate()) {
                if (i + 1 >= length || !text[i + 1].isLowSurrogate()) {
                    return true
                }
                i += 2
            } else if (ch.isLowSurrogate()) {
                return true
            } else {
                i += 1
            }
        }
        return false
    }

    private fun readStrictLong(stream: JsonStream, fieldName: String): Long {
        if (stream.peek() != JsonToken.NUMBER) {
            throw IllegalArgumentException("Invalid integer field: $fieldName")
        }
        return stream.nextString().toLongOrNull()
            ?: throw IllegalArgumentException("Invalid integer field: $fieldName")
    }

    private fun readStrictInt(stream: JsonStream, fieldName: String): Int {
        val value = readStrictLong(stream, fieldName)
        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Integer out of range: $fieldName" }
        return value.toInt()
    }

    private fun readStrictFlag(stream: JsonStream, fieldName: String): Boolean = when (stream.peek()) {
        JsonToken.BOOLEAN -> stream.nextBoolean()
        JsonToken.NUMBER -> {
            val number = readStrictLong(stream, fieldName)
            require(number == 0L || number == 1L) { "Invalid boolean field: $fieldName" }
            number == 1L
        }
        else -> throw IllegalArgumentException("Invalid boolean field: $fieldName")
    }

    private fun utf8ByteLength(text: String): Long {
        var bytes = 0L
        var i = 0
        val length = text.length
        while (i < length) {
            val c = text[i].code
            when {
                c < 0x80 -> bytes += 1L
                c < 0x800 -> bytes += 2L
                c in 0xD800..0xDBFF && i + 1 < length && text[i + 1].code in 0xDC00..0xDFFF -> {
                    bytes += 4L
                    i += 1
                }
                else -> bytes += 3L
            }
            i += 1
        }
        return bytes
    }

    internal suspend fun erase(
        context: Context? = null,
        manterGuardados: Boolean = false,
        beforeTransactionCommit: () -> Unit = {},
        onCleanupOutcome: (encaixeOk: Boolean, cutoffOk: Boolean) -> Unit = { _, _ -> },
    ): RestoreCompletion = withContextExactVm(Dispatchers.IO) {
        DataMaintenanceLock.withMaintenance {
            // "Apagar tudo" leva também os arquivos danificados já guardados; a foto é de ANTES, para não levar um que nasça agora.
            val alvo = resolveContext(context)
            val nome = db.openHelper.databaseName
            val guardados = if (manterGuardados || alvo == null || nome == null) emptyList() else BancoDanificado.guardados(alvo, nome)
            db.withTransaction {
                val writable = db.openHelper.writableDatabase
                for (name in WIPE_TABLES) {
                    writable.execSQL("DELETE FROM $name")
                }
                beforeTransactionCommit()
            }
            // Rebuild the file and then fold the write-ahead log into it, so deleted client data does not
            // linger in old pages. The rows are already gone at this point: a failure here (database busy)
            // must not surface as "your data was preserved", so it is best effort.
            // Must not be called from inside a caller's transaction (VACUUM would wait on its connection).
            val file = try {
                db.openHelper.writableDatabase
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (vm: VirtualMachineError) {
                throw vm
            } catch (_: Throwable) {
                null
            }
            if (file != null) {
                try {
                    if (!file.inTransaction()) file.execSQL("VACUUM")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (vm: VirtualMachineError) {
                    throw vm
                } catch (_: Throwable) {
                    // Melhor esforço após o commit do DELETE.
                }
            }
            if (file != null) {
                try {
                    file.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (vm: VirtualMachineError) {
                    throw vm
                } catch (_: Throwable) {
                    // Melhor esforço após o commit do DELETE.
                }
            }
            val sobrou = guardados.count { !it.delete() && it.exists() } > 0
            val targetContext = alvo
            val limpeza = if (targetContext != null) {
                // O banco já foi apagado: falha ao limpar a preferência de encaixe NUNCA pode subir como "dados preservados"
                // (nem pular a parada do robô, que vem depois). Vira "limpeza pendente", como na restauração.
                val encaixeLimpo = try {
                    limparPermitirEncaixe(targetContext)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Idem à restauração: o banco já foi apagado, então qualquer Error é limpeza pendente, nunca "falhou antes".
                    false
                }
                // Esvaziou `outbox`: registra o corte em "robot_watch" para ecos velhos do robô não pausarem conversas novas.
                val cutoffGravado = try {
                    RobotWatchState(targetContext).recordOwnSpeechCutoff(now().coerceAtLeast(0L))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                onCleanupOutcome(encaixeLimpo, cutoffGravado)
                if (encaixeLimpo && cutoffGravado) {
                    RestoreCompletion.COMPLETE
                } else {
                    RestoreCompletion.PREFERENCES_CLEANUP_PENDING
                }
            } else {
                RestoreCompletion.COMPLETE
            }
            if (sobrou) RestoreCompletion.PREFERENCES_CLEANUP_PENDING else limpeza
        }
    }
}
