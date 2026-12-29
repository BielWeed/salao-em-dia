package com.barberflow.app.diagnostics

import com.barberflow.app.data.AppDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class DiagnosticSafetySnapshot(
    val paused: Boolean,
    val operationalConsent: Boolean,
    val testConsent: Boolean,
    val listenerConnected: Boolean,
    val notificationPermission: Boolean,
    val licenseAllowed: Boolean,
    val androidApi: Int,
    val appVersionCode: Int,
)

data class DiagnosticOutboxCounts(
    val pending: Long, val sent: Long, val failed: Long,
    val uncertain: Long, val cancelled: Long, val unknown: Long,
)

data class DiagnosticSnapshot(
    val safety: DiagnosticSafetySnapshot,
    val schemaVersion: Int,
    val totalClients: Long,
    /** All stored appointments, including cancelled appointments. */
    val totalAppointments: Long,
    val outbox: DiagnosticOutboxCounts,
) {
    /** Explicit allowlist: no record, label, ID, raw state, diagnostic text or account content is serialized. */
    fun toJson(): String = JSONObject()
        .put("reportVersion", 1)
        .put("appVersionCode", safety.appVersionCode)
        .put("androidApi", safety.androidApi)
        .put("schemaVersion", schemaVersion)
        .put("safety", JSONObject()
            .put("paused", safety.paused)
            .put("operationalConsent", safety.operationalConsent)
            .put("testConsent", safety.testConsent)
            .put("listenerConnected", safety.listenerConnected)
            .put("notificationPermission", safety.notificationPermission)
            .put("licenseAllowed", safety.licenseAllowed))
        .put("totals", JSONObject()
            .put("clients", totalClients)
            .put("appointmentsIncludingCancelled", totalAppointments))
        .put("outbox", JSONObject()
            .put("pending", outbox.pending)
            .put("sent", outbox.sent)
            .put("failed", outbox.failed)
            .put("uncertain", outbox.uncertain)
            .put("cancelled", outbox.cancelled)
            .put("unknown", outbox.unknown))
        .toString(2)
}

object DiagnosticReport {
    /** Gancho mínimo para testes determinísticos de recarga; em produção fica `null`. */
    @Volatile
    internal var beforeSnapshotQueryForTest: (suspend () -> Unit)? = null

    private const val SNAPSHOT_SQL =
        "SELECT 'schema', NULL, user_version FROM pragma_user_version " +
            "UNION ALL " +
            "SELECT 'clients', NULL, COUNT(*) FROM clients " +
            "UNION ALL " +
            "SELECT 'appointments', NULL, COUNT(*) FROM appointments " +
            "UNION ALL " +
            "SELECT 'outbox', state, COUNT(*) FROM outbox GROUP BY state"

    /** Fixed SQL returns state counts only; unexpected status names never cross this boundary. */
    private fun readOutboxCounts(sqlite: SupportSQLiteDatabase): DiagnosticOutboxCounts {
        var pending = 0L
        var sent = 0L
        var failed = 0L
        var uncertain = 0L
        var cancelled = 0L
        var unknown = 0L
        sqlite.query("SELECT state, COUNT(*) FROM outbox GROUP BY state").use { cursor ->
            while (cursor.moveToNext()) {
                val state = if (cursor.isNull(0)) null else cursor.getString(0)
                val count = cursor.getLong(1)
                when (state) {
                    "PENDING" -> pending += count
                    "SENT" -> sent += count
                    "FAILED" -> failed += count
                    "UNCERTAIN" -> uncertain += count
                    "CANCELLED" -> cancelled += count
                    null -> Unit
                    else -> unknown += count
                }
            }
        }
        return DiagnosticOutboxCounts(pending, sent, failed, uncertain, cancelled, unknown)
    }

    /** Lightweight read-only outbox aggregation using `index_outbox_state`, without a write transaction. */
    suspend fun captureOutboxCounts(db: AppDatabase): DiagnosticOutboxCounts = withContext(Dispatchers.IO) {
        readOutboxCounts(db.openHelper.readableDatabase)
    }

    /** Counts and schema version form one read-only SQL snapshot; safety flags describe the caller's separately observed runtime state. */
    suspend fun capture(db: AppDatabase, safety: DiagnosticSafetySnapshot): DiagnosticSnapshot {
        require(safety.androidApi >= 26 && safety.appVersionCode >= 1) { "Invalid diagnostic environment" }
        return withContext(Dispatchers.IO) {
            var schemaVersion = 0
            var clients = 0L
            var appointments = 0L
            var pending = 0L
            var sent = 0L
            var failed = 0L
            var uncertain = 0L
            var cancelled = 0L
            var unknown = 0L
            var sawSchema = false
            var sawClients = false
            var sawAppointments = false
            beforeSnapshotQueryForTest?.invoke()
            db.openHelper.readableDatabase.query(SNAPSHOT_SQL).use { cursor ->
                while (cursor.moveToNext()) {
                    val section = cursor.getString(0)
                    val state = if (cursor.isNull(1)) null else cursor.getString(1)
                    val count = cursor.getLong(2)
                    when (section) {
                        "schema" -> {
                            schemaVersion = count.toInt()
                            sawSchema = true
                        }
                        "clients" -> {
                            clients = count
                            sawClients = true
                        }
                        "appointments" -> {
                            appointments = count
                            sawAppointments = true
                        }
                        "outbox" -> when (state) {
                            "PENDING" -> pending += count
                            "SENT" -> sent += count
                            "FAILED" -> failed += count
                            "UNCERTAIN" -> uncertain += count
                            "CANCELLED" -> cancelled += count
                            null -> Unit
                            else -> unknown += count
                        }
                    }
                }
            }
            check(sawSchema && sawClients && sawAppointments) { "Incomplete diagnostic snapshot" }
            DiagnosticSnapshot(
                safety,
                schemaVersion,
                clients,
                appointments,
                DiagnosticOutboxCounts(pending, sent, failed, uncertain, cancelled, unknown),
            )
        }
    }
}
