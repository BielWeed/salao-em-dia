package com.barberflow.app.data

import androidx.room.*
import android.content.Context
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.conversation.ConversationMenuDao
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.domain.ProfessionalServiceLink
import com.barberflow.app.domain.eligibleProfessionals as domainEligibleProfessionals
import com.barberflow.app.domain.eligibleServicesForProfessional as domainEligibleServicesForProfessional
import com.barberflow.app.domain.offerableServices as domainOfferableServices
import com.barberflow.app.domain.performs
import com.barberflow.app.messaging.safeTake

@Entity(
    tableName = "appointments",
    indices = [
        Index("professionalId"),
        Index("clientId"),
        Index(value = ["startsAtEpochMs"]),
        Index(value = ["status", "startsAtEpochMs", "endsAtEpochMs"]),
        Index(value = ["professionalId", "status", "startsAtEpochMs", "endsAtEpochMs"]),
        Index(value = ["clientId", "status", "startsAtEpochMs"]),
        Index(value = ["professionalId", "status", "endsAtEpochMs"]),
        Index(value = ["status", "endsAtEpochMs"]),
        Index(value = ["serviceId", "status", "startsAtEpochMs"]),
    ],
)
data class AppointmentEntity(
    @PrimaryKey val id: String,
    val clientId: String,
    val professionalId: String,
    val serviceId: String,
    val startsAtEpochMs: Long,
    val endsAtEpochMs: Long,
    val status: String,
    @ColumnInfo(defaultValue = "0") val priceCents: Long = 0,
    @ColumnInfo(defaultValue = "0") val priceFrozen: Boolean = false,
)

/**
 * Preço efetivo em centavos de um agendamento: usa o valor congelado no momento da marcação
 * (`priceFrozen` ou legado `priceCents > 0`) e, quando não há preço congelado (`!priceFrozen && 0`),
 * cai no preço atual do serviço.
 */
fun effectivePriceCents(appointment: AppointmentEntity, service: ServiceEntity?): Long =
    if (appointment.priceFrozen || appointment.priceCents > 0L) appointment.priceCents.coerceAtLeast(0L)
    else (service?.priceCents ?: 0L).coerceAtLeast(0L)

@Entity(tableName = "reminders", foreignKeys = [ForeignKey(entity = AppointmentEntity::class,
    parentColumns = ["id"], childColumns = ["appointmentId"], onDelete = ForeignKey.CASCADE)],
    indices = [
        Index("appointmentId"),
        Index(value = ["requestKey"], unique = true),
        Index(value = ["dueAtEpochMs"]),
        Index(value = ["appointmentId", "status"]),
        Index(value = ["status", "dueAtEpochMs", "id"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.ASC]),
    ])
data class ReminderEntity(@PrimaryKey val id: String, val appointmentId: String, val dueAtEpochMs: Long,
    val status: String, val requestKey: String,
    @ColumnInfo(defaultValue = "0") val appointmentStartsAtEpochMs: Long = 0) {
    init {
        require(id.isNotBlank() && appointmentId.isNotBlank() && dueAtEpochMs > 0 && appointmentStartsAtEpochMs >= 0)
        require(status in setOf("PENDING", "DONE", "CANCELLED") && requestKey.isNotBlank() && requestKey.length <= 128)
    }
}

@Entity(
    tableName = "local_audit_events",
    indices = [
        Index("appointmentId"),
        Index("occurredAt"),
        Index(value = ["occurredAt", "id"], orders = [Index.Order.DESC, Index.Order.ASC]),
    ],
)
data class AuditEventEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val appointmentId: String?,
    val occurredAt: Long,
    val clientId: String? = null,
) {
    init {
        require(id.isNotBlank() && kind in setOf("BOOKED", "CANCELLED", "RESCHEDULED", "CLIENT_CHANGED") && occurredAt >= 0)
        require(appointmentId == null || appointmentId.isNotBlank())
        require(clientId == null || clientId.isNotBlank())
    }
}

@Entity(tableName = "inbound_events", indices = [Index(value = ["receivedAt"])])
data class InboundEventEntity(@PrimaryKey val eventKey: String, val receivedAt: Long)

@Entity(
    tableName = "outbox",
    indices = [
        Index(value = ["deduplicationKey"], unique = true),
        Index(value = ["conversationId", "state"]),
        Index(value = ["state"]),
        Index(value = ["conversationId"]),
    ],
)
data class OutboxEntity(@PrimaryKey val id: String, val conversationId: String, val body: String, val deduplicationKey: String, val state: String = "PENDING", val attempts: Int = 0, @ColumnInfo(defaultValue = "0") val nextAttemptAt: Long = 0)

@Entity(tableName = "bot_settings")
data class BotSettingsEntity(@PrimaryKey val singleton: Int = 1, val paused: Boolean = true, val timezone: String = "America/Sao_Paulo")

@Entity(tableName = "conversation_preferences")
data class ConversationPreferencesEntity(@PrimaryKey val singleton: Int = 1, val timeoutMinutes: Int = 30,
    val greeting: String = "Olá!", val invalidInput: String = "Não entendi.", val metricsConsent: Boolean = false,
    @ColumnInfo(defaultValue = "0") val menusOnly: Boolean = false,
    @ColumnInfo(defaultValue = "'PADRAO'") val stylePresetId: String = "PADRAO",
    @ColumnInfo(defaultValue = "1") val styleEmojis: Boolean = true,
    @ColumnInfo(defaultValue = "0") val styleFormal: Boolean = false,
    @ColumnInfo(defaultValue = "0") val styleConcise: Boolean = false,
    // Sem uso desde 15/12/2026: moldura removida; coluna mantida para não exigir migração.
    @ColumnInfo(defaultValue = "'NENHUMA'") val frameStyle: String = "NENHUMA",
    // Desde 18/12/2026: nome do salão, gravado com a marca BUSINESS_NAME_MARK na frente (ver businessNameOf).
    // Título de moldura antigo (sem a marca), inclusive vindo de cópia de segurança antiga, é ignorado.
    @ColumnInfo(defaultValue = "''") val frameTitle: String = "",
    @ColumnInfo(defaultValue = "'BARBEARIA'") val paymentMode: String = "BARBEARIA",
    @ColumnInfo(defaultValue = "''") val pixKey: String = "") {
    init {
        require(singleton == 1 && timeoutMinutes in 1..120)
        require(greeting.isNotBlank() && greeting.length <= 240 && invalidInput.isNotBlank() && invalidInput.length <= 240)
        require(frameTitle.length <= 60)
        require(stylePresetId in setOf("PADRAO", "FORMAL", "DESCONTRAIDO", "ENXUTO", "PERSONALIZADO"))
        require(frameStyle in setOf("NENHUMA", "CLASSICA", "ARREDONDADA", "DUPLA", "TRACEJADA", "PONTILHADA", "MINIMA", "ESTRELAS", "SETAS", "PESOS", "SOMBRITA"))
        require(paymentMode in setOf("BARBEARIA", "PIX"))
        require(pixKey.length <= 77 && pixKey.none { it == '\n' || it == '\r' })
    }
}

@Entity(tableName = "conversation_metrics")
data class ConversationMetricsEntity(@PrimaryKey val source: String, val started: Long = 0,
    val completed: Long = 0, val failed: Long = 0, val human: Long = 0) {
    init { require(source in setOf("simulator", "operational") && listOf(started, completed, failed, human).all { it >= 0 }) }
}

@Entity(
    tableName = "messaging_bindings",
    indices = [
        Index(value = ["clientId", "blocked"]),
        Index(value = ["lastSeenAt"]),
        Index(value = ["blocked", "lastSeenAt"]),
    ],
)
data class MessagingBindingEntity(
    @PrimaryKey val conversationId: String,
    val displayLabel: String,
    val clientId: String?,
    val paused: Boolean,
    val lastSeenAt: Long,
    val automationSince: Long = 0,
    val lastProcessedAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val blocked: Boolean = false,
    @ColumnInfo(defaultValue = "0") val invalidStreak: Int = 0,
    @ColumnInfo(defaultValue = "0") val pausedAt: Long = 0,
)

@Entity(tableName = "services")
data class ServiceEntity(@PrimaryKey val id: String, val name: String, val durationMinutes: Int, val priceCents: Long, val active: Boolean = true) {
    init { com.barberflow.app.domain.Service(id, name, durationMinutes, priceCents) }
}

@Entity(tableName = "professionals")
data class ProfessionalEntity(@PrimaryKey val id: String, val name: String, val active: Boolean = true) {
    init { com.barberflow.app.domain.Professional(id, name, active) }
}

