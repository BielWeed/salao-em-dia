package com.barberflow.app.diagnostics

import com.barberflow.app.data.AppDatabase
import androidx.room.withTransaction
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

    /** Counts form one database snapshot; safety flags describe the caller's separately observed runtime state. */
    suspend fun capture(db: AppDatabase, safety: DiagnosticSafetySnapshot): DiagnosticSnapshot {
        require(safety.androidApi >= 26 && safety.appVersionCode >= 1) { "Invalid diagnostic environment" }
        return withContext(Dispatchers.IO) {
            db.withTransaction {
                val sqlite = db.openHelper.readableDatabase
                val clients = sqlite.query("SELECT COUNT(*) FROM clients").use { cursor ->
                    check(cursor.moveToFirst()); cursor.getLong(0)
                }
                val appointments = sqlite.query("SELECT COUNT(*) FROM appointments").use { cursor ->
                    check(cursor.moveToFirst()); cursor.getLong(0)
                }
                val outbox = readOutboxCounts(sqlite)
                DiagnosticSnapshot(safety, sqlite.version, clients, appointments, outbox)
            }
        }
    }
}
