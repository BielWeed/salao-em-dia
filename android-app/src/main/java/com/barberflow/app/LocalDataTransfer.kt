package com.barberflow.app

import android.content.Context
import android.database.Cursor
import androidx.room.withTransaction
import com.barberflow.app.agenda.limparPermitirEncaixe
import com.barberflow.app.agenda.permitirEncaixe
import com.barberflow.app.agenda.salvarPermitirEncaixe
import com.barberflow.app.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

enum class BackupValidationError(val userMessage: String) {
    FILE_TOO_LARGE("Arquivo grande demais para restaurar (limite de 5 MB)."),
    TOO_MANY_RECORDS("Esta cópia passa do limite de 10 mil registros e não pode ser restaurada nesta versão."),
    NOT_BARBER_FLOW("Arquivo não é uma cópia do Salão em Dia."),
    NEWER_APP_VERSION("Esta cópia foi feita numa versão mais nova do app."),
    OLDER_UNSUPPORTED_VERSION("Esta cópia é de uma versão antiga demais e não pode ser restaurada."),
    CORRUPTED_DATA("Arquivo de cópia inválido ou corrompido. Nada foi alterado."),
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
        const val MAX_RESTORE_BYTES = 5 * 1024 * 1024
        const val MAX_RESTORE_RECORDS = 10_000
        private const val MIN_SUPPORTED_SCHEMA_VERSION = 2L
        private const val MAX_SUPPORTED_SCHEMA_VERSION = 13L
        private val WA_CONVERSATION_ID = Regex("wa:[0-9a-f]{64}")
        private val EXPORT_TABLES = listOf(
            "services", "professionals", "professional_services", "clients", "working_hours", "time_blocks", "appointments",
            "bot_settings", "conversation_sessions", "outbox", "messaging_bindings",
            "conversation_preferences", "conversation_metrics", "reminders", "local_audit_events",
            "conversation_menus", "message_templates",
        )
        private val WIPE_TABLES = listOf(
            "conversation_menus", "message_templates", "reminders", "local_audit_events",
            "conversation_metrics", "conversation_preferences", "messaging_bindings",
            "conversation_sessions", "outbox", "inbound_events", "booking_operations",
            "appointments", "working_hours", "time_blocks", "professional_services", "clients",
            "professionals", "services", "bot_settings",
        )