@Entity(
    tableName = "professional_services",
    primaryKeys = ["professionalId", "serviceId"],
    foreignKeys = [
        ForeignKey(
            entity = ProfessionalEntity::class,
            parentColumns = ["id"],
            childColumns = ["professionalId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ServiceEntity::class,
            parentColumns = ["id"],
            childColumns = ["serviceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("serviceId")],
)
data class ProfessionalServiceEntity(
    override val professionalId: String,
    override val serviceId: String,
) : ProfessionalServiceLink {
    init {
        require(professionalId.isNotBlank())
        require(serviceId.isNotBlank())
    }
}

@Entity(tableName = "clients", indices = [Index(value = ["name"]), Index(value = ["source"])])
data class ClientEntity(
    @PrimaryKey val id: String,
    val name: String,
    val phone: String,
    val source: String? = null,
    @ColumnInfo(defaultValue = "1") val nameConfirmed: Boolean = true,
) {
    init { require(id.isNotBlank()); require(name.isNotBlank()) }
}

/** ISO weekday 1=Monday, 7=Sunday; intervals within a local business day. */
@Entity(tableName = "working_hours", indices = [Index("professionalId")])
data class WorkingHoursEntity(@PrimaryKey val id: String, val professionalId: String, val dayOfWeek: Int, val startMinute: Int, val endMinute: Int) {
    init { require(id.isNotBlank()); require(professionalId.isNotBlank()); require(dayOfWeek in 1..7); require(startMinute in 0..1439); require(endMinute in 1..1440 && endMinute > startMinute) }
}

@Entity(
    tableName = "time_blocks",
    indices = [
        Index("professionalId"),
        Index(value = ["startsAtEpochMs", "endsAtEpochMs"]),
        Index(value = ["professionalId", "startsAtEpochMs", "endsAtEpochMs"]),
        Index(value = ["endsAtEpochMs"]),
        Index(value = ["professionalId", "endsAtEpochMs"]),
    ],
)
data class TimeBlockEntity(@PrimaryKey val id: String, val professionalId: String, val startsAtEpochMs: Long, val endsAtEpochMs: Long, val reason: String) {
    init { require(id.isNotBlank()); require(professionalId.isNotBlank()); require(endsAtEpochMs > startsAtEpochMs) }
}

@Entity(tableName = "booking_operations")
data class BookingOperationEntity(@PrimaryKey val id: String, val appointmentId: String, val startsAtEpochMs: Long, val endsAtEpochMs: Long)

@Entity(
    tableName = "conversation_sessions",
    indices = [
        Index(value = ["clientId"]),
        Index(value = ["updatedAt"]),
        Index(value = ["step"]),
        Index(value = ["step", "updatedAt", "conversationId"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.ASC]),
    ],
)
data class ConversationSessionEntity(
    @PrimaryKey val conversationId: String, val clientId: String, val step: String,
    val service: String?, val professional: String?, val date: String?, val time: String?,
    val paused: Boolean, val updatedAt: Long, val bookingKey: String,
    @ColumnInfo(defaultValue = "'BOOK'") val mode: String = "BOOK", val targetAppointmentId: String? = null
)

@Dao interface BarberDao {
    @Query("SELECT * FROM reminders ORDER BY dueAtEpochMs,id") fun reminders(): Flow<List<ReminderEntity>>
    @Query(
        "SELECT * FROM (" +
            "SELECT * FROM (SELECT * FROM reminders WHERE status='PENDING' ORDER BY dueAtEpochMs ASC, id ASC LIMIT 101) " +
            "UNION ALL " +
            "SELECT * FROM (SELECT * FROM reminders WHERE status='DONE' ORDER BY dueAtEpochMs DESC, id ASC LIMIT 101) " +
            "UNION ALL " +
            "SELECT * FROM (SELECT * FROM reminders WHERE status='CANCELLED' ORDER BY dueAtEpochMs DESC, id ASC LIMIT 101)" +
            ") " +
            "ORDER BY CASE WHEN status='PENDING' THEN 0 ELSE 1 END," +
            "CASE WHEN status='PENDING' THEN dueAtEpochMs ELSE 0 END ASC," +
            "CASE WHEN status='PENDING' THEN 0 ELSE dueAtEpochMs END DESC,id LIMIT 101",
    )
    fun displayReminders(): Flow<List<ReminderEntity>>
    @Query("SELECT * FROM reminders WHERE id=:id") suspend fun reminder(id: String): ReminderEntity?
    @Query("SELECT * FROM reminders WHERE requestKey=:key") suspend fun reminderByKey(key: String): ReminderEntity?
    @Insert suspend fun insertReminder(value: ReminderEntity)
    @Query("UPDATE reminders SET status=:status WHERE id=:id AND status='PENDING'") suspend fun finishReminder(id: String, status: String): Int
    @Query("UPDATE reminders SET status='CANCELLED' WHERE appointmentId=:id AND status='PENDING'") suspend fun cancelPendingReminders(id: String): Int
    @Query("SELECT COUNT(*) FROM reminders WHERE appointmentId=:id AND status='PENDING'") suspend fun pendingReminderCount(id: String): Int
    @Query("SELECT * FROM local_audit_events ORDER BY occurredAt DESC,id LIMIT 101") fun auditEvents(): Flow<List<AuditEventEntity>>
    @Insert suspend fun insertAuditEvent(value: AuditEventEntity)
    @Query("SELECT * FROM conversation_preferences WHERE singleton=1") suspend fun conversationPreferences(): ConversationPreferencesEntity?
    @Query("SELECT * FROM conversation_preferences WHERE singleton=1") fun conversationPreferencesFlow(): Flow<ConversationPreferencesEntity?>
    @Upsert suspend fun saveConversationPreferences(value: ConversationPreferencesEntity)
    @Query("SELECT * FROM conversation_metrics WHERE source=:source") suspend fun conversationMetrics(source: String): ConversationMetricsEntity?
    @Query("SELECT * FROM conversation_metrics ORDER BY source") fun conversationMetricsFlow(): Flow<List<ConversationMetricsEntity>>
    @Upsert suspend fun saveConversationMetrics(value: ConversationMetricsEntity)
    @Query("DELETE FROM conversation_metrics") suspend fun clearConversationMetrics()
    @Query("SELECT * FROM messaging_bindings WHERE conversationId=:id") suspend fun messagingBinding(id: String): MessagingBindingEntity?
    @Query("SELECT * FROM messaging_bindings WHERE clientId=:clientId AND blocked = 0 ORDER BY conversationId") suspend fun bindingsForClient(clientId: String): List<MessagingBindingEntity>
    @Query("SELECT * FROM messaging_bindings ORDER BY lastSeenAt DESC,conversationId") fun messagingBindings(): Flow<List<MessagingBindingEntity>>
    @Query("SELECT * FROM messaging_bindings ORDER BY lastSeenAt DESC,conversationId") suspend fun allMessagingBindings(): List<MessagingBindingEntity>
    @Upsert suspend fun saveMessagingBinding(value: MessagingBindingEntity)
    @Upsert suspend fun saveMessagingBindings(values: List<MessagingBindingEntity>)
    @Query("DELETE FROM conversation_sessions WHERE conversationId=:id") suspend fun deleteConversation(id: String)
    @Query("DELETE FROM messaging_bindings WHERE clientId IS NULL AND blocked = 0 AND paused = 0 AND lastSeenAt<:before") suspend fun pruneUnknownBindings(before: Long)
    @Query("SELECT COUNT(*) FROM messaging_bindings WHERE clientId IS NULL AND blocked = 0 AND paused = 0") suspend fun unknownBindingCount(): Int
    @Query("SELECT COUNT(*) FROM appointments WHERE professionalId=:professionalId AND status='CONFIRMED' AND +startsAtEpochMs < :end AND endsAtEpochMs > :start")
    suspend fun overlapCount(professionalId: String, start: Long, end: Long): Int
    @Query("SELECT COUNT(*) FROM appointments WHERE professionalId=:professionalId AND status='CONFIRMED' AND endsAtEpochMs > :now AND +startsAtEpochMs < :end AND endsAtEpochMs > :start")
    suspend fun futureConfirmedOverlappingCount(professionalId: String, now: Long, start: Long, end: Long): Int
    @Query("SELECT * FROM appointments WHERE professionalId=:professionalId AND status='CONFIRMED' AND endsAtEpochMs > :now ORDER BY +startsAtEpochMs,id")
    suspend fun futureConfirmedAppointmentsForProfessional(professionalId: String, now: Long): List<AppointmentEntity>
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertAppointment(value: AppointmentEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertAppointments(values: List<AppointmentEntity>)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertEvent(value: InboundEventEntity): Long
    @Query("SELECT COUNT(*) FROM inbound_events WHERE eventKey=:eventKey") suspend fun inboundEventCount(eventKey: String): Int
    @Query("SELECT receivedAt FROM inbound_events WHERE eventKey=:eventKey") suspend fun inboundEventAt(eventKey: String): Long?
    @Query("SELECT * FROM inbound_events WHERE eventKey IN (:eventKeys)")
    suspend fun inboundEventsByKeys(eventKeys: List<String>): List<InboundEventEntity>
    /** A maior hora entre as chaves de [de] (inclusive) até [ate] (exclusive): usa o índice da chave, não varre a tabela. */
    @Query("SELECT MAX(receivedAt) FROM inbound_events WHERE eventKey>=:de AND eventKey<:ate") suspend fun ultimaHoraDeEventos(de: String, ate: String): Long?
    @Query("DELETE FROM inbound_events WHERE eventKey=:eventKey") suspend fun deleteInboundEvent(eventKey: String)
    /** As chaves de [de] (inclusive) até [ate] (exclusive), pelo índice da chave. */
    @Query("SELECT eventKey FROM inbound_events WHERE eventKey>=:de AND eventKey<:ate") suspend fun chavesDeEventos(de: String, ate: String): List<String>
    /** Remove eventos antigos de dedup preservando as 7 marcas permanentes do dono e as sentinelas de recuperação/limpeza (`[prefixo:, prefixo;)`). */
    @Query(
        "DELETE FROM inbound_events WHERE receivedAt < :before " +
            "AND NOT (eventKey >= 'devolvida:' AND eventKey < 'devolvida;') " +
            "AND NOT (eventKey >= 'separada:' AND eventKey < 'separada;') " +
            "AND NOT (eventKey >= 'solta:' AND eventKey < 'solta;') " +
            "AND NOT (eventKey >= 'varios:' AND eventKey < 'varios;') " +
            "AND NOT (eventKey >= 'marcado:' AND eventKey < 'marcado;') " +
            "AND NOT (eventKey >= 'junto:' AND eventKey < 'junto;') " +
            "AND NOT (eventKey >= 'outra:' AND eventKey < 'outra;') " +
            "AND NOT (eventKey >= 'dano_recuperado:' AND eventKey < 'dano_recuperado;') " +
            "AND NOT (eventKey >= 'copia_limpeza:' AND eventKey < 'copia_limpeza;')",
    )
    suspend fun pruneOldInboundEvents(before: Long): Int
    /** Remove envios terminais antigos mantendo os [keepRecent] mais recentes, `FAILED` reconhecidos (`nextAttemptAt = -1`) e conversas em `HUMAN`. */
    @Query(
        "DELETE FROM outbox " +
            "WHERE :keepRecent >= 0 " +
            "AND state IN ('SENT', 'CANCELLED', 'FAILED') " +
            "AND NOT (state = 'FAILED' AND nextAttemptAt = -1) " +
            "AND rowid <= (SELECT rowid FROM outbox ORDER BY rowid DESC LIMIT 1 OFFSET :keepRecent) " +
            "AND NOT EXISTS (SELECT 1 FROM conversation_sessions s WHERE s.conversationId = outbox.conversationId AND s.step = 'HUMAN')",
    )
    suspend fun pruneOldTerminalOutbox(keepRecent: Int = 1_000): Int
    /** Remove sessões não-`HUMAN` não pausadas mais antigas que [before]. */
    @Query("DELETE FROM conversation_sessions WHERE step != 'HUMAN' AND paused = 0 AND updatedAt < :before")
    suspend fun pruneOldNonHumanSessions(before: Long): Int
    /** Remove eventos de auditoria mais antigos que [before], mantendo pelo menos os [keepLatest] mais recentes. */
    @Query(
        "DELETE FROM local_audit_events " +
            "WHERE :keepLatest >= 0 " +
            "AND occurredAt < :before " +
            "AND id NOT IN (SELECT id FROM local_audit_events ORDER BY occurredAt DESC, id ASC LIMIT :keepLatest)",
    )
    suspend fun pruneOldAuditEvents(before: Long, keepLatest: Int = 1_000): Int
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertEvents(values: List<InboundEventEntity>)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun enqueue(value: OutboxEntity): Long
    @Query("SELECT * FROM bot_settings WHERE singleton=1") fun settings(): Flow<BotSettingsEntity?>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun saveSettings(value: BotSettingsEntity)
    @Query("SELECT * FROM bot_settings WHERE singleton=1") suspend fun settingsValue(): BotSettingsEntity?
    @Query(
        "SELECT CASE WHEN " +
            "EXISTS(SELECT 1 FROM services) OR " +
            "EXISTS(SELECT 1 FROM professionals) OR " +
            "EXISTS(SELECT 1 FROM appointments) OR " +
            "EXISTS(SELECT 1 FROM time_blocks) OR " +
            "EXISTS(SELECT 1 FROM clients) OR " +
            "EXISTS(SELECT 1 FROM messaging_bindings) OR " +
            "EXISTS(SELECT 1 FROM conversation_sessions) " +
            "THEN 1 ELSE 0 END",
    )
    suspend fun hasAnyBusinessData(): Int
    @Query("SELECT * FROM appointments ORDER BY startsAtEpochMs,id") fun appointments(): Flow<List<AppointmentEntity>>
    @Query("SELECT * FROM appointments WHERE status='CONFIRMED' AND startsAtEpochMs > :now ORDER BY startsAtEpochMs,id LIMIT :limit")
    suspend fun futureConfirmedAppointmentsStartingAfter(now: Long, limit: Int = 101): List<AppointmentEntity>
    @Query("SELECT * FROM appointments WHERE id IN (:ids)")
    suspend fun appointmentsByIds(ids: List<String>): List<AppointmentEntity>
    @Query("SELECT * FROM appointments WHERE status='CONFIRMED' AND +startsAtEpochMs < :end AND endsAtEpochMs > :start ORDER BY +startsAtEpochMs,id")
    suspend fun confirmedAppointmentsOverlapping(start: Long, end: Long): List<AppointmentEntity>
    @Query("SELECT * FROM appointments WHERE status='CONFIRMED' AND endsAtEpochMs > :now ORDER BY +startsAtEpochMs,id")
    suspend fun futureConfirmedAppointments(now: Long): List<AppointmentEntity>
    @Query("SELECT COUNT(*) FROM appointments WHERE serviceId=:serviceId AND status='CONFIRMED' AND startsAtEpochMs > :now")
    suspend fun futureConfirmedAppointmentCountForService(serviceId: String, now: Long): Int
    @Query("SELECT * FROM appointments WHERE id=:id") suspend fun appointment(id: String): AppointmentEntity?
    @Query("SELECT * FROM appointments WHERE clientId=:clientId AND status='CONFIRMED' AND startsAtEpochMs>=:now ORDER BY startsAtEpochMs,id") suspend fun upcoming(clientId: String, now: Long): List<AppointmentEntity>
    @Query("SELECT COUNT(*) FROM appointments WHERE id != :exceptId AND professionalId=:professionalId AND status='CONFIRMED' AND +startsAtEpochMs < :end AND endsAtEpochMs > :start") suspend fun conflicting(professionalId: String, start: Long, end: Long, exceptId: String): Int
    @Update suspend fun updateAppointment(value: AppointmentEntity)
    @Query("SELECT * FROM services ORDER BY name,id") fun services(): Flow<List<ServiceEntity>>
    @Query("SELECT * FROM services ORDER BY name,id") suspend fun allServices(): List<ServiceEntity>
    @Query("SELECT * FROM services WHERE active=1 ORDER BY name,id") suspend fun activeServices(): List<ServiceEntity>
    @Query("SELECT * FROM professionals WHERE active=1 ORDER BY name,id") suspend fun activeProfessionals(): List<ProfessionalEntity>
    @Query("SELECT * FROM professionals ORDER BY name,id") fun professionals(): Flow<List<ProfessionalEntity>>
    @Query("SELECT * FROM professionals ORDER BY name,id") suspend fun allProfessionals(): List<ProfessionalEntity>
    @Query("SELECT * FROM professional_services ORDER BY professionalId,serviceId") fun professionalServices(): Flow<List<ProfessionalServiceEntity>>
    @Query("SELECT * FROM professional_services ORDER BY professionalId,serviceId") suspend fun allProfessionalServices(): List<ProfessionalServiceEntity>
    @Query("SELECT * FROM professional_services WHERE professionalId=:professionalId ORDER BY serviceId") suspend fun professionalServicesForProfessional(professionalId: String): List<ProfessionalServiceEntity>
    @Query("SELECT * FROM professional_services WHERE serviceId=:serviceId ORDER BY professionalId") suspend fun professionalServicesForService(serviceId: String): List<ProfessionalServiceEntity>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun saveProfessionalService(value: ProfessionalServiceEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun saveProfessionalServices(values: List<ProfessionalServiceEntity>)
    @Query("DELETE FROM professional_services WHERE professionalId=:professionalId") suspend fun deleteServicesForProfessional(professionalId: String)
    @Query("DELETE FROM professional_services WHERE serviceId=:serviceId") suspend fun deleteProfessionalsForService(serviceId: String)
    @Query("DELETE FROM services WHERE id=:id") suspend fun deleteService(id: String)
    @Query("DELETE FROM professionals WHERE id=:id") suspend fun deleteProfessional(id: String)
    @Query("SELECT * FROM clients ORDER BY name,id") fun clients(): Flow<List<ClientEntity>>
    @Query("SELECT * FROM clients WHERE id IN (:ids)")
    suspend fun clientsByIds(ids: List<String>): List<ClientEntity>
    @Query("SELECT * FROM working_hours ORDER BY dayOfWeek,startMinute,id") fun workingHours(): Flow<List<WorkingHoursEntity>>
    @Query("SELECT * FROM working_hours ORDER BY dayOfWeek,startMinute,id") suspend fun allWorkingHours(): List<WorkingHoursEntity>
    @Query("SELECT * FROM time_blocks ORDER BY startsAtEpochMs,id") fun timeBlocks(): Flow<List<TimeBlockEntity>>
    @Query("SELECT * FROM time_blocks ORDER BY startsAtEpochMs,id") suspend fun allTimeBlocks(): List<TimeBlockEntity>
    @Query("SELECT * FROM time_blocks WHERE +startsAtEpochMs < :end AND endsAtEpochMs > :start ORDER BY +startsAtEpochMs,id")
    suspend fun timeBlocksOverlapping(start: Long, end: Long): List<TimeBlockEntity>
    @Query("SELECT * FROM services WHERE id=:id") suspend fun service(id: String): ServiceEntity?
    @Query("SELECT * FROM professionals WHERE id=:id") suspend fun professional(id: String): ProfessionalEntity?
    @Query("SELECT * FROM clients WHERE id=:id") suspend fun client(id: String): ClientEntity?
    @Query("SELECT * FROM working_hours WHERE professionalId=:id AND dayOfWeek=:day") suspend fun workingHoursFor(id: String, day: Int): List<WorkingHoursEntity>
    @Query("SELECT COUNT(*) FROM time_blocks WHERE professionalId=:id AND +startsAtEpochMs<:end AND endsAtEpochMs>:start") suspend fun blocked(id: String, start: Long, end: Long): Int
    @Upsert suspend fun saveService(value: ServiceEntity)
    @Upsert suspend fun saveServices(values: List<ServiceEntity>)
    @Upsert suspend fun saveProfessional(value: ProfessionalEntity)
    @Upsert suspend fun saveProfessionals(values: List<ProfessionalEntity>)
    @Upsert suspend fun saveClient(value: ClientEntity)
    @Upsert suspend fun saveClients(values: List<ClientEntity>)
    @Upsert suspend fun saveWorkingHours(value: WorkingHoursEntity)
    @Upsert suspend fun saveWorkingHoursList(values: List<WorkingHoursEntity>)
    @Upsert suspend fun saveTimeBlock(value: TimeBlockEntity)
    @Upsert suspend fun saveTimeBlocks(values: List<TimeBlockEntity>)
    @Query("DELETE FROM working_hours WHERE id=:id") suspend fun deleteWorkingHours(id: String)
    @Query("DELETE FROM time_blocks WHERE id=:id") suspend fun deleteTimeBlock(id: String)
    @Query("SELECT * FROM booking_operations WHERE id=:id") suspend fun bookingOperation(id: String): BookingOperationEntity?
    @Insert suspend fun recordOperation(value: BookingOperationEntity)
    @Query("SELECT * FROM conversation_sessions WHERE conversationId=:id") suspend fun conversation(id: String): ConversationSessionEntity?
    @Query("SELECT * FROM conversation_sessions ORDER BY updatedAt DESC,conversationId") fun conversations(): Flow<List<ConversationSessionEntity>>
    @Query("SELECT * FROM conversation_sessions WHERE step = 'HUMAN' ORDER BY updatedAt DESC,conversationId")
    fun humanConversationsFlow(): Flow<List<ConversationSessionEntity>>
    @Query("SELECT * FROM conversation_sessions ORDER BY updatedAt DESC,conversationId") suspend fun allConversations(): List<ConversationSessionEntity>
    @Upsert suspend fun saveConversation(value: ConversationSessionEntity)
    @Upsert suspend fun saveConversations(values: List<ConversationSessionEntity>)
    @Query("SELECT * FROM outbox ORDER BY rowid") suspend fun outboxMessages(): List<OutboxEntity>
    @Query("SELECT * FROM outbox WHERE conversationId=:id ORDER BY rowid DESC LIMIT MIN(MAX(:limit,0),100)") suspend fun outboxForConversation(id: String, limit: Int): List<OutboxEntity>
    @Query("SELECT * FROM outbox WHERE conversationId=:id AND state='PENDING' ORDER BY rowid LIMIT 100") suspend fun pendingOutboxForConversation(id: String): List<OutboxEntity>
    @Query("SELECT * FROM outbox WHERE conversationId=:id AND state='PENDING' AND deduplicationKey LIKE 'confirm:%' ORDER BY rowid") suspend fun pendingConfirmations(id: String): List<OutboxEntity>
    @Query("UPDATE outbox SET state='CANCELLED' WHERE conversationId=:id AND state='PENDING' AND deduplicationKey NOT LIKE 'confirm:%'") suspend fun cancelSupersededOutbox(id: String)
    @Query("UPDATE outbox SET state='CANCELLED' WHERE id=:id AND state='PENDING'") suspend fun cancelOutboxById(id: String): Int
    /** Outra resposta ocupa a linha que não saiu e acabou de ser cancelada na mesma transação: o id e o lugar na fila ficam. */
    @Query("UPDATE outbox SET state='PENDING', body=:body, attempts=0, nextAttemptAt=0 WHERE id=:id AND state='CANCELLED'") suspend fun replaceQueuedReply(id: String, body: String): Int
    @Query("UPDATE outbox SET state='CANCELLED' WHERE state IN ('PENDING', 'UNCERTAIN') AND deduplicationKey LIKE 'confirm:%' AND (instr(deduplicationKey, '|a:') = 0 OR substr(deduplicationKey, -length('|a:' || :appointmentId)) = ('|a:' || :appointmentId)) AND (conversationId IN (SELECT conversationId FROM messaging_bindings WHERE clientId=:clientId) OR conversationId IN (SELECT conversationId FROM conversation_sessions WHERE clientId=:clientId))") suspend fun cancelConfirmationsForAppointment(clientId: String, appointmentId: String): Int
    @Query("UPDATE outbox SET nextAttemptAt=0 WHERE id=:id AND state='PENDING'") suspend fun resetPendingOutboxBackoff(id: String): Int
    @Query("UPDATE outbox SET state='CANCELLED' WHERE conversationId=:id AND state='PENDING'") suspend fun cancelPendingOutbox(id: String)
    /** Avisos e lembretes do pedido de barbeiro (`handoff:`/`wait:`), do mais novo para o mais antigo. A hora vive na chave. */
    @Query("SELECT * FROM outbox WHERE conversationId=:id AND (deduplicationKey LIKE 'handoff:%' OR deduplicationKey LIKE 'wait:%') ORDER BY rowid DESC LIMIT 50") suspend fun humanNoticeRows(id: String): List<OutboxEntity>
    /**
     * Cancela o que está pendente, MENOS o aviso e o lembrete do pedido de barbeiro (esses só se cancelam por decisão própria) e
     * as confirmações de horário já gravado (`confirm:`): elas saem na mesma mensagem do aviso, ou o processador as cancela por
     * conta própria quando não são deste lote.
     */
    @Query("UPDATE outbox SET state='CANCELLED' WHERE conversationId=:id AND state='PENDING' AND deduplicationKey NOT LIKE 'handoff:%' AND deduplicationKey NOT LIKE 'wait:%' AND deduplicationKey NOT LIKE 'confirm:%'") suspend fun cancelPendingOutboxExceptHumanNoticesAndConfirmations(id: String)
    /** O texto que de fato foi entregue ao WhatsApp numa linha reivindicada (o aviso que leva a confirmação do horário junto). */
    @Query("UPDATE outbox SET body=:body WHERE id=:id AND state='UNCERTAIN'") suspend fun setClaimedOutboxBody(id: String, body: String): Int
    @Query("UPDATE outbox SET state='CANCELLED' WHERE state='PENDING'") suspend fun cancelAllPendingOutbox()
    @Query("SELECT * FROM outbox WHERE id=:id") suspend fun outboxMessage(id: String): OutboxEntity?
    @Query("SELECT * FROM outbox WHERE id IN (:ids)")
    suspend fun outboxMessagesByIds(ids: List<String>): List<OutboxEntity>
    /** A hora de um aviso/lembrete do pedido de barbeiro vive na chave; ao reivindicar a linha, ela passa a ser a hora do envio. */
    @Query("UPDATE outbox SET deduplicationKey=:key WHERE id=:id AND state='UNCERTAIN'") suspend fun rekeyClaimedOutbox(id: String, key: String): Int
    @Query("UPDATE outbox SET state='UNCERTAIN', attempts=attempts+1 WHERE id=:id AND state='PENDING' AND nextAttemptAt<=:now AND attempts<3") suspend fun claimOutbox(id: String, now: Long): Int
    @Query("UPDATE outbox SET state='PENDING', attempts=CASE WHEN attempts>0 THEN attempts-1 ELSE 0 END WHERE id=:id AND state='UNCERTAIN'") suspend fun unclaimOutbox(id: String): Int
    @Query("UPDATE outbox SET state='PENDING', attempts=CASE WHEN attempts>0 THEN attempts-1 ELSE 0 END, nextAttemptAt=:next WHERE id=:id AND state='UNCERTAIN'") suspend fun unclaimOutboxForRetry(id: String, next: Long): Int
    @Query("UPDATE outbox SET state='PENDING', nextAttemptAt=:next WHERE id=:id AND state='UNCERTAIN' AND attempts<3") suspend fun retryOutbox(id: String, next: Long): Int
    @Query("UPDATE outbox SET state=:state WHERE id=:id AND state='UNCERTAIN'") suspend fun finishOutbox(id: String, state: String)
    /** A linha que saiu não tem próxima tentativa: a coluna passa a guardar a hora do envio, para um "ok" escrito antes do resumo não valer. */
    @Query("UPDATE outbox SET nextAttemptAt=:at WHERE id=:id AND state='SENT'") suspend fun recordOutboxSentAt(id: String, at: Long)
    /** Alguém falou e o robô viu sem responder (áudio, foto, robô pausado, a dona): o "ok" que vier depois não vale para o que já tinha saído. */
    @Query("UPDATE outbox SET nextAttemptAt=0 WHERE conversationId=:conversationId AND state='SENT' AND nextAttemptAt<>0") suspend fun forgetOutboxSentAt(conversationId: String)
    /** O mesmo, só para o que saiu antes da mensagem escrita em [writtenAt]: a mensagem velha que segue na notificação não apaga a hora da resposta nova. */
    @Query("UPDATE outbox SET nextAttemptAt=0 WHERE conversationId=:conversationId AND state='SENT' AND nextAttemptAt>0 AND nextAttemptAt<:writtenAt") suspend fun forgetOutboxSentBefore(conversationId: String, writtenAt: Long)
    @Query("UPDATE outbox SET state='FAILED', nextAttemptAt=-1 WHERE state='UNCERTAIN'") suspend fun acknowledgeUncertainOutbox(): Int
    @Query(
        "SELECT " +
            "COALESCE(SUM(CASE WHEN state='PENDING' THEN 1 ELSE 0 END), 0) AS pending, " +
            "COALESCE(SUM(CASE WHEN state='SENT' THEN 1 ELSE 0 END), 0) AS sent, " +
            "COALESCE(SUM(CASE WHEN state='FAILED' THEN 1 ELSE 0 END), 0) AS failed, " +
            "COALESCE(SUM(CASE WHEN state='UNCERTAIN' THEN 1 ELSE 0 END), 0) AS uncertain, " +
            "COALESCE(SUM(CASE WHEN state='CANCELLED' THEN 1 ELSE 0 END), 0) AS cancelled, " +
            "COALESCE(SUM(CASE WHEN state NOT IN ('PENDING','SENT','FAILED','UNCERTAIN','CANCELLED') THEN 1 ELSE 0 END), 0) AS unknown " +
            "FROM outbox",
    )
    fun outboxCountsFlow(): Flow<DiagnosticOutboxCounts>
}

@Database(entities=[AppointmentEntity::class, InboundEventEntity::class, OutboxEntity::class, BotSettingsEntity::class,
    ServiceEntity::class, ProfessionalEntity::class, ProfessionalServiceEntity::class, ClientEntity::class, WorkingHoursEntity::class,
    TimeBlockEntity::class, BookingOperationEntity::class, ConversationSessionEntity::class, MessagingBindingEntity::class,
    ConversationPreferencesEntity::class, ConversationMetricsEntity::class, ReminderEntity::class, AuditEventEntity::class,
    ConversationMenuEntity::class, MessageTemplateEntity::class], version=19, exportSchema=true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun dao(): BarberDao
    abstract fun menus(): ConversationMenuDao
    abstract fun templates(): MessageTemplateDao
    abstract fun clientesDao(): ClientesDao
    companion object {
        @Volatile private var instance: AppDatabase? = null
        @Volatile private var instanceAppContext: Context? = null
        internal fun appContextFor(db: AppDatabase): Context? =
            if (instance === db) instanceAppContext else null

        internal fun openInstanceOrNull(): AppDatabase? = instance

        internal fun resetForTest() {
            synchronized(this) {
                val current = instance
                instance = null
                instanceAppContext = null
                runCatching { current?.close() }
            }
        }

        fun open(context: Context): AppDatabase = instance ?: synchronized(this) {
            val appContext = context.applicationContext ?: context
            instance ?: Room.databaseBuilder(appContext, AppDatabase::class.java, "barber-flow.db")
                .openHelperFactory(BancoDanificado.fabrica)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19).build().also {
                    instanceAppContext = appContext
                    instance = it
                }
        }
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_status_dueAtEpochMs_id ON reminders(status ASC, dueAtEpochMs DESC, id ASC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_serviceId_status_startsAtEpochMs ON appointments(serviceId, status, startsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_local_audit_events_occurredAt_id ON local_audit_events(occurredAt DESC, id ASC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_conversation_sessions_step_updatedAt_conversationId ON conversation_sessions(step ASC, updatedAt DESC, conversationId ASC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_time_blocks_endsAtEpochMs ON time_blocks(endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_time_blocks_professionalId_endsAtEpochMs ON time_blocks(professionalId, endsAtEpochMs)")
            }
        }
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_professionalId_status_endsAtEpochMs ON appointments(professionalId, status, endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_status_endsAtEpochMs ON appointments(status, endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_outbox_conversationId ON outbox(conversationId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_clients_source ON clients(source)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_inbound_events_receivedAt ON inbound_events(receivedAt)")
            }
        }
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_outbox_conversationId_state ON outbox(conversationId, state)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_outbox_state ON outbox(state)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messaging_bindings_clientId_blocked ON messaging_bindings(clientId, blocked)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messaging_bindings_lastSeenAt ON messaging_bindings(lastSeenAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messaging_bindings_blocked_lastSeenAt ON messaging_bindings(blocked, lastSeenAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_conversation_sessions_clientId ON conversation_sessions(clientId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_conversation_sessions_updatedAt ON conversation_sessions(updatedAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_conversation_sessions_step ON conversation_sessions(step)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_startsAtEpochMs ON appointments(startsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_status_startsAtEpochMs_endsAtEpochMs ON appointments(status, startsAtEpochMs, endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_professionalId_status_startsAtEpochMs_endsAtEpochMs ON appointments(professionalId, status, startsAtEpochMs, endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_appointments_clientId_status_startsAtEpochMs ON appointments(clientId, status, startsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_time_blocks_startsAtEpochMs_endsAtEpochMs ON time_blocks(startsAtEpochMs, endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_time_blocks_professionalId_startsAtEpochMs_endsAtEpochMs ON time_blocks(professionalId, startsAtEpochMs, endsAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_dueAtEpochMs ON reminders(dueAtEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_appointmentId_status ON reminders(appointmentId, status)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_clients_name ON clients(name)")
            }
        }
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE local_audit_events ADD COLUMN clientId TEXT")
                db.execSQL("ALTER TABLE appointments ADD COLUMN priceFrozen INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messaging_bindings ADD COLUMN pausedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE messaging_bindings SET pausedAt = CAST(strftime('%s','now') AS INTEGER) * 1000 " +
                        "WHERE paused = 1 AND blocked = 0 " +
                        "AND NOT (invalidStreak >= 3 AND EXISTS (SELECT 1 FROM conversation_sessions s WHERE s.conversationId = messaging_bindings.conversationId AND s.step = 'HUMAN'))",
                )
            }
        }
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE appointments ADD COLUMN priceCents INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE appointments SET priceCents = COALESCE((SELECT priceCents FROM services WHERE services.id = appointments.serviceId), 0)")
                db.execSQL("ALTER TABLE reminders ADD COLUMN appointmentStartsAtEpochMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE reminders SET appointmentStartsAtEpochMs = COALESCE((SELECT startsAtEpochMs FROM appointments WHERE appointments.id = reminders.appointmentId), 0)")
            }
        }
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN paymentMode TEXT NOT NULL DEFAULT 'BARBEARIA'")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN pixKey TEXT NOT NULL DEFAULT ''")
            }
        }
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS professional_services (professionalId TEXT NOT NULL, serviceId TEXT NOT NULL, PRIMARY KEY(professionalId, serviceId), FOREIGN KEY(professionalId) REFERENCES professionals(id) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(serviceId) REFERENCES services(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_professional_services_serviceId ON professional_services(serviceId)")
                db.execSQL("INSERT OR IGNORE INTO professional_services(professionalId, serviceId) SELECT p.id, s.id FROM professionals p CROSS JOIN services s")
            }
        }
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messaging_bindings ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messaging_bindings ADD COLUMN invalidStreak INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE clients ADD COLUMN source TEXT")
                db.execSQL("ALTER TABLE clients ADD COLUMN nameConfirmed INTEGER NOT NULL DEFAULT 1")
                db.execSQL("UPDATE messaging_bindings SET paused = 0 WHERE clientId IS NULL AND blocked = 0")
            }
        }
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN menusOnly INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN stylePresetId TEXT NOT NULL DEFAULT 'PADRAO'")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN styleEmojis INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN styleFormal INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN styleConcise INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN frameStyle TEXT NOT NULL DEFAULT 'NENHUMA'")
                db.execSQL("ALTER TABLE conversation_preferences ADD COLUMN frameTitle TEXT NOT NULL DEFAULT ''")
            }
        }
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS conversation_menus (conversationId TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL, itemsJson TEXT NOT NULL, createdAt INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS message_templates (`key` TEXT NOT NULL PRIMARY KEY, body TEXT NOT NULL)")
            }
        }
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS reminders (id TEXT NOT NULL PRIMARY KEY, appointmentId TEXT NOT NULL, dueAtEpochMs INTEGER NOT NULL, status TEXT NOT NULL, requestKey TEXT NOT NULL, FOREIGN KEY(appointmentId) REFERENCES appointments(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_appointmentId ON reminders(appointmentId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_reminders_requestKey ON reminders(requestKey)")
                db.execSQL("CREATE TABLE IF NOT EXISTS local_audit_events (id TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL, appointmentId TEXT, occurredAt INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_local_audit_events_appointmentId ON local_audit_events(appointmentId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_local_audit_events_occurredAt ON local_audit_events(occurredAt)")
            }
        }
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS conversation_preferences (singleton INTEGER NOT NULL PRIMARY KEY, timeoutMinutes INTEGER NOT NULL, greeting TEXT NOT NULL, invalidInput TEXT NOT NULL, metricsConsent INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS conversation_metrics (source TEXT NOT NULL PRIMARY KEY, started INTEGER NOT NULL, completed INTEGER NOT NULL, failed INTEGER NOT NULL, human INTEGER NOT NULL)")
            }
        }
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE outbox ADD COLUMN nextAttemptAt INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS messaging_bindings (conversationId TEXT NOT NULL PRIMARY KEY, displayLabel TEXT NOT NULL, clientId TEXT, paused INTEGER NOT NULL, lastSeenAt INTEGER NOT NULL, automationSince INTEGER NOT NULL, lastProcessedAt INTEGER NOT NULL)")
            }
        }
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversation_sessions ADD COLUMN mode TEXT NOT NULL DEFAULT 'BOOK'")
                db.execSQL("ALTER TABLE conversation_sessions ADD COLUMN targetAppointmentId TEXT")
            }
        }
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS conversation_sessions (conversationId TEXT NOT NULL PRIMARY KEY, clientId TEXT NOT NULL, step TEXT NOT NULL, service TEXT, professional TEXT, date TEXT, time TEXT, paused INTEGER NOT NULL, updatedAt INTEGER NOT NULL, bookingKey TEXT NOT NULL)")
            }
        }
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS services (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, durationMinutes INTEGER NOT NULL, priceCents INTEGER NOT NULL, active INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS professionals (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, active INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS clients (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, phone TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS working_hours (id TEXT NOT NULL PRIMARY KEY, professionalId TEXT NOT NULL, dayOfWeek INTEGER NOT NULL, startMinute INTEGER NOT NULL, endMinute INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_working_hours_professionalId ON working_hours(professionalId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS time_blocks (id TEXT NOT NULL PRIMARY KEY, professionalId TEXT NOT NULL, startsAtEpochMs INTEGER NOT NULL, endsAtEpochMs INTEGER NOT NULL, reason TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_time_blocks_professionalId ON time_blocks(professionalId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS booking_operations (id TEXT NOT NULL PRIMARY KEY, appointmentId TEXT NOT NULL, startsAtEpochMs INTEGER NOT NULL, endsAtEpochMs INTEGER NOT NULL)")
                // v1 stored references without a catalog. Recover their IDs, never invent contact details.
                db.execSQL("INSERT OR IGNORE INTO clients (id, name, phone) SELECT DISTINCT clientId, 'Cliente importado ' || clientId, '' FROM appointments")
                db.execSQL("INSERT OR IGNORE INTO professionals (id, name, active) SELECT DISTINCT professionalId, 'Profissional importado ' || professionalId, 1 FROM appointments")
                // Zero is an UNKNOWN legacy price, not a claim that the service is free. The name asks for review.
                // Infer a valid editable default; each appointment retains its original exact interval.
                db.execSQL("INSERT OR IGNORE INTO services (id, name, durationMinutes, priceCents, active) SELECT serviceId, 'Serviço importado (preço a definir) ' || serviceId, MAX(MAX(1, MIN(1440, CAST((endsAtEpochMs - startsAtEpochMs + 59999) / 60000 AS INTEGER)))), 0, 1 FROM appointments GROUP BY serviceId")
                // Working hours remain empty: the owner must explicitly configure availability.
            }
        }
    }
}

/**
 * A mensagem saiu, ou pode ter saído. "Já conferi" tira o envio incerto da lista de avisos (vira FAILED com `nextAttemptAt` -1), mas
 * o cliente pode ter visto a lista: tratá-la como não entregue faria o robô ignorar o número dele e mandar tudo de novo.
 */
internal val OutboxEntity.podeTerChegado: Boolean
    get() = state == "SENT" || state == "UNCERTAIN" || (state == "FAILED" && nextAttemptAt == -1L)

/** Cabe junto com a marca nos 60 caracteres que a coluna frameTitle já aceita (sem migração). */
const val BUSINESS_NAME_MAX_LENGTH = 59
/** U+2063 (separador invisível): distingue o nome salvo na tela nova do título da moldura antiga. */
const val BUSINESS_NAME_MARK = '\u2063'
private val BUSINESS_NAME_WHITESPACE = Regex("[\\s\\u0085\\u00A0\\u2007\\u2028\\u2029\\u202F]+")

private fun isBusinessNameControlChar(ch: Char): Boolean =
    ch <= '\u0008' || ch in '\u000E'..'\u001F' || ch in '\u007F'..'\u0084' || ch in '\u0086'..'\u009F'

private fun isBusinessNameInvisibleMark(ch: Char): Boolean =
    isBusinessNameControlChar(ch) ||
        ch == '\u00AD' || ch == '\u061C' || ch == '\u200B' || ch == '\u200C' || ch == '\u200E' || ch == '\u200F' ||
        ch in '\u202A'..'\u202E' || ch == '\u2060' || ch == BUSINESS_NAME_MARK || ch in '\u2066'..'\u2069' || ch == '\uFEFF'

fun normalizeBusinessName(raw: String): String = raw
    .filterNot { it == '*' || it == '_' || it == '~' || it == '`' || isBusinessNameInvisibleMark(it) }
    .replace(BUSINESS_NAME_WHITESPACE, " ")
    .trim()
    .let { safeTake(it, BUSINESS_NAME_MAX_LENGTH) }
    .trimEnd()

/** Nome do salão guardado em frameTitle; vazio quando a coluna traz título de moldura antigo (sem a marca). */
fun businessNameOf(frameTitle: String): String =
    if (frameTitle.firstOrNull() == BUSINESS_NAME_MARK) normalizeBusinessName(frameTitle.drop(1)) else ""

/** Valor gravado em frameTitle para o nome (vazio continua vazio). */
fun encodeBusinessName(name: String): String = normalizeBusinessName(name).let { if (it.isEmpty()) "" else "$BUSINESS_NAME_MARK$it" }

class LocalConversationSettings(private val db: AppDatabase) {
    suspend fun save(timeoutMinutes: Int, greeting: String, invalidInput: String) = db.withTransaction {
        val current = db.dao().conversationPreferences() ?: ConversationPreferencesEntity()
        db.dao().saveConversationPreferences(current.copy(timeoutMinutes = timeoutMinutes, greeting = greeting.trim(), invalidInput = invalidInput.trim()))
    }
    suspend fun setMetricsConsent(enabled: Boolean) = db.withTransaction {
        val current = db.dao().conversationPreferences() ?: ConversationPreferencesEntity()
        if (!enabled || !current.metricsConsent) db.dao().clearConversationMetrics()
        db.dao().saveConversationPreferences(current.copy(metricsConsent = enabled))
    }
    /** Service preset is a formatting choice: it never touches pause, messaging safety or license state. */
    suspend fun saveServicePreset(menusOnly: Boolean, stylePresetId: String, styleEmojis: Boolean, styleFormal: Boolean,
        styleConcise: Boolean) = db.withTransaction {
        val current = db.dao().conversationPreferences() ?: ConversationPreferencesEntity()
        db.dao().saveConversationPreferences(current.copy(menusOnly = menusOnly, stylePresetId = stylePresetId.trim().uppercase(Locale.ROOT),
            styleEmojis = styleEmojis, styleFormal = styleFormal, styleConcise = styleConcise))
    }
    suspend fun savePayment(paymentMode: String, pixKey: String) = db.withTransaction {
        val current = db.dao().conversationPreferences() ?: ConversationPreferencesEntity()
        val normalizedMode = paymentMode.trim().uppercase(Locale.ROOT)
        val nextKey = if (normalizedMode == "BARBEARIA") current.pixKey else pixKey.trim()
        db.dao().saveConversationPreferences(current.copy(paymentMode = normalizedMode, pixKey = nextKey))
    }
    suspend fun saveBusinessName(name: String): String = db.withTransaction {
        val current = db.dao().conversationPreferences() ?: ConversationPreferencesEntity()
        val normalized = normalizeBusinessName(name)
        db.dao().saveConversationPreferences(current.copy(frameTitle = encodeBusinessName(normalized)))
        normalized
    }
    suspend fun resetDefaults() = db.withTransaction {
        val current = db.dao().conversationPreferences() ?: ConversationPreferencesEntity()
        db.dao().saveConversationPreferences(
            ConversationPreferencesEntity(
                metricsConsent = current.metricsConsent,
                frameTitle = current.frameTitle,
                paymentMode = current.paymentMode,
                pixKey = current.pixKey,
            ),
        )
    }
}

private const val REMINDER_KEY_CLIENT_PREFIX = "c:"
private const val REMINDER_KEY_HASH_ONLY_PREFIX = "ch:"
private const val REMINDER_KEY_MAX_LENGTH = 128

private fun formatScopedReminderKey(clientId: String, digest: String, sequence: Int = 1): String {
    require(sequence >= 1)
    val suffix = if (sequence == 1) "" else ":$sequence"
    if (clientId.isBlank()) return "$REMINDER_KEY_HASH_ONLY_PREFIX$digest$suffix"
    val prefix = "$REMINDER_KEY_CLIENT_PREFIX${clientId.length}:$clientId:"
    return when {
        prefix.length + digest.length + suffix.length <= REMINDER_KEY_MAX_LENGTH -> "$prefix$digest$suffix"
        prefix.length + 32 + suffix.length <= REMINDER_KEY_MAX_LENGTH -> "$prefix${digest.substring(0, 32)}$suffix"
        else -> "$REMINDER_KEY_HASH_ONLY_PREFIX$digest$suffix"
    }
}

/**
 * Escopa a chave de idempotência do lembrete pelo cliente atual do agendamento sem reescrever chaves
 * antigas e respeitando o limite de 128 caracteres do índice único `reminders.requestKey`.
 * Quando cabe no limite, inclui o `clientId` com prefixo de tamanho para o histórico continuar
 * mostrando para qual cliente o lembrete foi criado mesmo depois de trocar o cliente.
 */
internal fun scopedReminderRequestKey(requestKey: String, clientId: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("${clientId.length}:$clientId:${requestKey.length}:$requestKey".toByteArray(Charsets.UTF_8))
        .joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    return formatScopedReminderKey(clientId, digest)
}

private fun scopedReminderDigest(
    requestKey: String,
    clientId: String,
    appointmentStartsAtEpochMs: Long,
): String = MessageDigest.getInstance("SHA-256")
    .digest("s:$appointmentStartsAtEpochMs:${clientId.length}:$clientId:${requestKey.length}:$requestKey".toByteArray(Charsets.UTF_8))
    .joinToString("") { String.format(Locale.ROOT, "%02x", it) }

/**
 * Escopa a chave de idempotência pelo cliente e pelo início atual do agendamento (`startsAtEpochMs`),
 * permitindo recriar um lembrete no mesmo vencimento depois de remarcar o horário sem perder o
 * `clientId` reconhecido por [reminderClientIdFromRequestKey] nem ultrapassar 128 caracteres.
 */
internal fun scopedReminderRequestKey(
    requestKey: String,
    clientId: String,
    appointmentStartsAtEpochMs: Long,
    sequence: Int = 1,
): String = formatScopedReminderKey(
    clientId,
    scopedReminderDigest(requestKey, clientId, appointmentStartsAtEpochMs),
    sequence,
)

/** Intervalo `[de, ate)` que casa exatamente o prefixo de [clientId] no índice único `reminders.requestKey`. */
internal fun reminderClientKeyRange(clientId: String): Pair<String, String>? {
    if (clientId.isBlank()) return null
    val prefix = "$REMINDER_KEY_CLIENT_PREFIX${clientId.length}:$clientId:"
    return prefix to (prefix.dropLast(1) + ';')
}

/** Extrai o `clientId` gravado por [scopedReminderRequestKey], ou `null` para chaves legadas. */
internal fun reminderClientIdFromRequestKey(requestKey: String): String? {
    if (!requestKey.startsWith(REMINDER_KEY_CLIENT_PREFIX)) return null
    val firstColon = REMINDER_KEY_CLIENT_PREFIX.length - 1
    val secondColon = requestKey.indexOf(':', startIndex = firstColon + 1)
    if (secondColon <= firstColon + 1) return null
    val len = requestKey.substring(firstColon + 1, secondColon).toIntOrNull() ?: return null
    val clientStart = secondColon + 1
    if (len <= 0 || len >= requestKey.length - clientStart) return null
    val clientEnd = clientStart + len
    if (requestKey[clientEnd] != ':') return null
    val rest = requestKey.substring(clientEnd + 1)
    val seqColon = rest.indexOf(':')
    val digest = if (seqColon == -1) {
        rest
    } else {
        val seqText = rest.substring(seqColon + 1)
        val seq = seqText.toIntOrNull() ?: return null
        if (seq < 2 || seq.toString() != seqText) return null
        rest.substring(0, seqColon)
    }
    if ((digest.length != 64 && digest.length != 32) || !digest.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return requestKey.substring(clientStart, clientEnd).takeIf { it.isNotBlank() }
}

class ReminderStore(private val db: AppDatabase) {
    /** A reminder is only a local operator task. No alarm or outbound message is scheduled. */
    suspend fun create(appointmentId: String, dueAtEpochMs: Long, requestKey: String, now: Long, expectedStartsAtEpochMs: Long? = null): ReminderEntity? = db.withTransaction {
        if (appointmentId.isBlank() || dueAtEpochMs <= 0 || now < 0 || requestKey.isBlank() || requestKey.length > 128) return@withTransaction null
        val dao = db.dao()
        val appointment = dao.appointment(appointmentId) ?: return@withTransaction null
        // A tela calculou o vencimento em cima do horário que ela viu; se o agendamento mudou de horário nesse meio-tempo
        // (o robô remarcou), o vencimento não vale mais para o horário novo.
        if (expectedStartsAtEpochMs != null && appointment.startsAtEpochMs != expectedStartsAtEpochMs) return@withTransaction null
        if (appointment.status != "CONFIRMED" || appointment.startsAtEpochMs <= now || dueAtEpochMs <= now || dueAtEpochMs > appointment.startsAtEpochMs)
            return@withTransaction null
        val digest = scopedReminderDigest(requestKey, appointment.clientId, appointment.startsAtEpochMs)
        var sequence = 1
        var targetKey = formatScopedReminderKey(appointment.clientId, digest, sequence)
        while (true) {
            val existing = dao.reminderByKey(targetKey) ?: break
            if (existing.appointmentId != appointmentId || existing.dueAtEpochMs != dueAtEpochMs) {
                return@withTransaction null
            }
            // Lembrete CANCELLED fica no histórico; um novo toque cria outro com sufixo de sequência.
            if (existing.status != "CANCELLED") {
                return@withTransaction existing
            }
            if (sequence == Int.MAX_VALUE) return@withTransaction null
            sequence += 1
            targetKey = formatScopedReminderKey(appointment.clientId, digest, sequence)
        }
        // Chaves legadas (sem startsAtEpochMs ou sem clientId): só reaproveitam enquanto pendentes;
        // encerrados antigos não bloqueiam remarcação nem troca de cliente.
        val legacyClientKey = scopedReminderRequestKey(requestKey, appointment.clientId)
        dao.reminderByKey(legacyClientKey)?.let { legacy ->
            if (legacy.status == "PENDING") {
                return@withTransaction legacy.takeIf { it.appointmentId == appointmentId && it.dueAtEpochMs == dueAtEpochMs }
            }
        }
        dao.reminderByKey(requestKey)?.let { legacy ->
            if (legacy.status == "PENDING") {
                return@withTransaction legacy.takeIf { it.appointmentId == appointmentId && it.dueAtEpochMs == dueAtEpochMs }
            }
        }
        ReminderEntity(UUID.randomUUID().toString(), appointmentId, dueAtEpochMs, "PENDING", targetKey, appointment.startsAtEpochMs).also { dao.insertReminder(it) }
    }
    suspend fun markDone(id: String): Boolean = finish(id, "DONE")
    suspend fun cancel(id: String): Boolean = finish(id, "CANCELLED")
    private suspend fun finish(id: String, target: String): Boolean = db.withTransaction {
        val current = db.dao().reminder(id) ?: return@withTransaction false
        if (current.status == target) return@withTransaction true
        if (current.status != "PENDING") return@withTransaction false
        db.dao().finishReminder(id, target) == 1
    }
}

/**
 * Resultado transacional de [BookingStore.rescheduleWithResult].
 *
 * No retry idempotente (`existing == operation`), [cancelledPendingReminders] é `0` e
 * [currentStatus]/[currentStartsAtEpochMs] retornam `null` de propósito porque outra
 * operação pode ter movido ou cancelado o agendamento depois da execução original.
 */
data class RescheduleResult(
    val success: Boolean,
    val cancelledPendingReminders: Int = 0,
    val currentStatus: String? = null,
    val currentStartsAtEpochMs: Long? = null,
) {
    val cancelledPendingReminder: Boolean get() = cancelledPendingReminders > 0
}

sealed interface CancelResult {
    data object Cancelled : CancelResult
    data object NotFoundOrNotConfirmed : CancelResult
    data class TimeChanged(val currentStartsAtEpochMs: Long) : CancelResult
}

data class ChangeClientResult(
    val changed: Boolean,
    val cancelledPendingReminders: Int = 0,
    val appointmentTimeChanged: Boolean = false,
    val currentStartsAtEpochMs: Long? = null,
) {
    val cancelledPendingReminder: Boolean get() = cancelledPendingReminders > 0
}

class BookingStore(private val db: AppDatabase, private val now: () -> Long = System::currentTimeMillis) {
    suspend fun reserve(value: AppointmentEntity): Boolean = db.withTransaction {
        if (value.startsAtEpochMs >= value.endsAtEpochMs || value.status != "CONFIRMED" || value.priceCents < 0L) return@withTransaction false
        val existing = db.dao().appointment(value.id)
        if (existing != null) {
            val expected = when {
                !value.priceFrozen && value.priceCents == 0L ->
                    value.copy(priceCents = existing.priceCents, priceFrozen = existing.priceFrozen)
                !value.priceFrozen ->
                    value.copy(priceFrozen = existing.priceFrozen)
                else -> value
            }
            return@withTransaction existing == expected
        }
        if (!eligible(value)) return@withTransaction false
        if (db.dao().overlapCount(value.professionalId, value.startsAtEpochMs, value.endsAtEpochMs) > 0) false
        else {
            val servicePrice = (db.dao().service(value.serviceId)?.priceCents ?: 0L).coerceAtLeast(0L)
            val toInsert = if (value.priceFrozen || value.priceCents > 0L) {
                value.copy(priceFrozen = true)
            } else {
                value.copy(priceCents = servicePrice, priceFrozen = true)
            }
            db.dao().insertAppointment(toInsert)
            db.dao().insertAuditEvent(
                AuditEventEntity("book:${toInsert.id}", "BOOKED", toInsert.id, now(), toInsert.clientId.takeIf { it.isNotBlank() }),
            )
            true
        }
    }
    suspend fun cancel(id: String, expectedStartsAtEpochMs: Long? = null): Boolean =
        cancelWithResult(id = id, expectedStartsAtEpochMs = expectedStartsAtEpochMs) == CancelResult.Cancelled

    suspend fun cancelWithResult(id: String, expectedStartsAtEpochMs: Long? = null): CancelResult = db.withTransaction {
        val current = db.dao().appointment(id) ?: return@withTransaction CancelResult.NotFoundOrNotConfirmed
        if (current.status == "CANCELLED") return@withTransaction CancelResult.Cancelled
        if (current.status != "CONFIRMED") return@withTransaction CancelResult.NotFoundOrNotConfirmed
        if (expectedStartsAtEpochMs != null && current.startsAtEpochMs != expectedStartsAtEpochMs) {
            return@withTransaction CancelResult.TimeChanged(current.startsAtEpochMs)
        }
        db.dao().updateAppointment(current.copy(status = "CANCELLED"))
        db.dao().cancelPendingReminders(id)
        // A confirmation still waiting to go out (or in flight) would now describe a cancelled slot.
        db.dao().cancelConfirmationsForAppointment(current.clientId, id)
        db.dao().insertAuditEvent(
            AuditEventEntity("cancel:$id", "CANCELLED", id, now(), current.clientId.takeIf { it.isNotBlank() }),
        )
        CancelResult.Cancelled
    }

    /** Persist the operation ID in the caller when retrying after process death. */
    suspend fun reschedule(
        id: String,
        start: Long,
        end: Long,
        operationId: String = UUID.randomUUID().toString(),
        expectedStartsAtEpochMs: Long? = null,
    ): Boolean = rescheduleWithResult(
        id = id,
        start = start,
        end = end,
        operationId = operationId,
        expectedStartsAtEpochMs = expectedStartsAtEpochMs,
    ).success

    /** Persist the operation ID in the caller when retrying after process death. */
    suspend fun rescheduleWithResult(
        id: String,
        start: Long,
        end: Long,
        operationId: String = UUID.randomUUID().toString(),
        expectedStartsAtEpochMs: Long? = null,
    ): RescheduleResult = db.withTransaction {
        if (operationId.isBlank()) return@withTransaction RescheduleResult(success = false)
        val operation = BookingOperationEntity(operationId, id, start, end)
        db.dao().bookingOperation(operationId)?.let { existing ->
            if (existing == operation) {
                return@withTransaction RescheduleResult(success = true, cancelledPendingReminders = 0)
            }
            val current = db.dao().appointment(id)
            return@withTransaction RescheduleResult(
                success = false,
                currentStatus = current?.status,
                currentStartsAtEpochMs = current?.startsAtEpochMs,
            )
        }
        val current = db.dao().appointment(id) ?: return@withTransaction RescheduleResult(success = false)
        if (current.status != "CONFIRMED") {
            return@withTransaction RescheduleResult(
                success = false,
                currentStatus = current.status,
                currentStartsAtEpochMs = current.startsAtEpochMs,
            )
        }
        if (expectedStartsAtEpochMs != null && current.startsAtEpochMs != expectedStartsAtEpochMs) {
            return@withTransaction RescheduleResult(
                success = false,
                currentStatus = current.status,
                currentStartsAtEpochMs = current.startsAtEpochMs,
            )
        }
        // Já está nesse horário (o robô remarcou um instante antes do toque): não há o que mudar, e mexer cancelaria a
        // confirmação do WhatsApp em espera e os lembretes e duplicaria o histórico. Depois da repetição idempotente acima.
        if (current.startsAtEpochMs == start && current.endsAtEpochMs == end) {
            return@withTransaction RescheduleResult(
                success = false,
                currentStatus = current.status,
                currentStartsAtEpochMs = current.startsAtEpochMs,
            )
        }
        val next = current.copy(startsAtEpochMs = start, endsAtEpochMs = end)
        if (!eligible(next, current.endsAtEpochMs - current.startsAtEpochMs, requireServiceLink = false) || db.dao().conflicting(current.professionalId, start, end, id) > 0) {
            return@withTransaction RescheduleResult(
                success = false,
                currentStatus = current.status,
                currentStartsAtEpochMs = current.startsAtEpochMs,
            )
        }
        db.dao().updateAppointment(next)
        db.dao().recordOperation(operation)
        val cancelledReminders = db.dao().cancelPendingReminders(id)
        db.dao().cancelConfirmationsForAppointment(current.clientId, id)
        db.dao().insertAuditEvent(
            AuditEventEntity("reschedule:$operationId", "RESCHEDULED", id, now(), current.clientId.takeIf { it.isNotBlank() }),
        )
        RescheduleResult(
            success = true,
            cancelledPendingReminders = cancelledReminders,
            currentStatus = next.status,
            currentStartsAtEpochMs = next.startsAtEpochMs,
        )
    }

    suspend fun changeClient(
        appointmentId: String,
        newClientId: String,
        expectedStartsAtEpochMs: Long? = null,
    ): ChangeClientResult = db.withTransaction {
        if (appointmentId.isBlank() || newClientId.isBlank()) return@withTransaction ChangeClientResult(changed = false)
        val current = db.dao().appointment(appointmentId) ?: return@withTransaction ChangeClientResult(changed = false)
        if (current.status != "CONFIRMED") return@withTransaction ChangeClientResult(changed = false)
        if (expectedStartsAtEpochMs != null && current.startsAtEpochMs != expectedStartsAtEpochMs) {
            return@withTransaction ChangeClientResult(
                changed = false,
                appointmentTimeChanged = true,
                currentStartsAtEpochMs = current.startsAtEpochMs,
            )
        }
        if (db.dao().client(newClientId) == null) return@withTransaction ChangeClientResult(changed = false)
        if (current.clientId == newClientId) return@withTransaction ChangeClientResult(changed = true)
        db.dao().updateAppointment(current.copy(clientId = newClientId))
        val cancelledReminders = db.dao().cancelPendingReminders(appointmentId)
        db.dao().cancelConfirmationsForAppointment(current.clientId, appointmentId)
        // Registra o novo cliente para o histórico mostrar para quem o horário foi transferido; eventos anteriores preservam o cliente antigo.
        db.dao().insertAuditEvent(
            AuditEventEntity(
                id = "client-change:$appointmentId:${UUID.randomUUID()}",
                kind = "CLIENT_CHANGED",
                appointmentId = appointmentId,
                occurredAt = now(),
                clientId = newClientId,
            ),
        )
        ChangeClientResult(changed = true, cancelledPendingReminders = cancelledReminders)
    }

    private suspend fun eligible(value: AppointmentEntity, bookedDurationMs: Long? = null, requireServiceLink: Boolean = true): Boolean {
        if (value.id.isBlank() || value.startsAtEpochMs >= value.endsAtEpochMs) return false
        val dao = db.dao()
        val service = dao.service(value.serviceId) ?: return false
        if (!service.active || dao.professional(value.professionalId)?.active != true || dao.client(value.clientId) == null) return false
        if (requireServiceLink && !performs(value.professionalId, value.serviceId, dao.professionalServicesForProfessional(value.professionalId))) return false
        if (value.endsAtEpochMs - value.startsAtEpochMs != (bookedDurationMs ?: service.durationMinutes * 60_000L)) return false
        if (dao.blocked(value.professionalId, value.startsAtEpochMs, value.endsAtEpochMs) > 0) return false
        val timezoneId = dao.settingsValue()?.timezone?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_STORE_ZONE.id
        val zone = try { ZoneId.of(timezoneId) } catch (_: java.time.DateTimeException) { return false }
        val date = Instant.ofEpochMilli(value.startsAtEpochMs).atZone(zone).toLocalDate()
        val hoursD = dao.workingHoursFor(value.professionalId, date.dayOfWeek.value)
        if (hoursD.isEmpty()) return false
        val nextDate = date.plusDays(1)
        val nextDayStartEpochMs = nextDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val workingHours = if (value.endsAtEpochMs > nextDayStartEpochMs) {
            hoursD + dao.workingHoursFor(value.professionalId, nextDate.dayOfWeek.value)
        } else {
            hoursD
        }
        return com.barberflow.app.agenda.mergedWorkingHourEpochRanges(
            workingHours,
            value.professionalId,
            date,
            zone,
        ).any { (from, until) ->
            value.startsAtEpochMs >= from && value.endsAtEpochMs <= until
        }
    }
}

fun eligibleProfessionals(
    professionals: List<ProfessionalEntity>,
    serviceId: String,
    links: Collection<ProfessionalServiceLink>,
): List<ProfessionalEntity> = domainEligibleProfessionals(
    professionals = professionals,
    serviceId = serviceId,
    links = links,
    idOf = { it.id },
    activeOf = { it.active },
)

fun eligibleServicesForProfessional(
    services: List<ServiceEntity>,
    professionalId: String,
    links: Collection<ProfessionalServiceLink>,
): List<ServiceEntity> = domainEligibleServicesForProfessional(
    services = services,
    professionalId = professionalId,
    links = links,
    idOf = { it.id },
    activeOf = { it.active },
)

fun offerableServices(
    services: List<ServiceEntity>,
    professionals: List<ProfessionalEntity>,
    links: Collection<ProfessionalServiceLink>,
): List<ServiceEntity> = domainOfferableServices(
    services = services,
    professionals = professionals,
    links = links,
    serviceIdOf = { it.id },
    serviceActiveOf = { it.active },
    professionalIdOf = { it.id },
    professionalActiveOf = { it.active },
)

suspend fun replaceServicesForProfessional(
    db: AppDatabase,
    professionalId: String,
    serviceIds: Collection<String>,
) = db.withTransaction {
    val dao = db.dao()
    if (dao.professional(professionalId) == null) return@withTransaction
    val validServiceIds = dao.allServices().asSequence().map { it.id }.toHashSet()
    dao.deleteServicesForProfessional(professionalId)
    val links = serviceIds.asSequence()
        .distinct()
        .filter { it in validServiceIds }
        .map { ProfessionalServiceEntity(professionalId = professionalId, serviceId = it) }
        .toList()
    if (links.isNotEmpty()) dao.saveProfessionalServices(links)
}

suspend fun saveServiceWithProfessionals(
    db: AppDatabase,
    service: ServiceEntity,
    professionalIds: Collection<String>,
) = db.withTransaction {
    val dao = db.dao()
    dao.saveService(service)
    val validProfessionalIds = dao.allProfessionals().asSequence().map { it.id }.toHashSet()
    dao.deleteProfessionalsForService(service.id)
    val links = professionalIds.asSequence()
        .distinct()
        .filter { it in validProfessionalIds }
        .map { ProfessionalServiceEntity(professionalId = it, serviceId = service.id) }
        .toList()
    if (links.isNotEmpty()) dao.saveProfessionalServices(links)
}

suspend fun saveProfessionalWithServices(
    db: AppDatabase,
    professional: ProfessionalEntity,
    serviceIds: Collection<String>,
) = db.withTransaction {
    val dao = db.dao()
    dao.saveProfessional(professional)
    val validServiceIds = dao.allServices().asSequence().map { it.id }.toHashSet()
    dao.deleteServicesForProfessional(professional.id)
    val links = serviceIds.asSequence()
        .distinct()
        .filter { it in validServiceIds }
        .map { ProfessionalServiceEntity(professionalId = professional.id, serviceId = it) }
        .toList()
    if (links.isNotEmpty()) dao.saveProfessionalServices(links)
}