        /** Lê o arquivo de cópia respeitando o teto de 5 MB antes de qualquer alteração local. */
        fun readBackupStream(input: InputStream): String = input.use { stream ->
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
            bytes.toString("UTF-8")
        }
    }

    /** Size/record eligibility only; restore still validates row contents before changing any data. */
    data class ExportReport(val json: String, val supportsRestore: Boolean)

    private data class ValidatedBackup(
        val services: List<ServiceEntity>,
        val professionals: List<ProfessionalEntity>,
        val professionalServices: List<ProfessionalServiceEntity>,
        val clients: List<ClientEntity>,
        val hours: List<WorkingHoursEntity>,
        val blocks: List<TimeBlockEntity>,
        val appointments: List<AppointmentEntity>,
        val bindings: List<MessagingBindingEntity>,
        val restoredPreferences: ConversationPreferencesEntity?,
        val settings: BotSettingsEntity,
        val permitirEncaixe: Boolean?,
    )

    private fun resolveContext(override: Context?): Context? =
        override ?: context ?: AppDatabase.appContextFor(db)

    /** Explicit export contains customer data; caller must use a user-selected destination. */
    suspend fun exportJson(context: Context? = null): String = exportReport(context).json

    /** Exports all data even when the report must warn that restoration limits are exceeded. */
    suspend fun exportReport(context: Context? = null): ExportReport {
        coroutineContext.ensureActive()
        val targetContext = resolveContext(context)
        return withContext(Dispatchers.IO + NonCancellable) {
            val encaixeSetting = targetContext?.let { permitirEncaixe(it) }
            db.withTransaction {
                val tables = JSONObject()
                var recordCount = 0L
                for (name in EXPORT_TABLES) {
                    val rows = JSONArray()
                    db.openHelper.readableDatabase.query("SELECT * FROM $name").use { cursor ->
                        while (cursor.moveToNext()) {
                            val row = JSONObject()
                            cursor.columnNames.forEachIndexed { index, column ->
                                val value: Any = when (cursor.getType(index)) {
                                    Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                                    else -> cursor.getString(index)
                                }
                                row.put(column, value)
                            }
                            rows.put(row)
                        }
                    }
                    tables.put(name, rows)
                    recordCount += rows.length()
                }
                val document = JSONObject()
                    .put("application", "Salão em Dia")
                    .put("databaseVersion", db.openHelper.readableDatabase.version)
                    .put("exportedAt", Instant.ofEpochMilli(now().coerceAtLeast(0L)).toString())
                    .put("tables", tables)
                if (encaixeSetting != null) {
                    document.put("settings", JSONObject().put("permitirEncaixe", encaixeSetting))
                }
                val json = document.toString(2)
                ExportReport(
                    json,
                    supportsRestore = recordCount <= MAX_RESTORE_RECORDS &&
                        json.length <= MAX_RESTORE_BYTES &&
                        json.toByteArray(Charsets.UTF_8).size <= MAX_RESTORE_BYTES,
                )
            }
        }
    }

    /** Valida a cópia inteira sem alterar o banco nem pausar nada. Lança [BackupValidationException] se inválida. */
    fun validateBackup(json: String) {
        parseAndValidate(json)
    }

    /** Replaces business data atomically. Runtime delivery state is never replayed from a backup. */
    suspend fun restoreJson(json: String, context: Context? = null) = withContext(Dispatchers.IO) {
        val validated = parseAndValidate(json)
        val targetContext = resolveContext(context)
        DataMaintenanceLock.withMaintenance {
            db.withTransaction {
                // Table identifiers are fixed in code; no SQL is ever assembled from backup keys.
                val writable = db.openHelper.writableDatabase
                for (name in WIPE_TABLES) {
                    writable.execSQL("DELETE FROM $name")
                }
                val dao = db.dao()
                validated.services.forEach { dao.saveService(it) }
                validated.professionals.forEach { dao.saveProfessional(it) }
                if (validated.professionalServices.isNotEmpty()) {
                    dao.saveProfessionalServices(validated.professionalServices)
                }
                validated.clients.forEach { dao.saveClient(it) }
                validated.hours.forEach { dao.saveWorkingHours(it) }
                validated.blocks.forEach { dao.saveTimeBlock(it) }
                // Historical intervals survive changes to service duration, active flags and working hours.
                validated.appointments.forEach { dao.insertAppointment(it) }
                validated.bindings.forEach { dao.saveMessagingBinding(it) }
                validated.restoredPreferences?.let { dao.saveConversationPreferences(it) }
                dao.saveSettings(validated.settings)
            }
            if (targetContext != null) {
                val restoredPermitirEncaixe = validated.permitirEncaixe
                if (restoredPermitirEncaixe != null) {
                    salvarPermitirEncaixe(targetContext, restoredPermitirEncaixe)
                } else {
                    limparPermitirEncaixe(targetContext)
                }
            }
        }
    }

    private fun parseAndValidate(json: String): ValidatedBackup {
        if (json.length > MAX_RESTORE_BYTES || json.toByteArray(Charsets.UTF_8).size > MAX_RESTORE_BYTES) {
            throw BackupValidationException(BackupValidationError.FILE_TOO_LARGE)
        }
        val root = try {
            val parser = JSONTokener(json)
            val document = parser.nextValue() as? JSONObject
                ?: throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW)
            if (parser.nextClean() != '\u0000') {
                throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW)
            }
            document
        } catch (e: BackupValidationException) {
            throw e
        } catch (e: JSONException) {
            throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW, cause = e)
        }
        val application = root.opt("application") as? String
        if (application != "Salão em Dia") {
            throw BackupValidationException(BackupValidationError.NOT_BARBER_FLOW)
        }
        val rawVersion = root.opt("databaseVersion")
        if (rawVersion !is Int && rawVersion !is Long) {
            throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
        }
        val databaseVersion = (rawVersion as Number).toLong()
        when {
            databaseVersion > MAX_SUPPORTED_SCHEMA_VERSION ->
                throw BackupValidationException(BackupValidationError.NEWER_APP_VERSION)
            databaseVersion < MIN_SUPPORTED_SCHEMA_VERSION ->
                throw BackupValidationException(BackupValidationError.OLDER_UNSUPPORTED_VERSION)
        }
        try {
            try { Instant.parse(root.text("exportedAt")) }
            catch (e: java.time.DateTimeException) {
                throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
            }
            val tables = root.opt("tables") as? JSONObject
                ?: throw BackupValidationException(BackupValidationError.CORRUPTED_DATA)
            val requiredTables = setOf("services", "professionals", "clients", "working_hours", "time_blocks", "appointments", "bot_settings")
            val allowedTables = requiredTables + setOf("professional_services", "conversation_sessions", "outbox", "messaging_bindings", "conversation_preferences", "conversation_metrics", "reminders", "local_audit_events", "conversation_menus", "message_templates")
            val names = tables.keys().asSequence().toSet()
            require(names.containsAll(requiredTables) && allowedTables.containsAll(names)) { "Invalid backup tables" }
            var count = 0
            for (name in names) {
                val rows = tables.opt(name) as? JSONArray ?: throw IllegalArgumentException("Invalid backup table")
                count += rows.length()
                if (count > MAX_RESTORE_RECORDS) {
                    throw BackupValidationException(BackupValidationError.TOO_MANY_RECORDS)
                }
            }
            fun rows(name: String): List<JSONObject> {
                val values = tables.opt(name) as JSONArray
                return (0 until values.length()).map { values.opt(it) as? JSONObject ?: throw IllegalArgumentException("Invalid backup row") }
            }
            val services = rows("services").map { ServiceEntity(it.text("id"), it.text("name"), it.intValue("durationMinutes"), it.integer("priceCents"), it.flag("active")) }
            val professionals = rows("professionals").map { ProfessionalEntity(it.text("id"), it.text("name"), it.flag("active")) }
            val clients = rows("clients").map {
                val rawSource = it.opt("source")
                val source = when {
                    rawSource == null || rawSource == JSONObject.NULL -> null
                    rawSource is String -> rawSource.takeIf { value -> value.isNotBlank() }
                    else -> throw IllegalArgumentException("Invalid text field: source")
                }
                val nameConfirmed = if (it.has("nameConfirmed") && !it.isNull("nameConfirmed")) it.flag("nameConfirmed") else true
                ClientEntity(it.text("id"), it.text("name"), it.text("phone", allowBlank = true), source, nameConfirmed)
            }
            val hours = rows("working_hours").map { WorkingHoursEntity(it.text("id"), it.text("professionalId"), it.intValue("dayOfWeek"), it.intValue("startMinute"), it.intValue("endMinute")) }
            val blocks = rows("time_blocks").map { TimeBlockEntity(it.text("id"), it.text("professionalId"), it.integer("startsAtEpochMs"), it.integer("endsAtEpochMs"), it.text("reason", allowBlank = true)) }
            val appointments = rows("appointments").map { AppointmentEntity(it.text("id"), it.text("clientId"), it.text("professionalId"), it.text("serviceId"), it.integer("startsAtEpochMs"), it.integer("endsAtEpochMs"), it.text("status")) }
            val settingsRows = rows("bot_settings")
            require(settingsRows.size <= 1) { "Duplicate bot settings" }
            val settings = settingsRows.singleOrNull()?.let {
                require(it.integer("singleton") == 1L) { "Invalid settings identity" }
                it.flag("paused") // Validate the stored value even though restored automation always stays paused.
                val timezone = it.text("timezone")
                try { ZoneId.of(timezone) }
                catch (_: java.time.DateTimeException) { throw IllegalArgumentException("Invalid business timezone") }
                BotSettingsEntity(paused = true, timezone = timezone)
            } ?: BotSettingsEntity(paused = true)

            val serviceIds = uniqueIds(services.map { it.id })
            val professionalIds = uniqueIds(professionals.map { it.id })
            val professionalServices = if (!tables.has("professional_services")) {
                // Backups anteriores (v2..v11) não tinham a tabela: materializa todos os pares para manter compatibilidade.
                professionals.flatMap { professional ->
                    services.map { service ->
                        ProfessionalServiceEntity(professionalId = professional.id, serviceId = service.id)
                    }
                }
            } else {
                val parsed = rows("professional_services").map { row ->
                    ProfessionalServiceEntity(
                        professionalId = row.text("professionalId"),
                        serviceId = row.text("serviceId"),
                    )
                }
                require(parsed.toSet().size == parsed.size) { "Duplicate professional service link" }
                parsed.filter { it.professionalId in professionalIds && it.serviceId in serviceIds }
            }
            val clientIds = uniqueIds(clients.map { it.id })
            uniqueIds(hours.map { it.id })
            uniqueIds(blocks.map { it.id })
            uniqueIds(appointments.map { it.id })
            require(hours.all { it.professionalId in professionalIds } && blocks.all { it.professionalId in professionalIds }) { "Missing professional reference" }
            for (appointment in appointments) {
                require(appointment.clientId in clientIds && appointment.professionalId in professionalIds && appointment.serviceId in serviceIds) { "Missing appointment reference" }
                require(appointment.endsAtEpochMs > appointment.startsAtEpochMs) { "Invalid appointment interval" }
                require(appointment.status in setOf("CONFIRMED", "CANCELLED")) { "Invalid appointment status" }
            }
            appointments.filter { it.status == "CONFIRMED" }.groupBy { it.professionalId }.values.forEach { bookings ->
                val sorted = bookings.sortedBy { it.startsAtEpochMs }
                require(sorted.zipWithNext().all { (first, second) -> first.endsAtEpochMs <= second.startsAtEpochMs }) { "Overlapping confirmed appointments" }
            }
            val nowMs = now().coerceAtLeast(0L)
            val bindingRows = if (tables.has("messaging_bindings")) rows("messaging_bindings") else emptyList()
            uniqueIds(bindingRows.map { it.text("conversationId") })
            val bindings = bindingRows.mapNotNull {
                val conversationId = it.text("conversationId")
                if (!WA_CONVERSATION_ID.matches(conversationId)) return@mapNotNull null
                val displayLabel = it.text("displayLabel", allowBlank = true).take(120)
                val rawClientId = it.opt("clientId")
                val rawClient = when {
                    rawClientId == null || rawClientId == JSONObject.NULL -> null
                    rawClientId is String -> rawClientId.takeIf { value -> value.isNotBlank() }
                    else -> throw IllegalArgumentException("Invalid text field: clientId")
                }
                val wasPaused = if (it.has("paused") && !it.isNull("paused")) it.flag("paused") else false
                val blocked = if (it.has("blocked") && !it.isNull("blocked")) it.flag("blocked") else false
                val lastSeenAt = if (it.has("lastSeenAt") && !it.isNull("lastSeenAt")) {
                    it.integer("lastSeenAt").coerceIn(0L, nowMs)
                } else 0L
                if (it.has("automationSince") && !it.isNull("automationSince")) it.integer("automationSince")
                if (it.has("lastProcessedAt") && !it.isNull("lastProcessedAt")) it.integer("lastProcessedAt")
                if (it.has("invalidStreak") && !it.isNull("invalidStreak")) it.intValue("invalidStreak")
                val resolvedClientId = rawClient?.takeIf { id -> id in clientIds }
                val manuallyPausedUnlinked = rawClient == null && wasPaused
                if (!blocked && resolvedClientId == null && !manuallyPausedUnlinked) return@mapNotNull null
                MessagingBindingEntity(
                    conversationId = conversationId,
                    displayLabel = displayLabel,
                    clientId = resolvedClientId,
                    paused = true,
                    lastSeenAt = lastSeenAt,
                    // Nunca herda automationSince no futuro (relógio adiantado) nem reprocessa histórico anterior ao restore.
                    automationSince = nowMs,
                    lastProcessedAt = 0L,
                    blocked = blocked,
                    invalidStreak = 0,
                )
            }
            val preferenceRows = if (tables.has("conversation_preferences")) rows("conversation_preferences") else emptyList()
            require(preferenceRows.size <= 1) { "Duplicate conversation preferences" }
            val defaultPreferences = ConversationPreferencesEntity()
            val preferences = preferenceRows.singleOrNull()?.let {
                require(it.integer("singleton") == 1L) { "Invalid conversation preferences identity" }
                ConversationPreferencesEntity(
                    singleton = 1,
                    timeoutMinutes = if (it.has("timeoutMinutes") && !it.isNull("timeoutMinutes")) it.intValue("timeoutMinutes") else defaultPreferences.timeoutMinutes,
                    greeting = if (it.has("greeting") && !it.isNull("greeting")) it.text("greeting") else defaultPreferences.greeting,
                    invalidInput = if (it.has("invalidInput") && !it.isNull("invalidInput")) it.text("invalidInput") else defaultPreferences.invalidInput,
                    metricsConsent = if (it.has("metricsConsent") && !it.isNull("metricsConsent")) it.flag("metricsConsent") else defaultPreferences.metricsConsent,
                    menusOnly = if (it.has("menusOnly") && !it.isNull("menusOnly")) it.flag("menusOnly") else defaultPreferences.menusOnly,
                    stylePresetId = if (it.has("stylePresetId") && !it.isNull("stylePresetId")) it.text("stylePresetId") else defaultPreferences.stylePresetId,
                    styleEmojis = if (it.has("styleEmojis") && !it.isNull("styleEmojis")) it.flag("styleEmojis") else defaultPreferences.styleEmojis,
                    styleFormal = if (it.has("styleFormal") && !it.isNull("styleFormal")) it.flag("styleFormal") else defaultPreferences.styleFormal,
                    styleConcise = if (it.has("styleConcise") && !it.isNull("styleConcise")) it.flag("styleConcise") else defaultPreferences.styleConcise,
                    frameStyle = if (it.has("frameStyle") && !it.isNull("frameStyle")) it.text("frameStyle") else defaultPreferences.frameStyle,
                    frameTitle = if (it.has("frameTitle") && !it.isNull("frameTitle")) it.text("frameTitle", allowBlank = true) else defaultPreferences.frameTitle,
                    paymentMode = if (it.has("paymentMode") && !it.isNull("paymentMode")) it.text("paymentMode") else defaultPreferences.paymentMode,
                    pixKey = if (it.has("pixKey") && !it.isNull("pixKey")) it.text("pixKey", allowBlank = true) else defaultPreferences.pixKey,
                )
            }
            val metricRows = if (tables.has("conversation_metrics")) rows("conversation_metrics") else emptyList()
            uniqueIds(metricRows.map { it.text("source") })
            // Counter rows are validated so a malformed backup is rejected as a whole, but never imported:
            // metrics consent is an act on this device (LGPD) and is not restored from a file, so neither are
            // the counters it guards. Legacy greeting/invalidInput texts are unused by the robot and stay default.
            metricRows.forEach {
                when (val source = it.text("source")) {
                    "simulator", "operational" -> ConversationMetricsEntity(
                        source = source,
                        started = it.integer("started"),
                        completed = it.integer("completed"),
                        failed = it.integer("failed"),
                        human = it.integer("human"),
                    )
                    else -> throw IllegalArgumentException("Invalid conversation metrics source")
                }
            }
            val restoredPreferences = preferences?.copy(
                metricsConsent = false,
                greeting = defaultPreferences.greeting,
                invalidInput = defaultPreferences.invalidInput,
            )
            val permitirEncaixe = if (root.has("settings") && !root.isNull("settings")) {
                val settingsJson = root.opt("settings") as? JSONObject
                    ?: throw IllegalArgumentException("Invalid backup settings")
                if (settingsJson.has("permitirEncaixe") && !settingsJson.isNull("permitirEncaixe")) {
                    val raw = settingsJson.opt("permitirEncaixe")
                    require(raw is Boolean) { "Invalid boolean field: permitirEncaixe" }
                    raw
                } else {
                    null
                }
            } else {
                null
            }
            return ValidatedBackup(
                services = services,
                professionals = professionals,
                professionalServices = professionalServices,
                clients = clients,
                hours = hours,
                blocks = blocks,
                appointments = appointments,
                bindings = bindings,
                restoredPreferences = restoredPreferences,
                settings = settings,
                permitirEncaixe = permitirEncaixe,
            )
        } catch (e: BackupValidationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw BackupValidationException(BackupValidationError.CORRUPTED_DATA, cause = e)
        }
    }

    private fun uniqueIds(ids: List<String>): Set<String> = ids.toSet().also {
        require(it.size == ids.size) { "Duplicate backup identity" }
    }

    private fun JSONObject.text(name: String, allowBlank: Boolean = false): String {
        val value = opt(name)
        require(value is String && (allowBlank || value.isNotBlank())) { "Invalid text field: $name" }
        return value
    }

    private fun JSONObject.integer(name: String): Long {
        val value = opt(name)
        require(value is Int || value is Long) { "Invalid integer field: $name" }
        return (value as Number).toLong()
    }

    private fun JSONObject.intValue(name: String): Int {
        val value = integer(name)
        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Integer out of range: $name" }
        return value.toInt()
    }

    private fun JSONObject.flag(name: String): Boolean {
        val value = opt(name)
        if (value is Boolean) return value
        val number = integer(name)
        require(number == 0L || number == 1L) { "Invalid boolean field: $name" }
        return number == 1L
    }

    suspend fun erase(context: Context? = null) = withContext(Dispatchers.IO) {
        DataMaintenanceLock.withMaintenance {
            db.withTransaction {
                val writable = db.openHelper.writableDatabase
                for (name in WIPE_TABLES) {
                    writable.execSQL("DELETE FROM $name")
                }
            }
            // Rebuild the file and then fold the write-ahead log into it, so deleted client data does not
            // linger in old pages. The rows are already gone at this point: a failure here (database busy)
            // must not surface as "your data was preserved", so it is best effort.
            // Must not be called from inside a caller's transaction (VACUUM would wait on its connection).
            val file = runCatching { db.openHelper.writableDatabase }.getOrNull()
            if (file != null) runCatching { if (!file.inTransaction()) file.execSQL("VACUUM") }
            if (file != null) runCatching { file.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() } }
            val targetContext = resolveContext(context)
            if (targetContext != null) {
                limparPermitirEncaixe(targetContext)
            }
        }
    }
}
