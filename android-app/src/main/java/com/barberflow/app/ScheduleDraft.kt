package com.barberflow.app

import androidx.room.withTransaction
import com.barberflow.app.agenda.mergedWorkingHourEpochRanges
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

private const val SCHEDULE_STATUS_CONFIRMED = "CONFIRMED"

/** Only deliberate, static validation messages may be surfaced by the UI. */
class ScheduleInputException internal constructor(message: String) : IllegalArgumentException(message)

internal inline fun requireSchedule(condition: Boolean, message: () -> String) {
    if (!condition) throw ScheduleInputException(message())
}

sealed interface ScheduleSaveResult {
    data object Saved : ScheduleSaveResult
    data class NeedsConfirmation(val affectedCount: Int) : ScheduleSaveResult
}

internal enum class ScheduleConflictKind {
    BLOCK,
    SHORTEN_OR_CHANGE_HOURS,
    REMOVE_HOURS,
}

internal fun scheduleConflictTitle(kind: ScheduleConflictKind): String = when (kind) {
    ScheduleConflictKind.BLOCK -> "Salvar bloqueio?"
    ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS -> "Salvar jornada?"
    ScheduleConflictKind.REMOVE_HOURS -> "Remover horário?"
}

internal fun scheduleConflictMessage(kind: ScheduleConflictKind, affectedCount: Int): String {
    val countLabel = if (affectedCount == 1) {
        "1 cliente já marcado"
    } else {
        "$affectedCount clientes já marcados"
    }
    val scope = when (kind) {
        ScheduleConflictKind.BLOCK -> "nesse período"
        ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS -> "fora da nova jornada"
        ScheduleConflictKind.REMOVE_HOURS -> "nesse expediente"
    }
    return "$countLabel $scope. Os agendamentos continuam marcados; avise os clientes ou remarque."
}

/**
 * Conta agendamentos em andamento ou futuros `CONFIRMED` (`endsAtEpochMs > nowEpochMs`) de
 * [professionalId] que sobrepõem o bloqueio `[blockStartEpochMs, blockEndEpochMs)`.
 */
internal fun countFutureAppointmentsOverlappingBlock(
    professionalId: String,
    blockStartEpochMs: Long,
    blockEndEpochMs: Long,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
): Int {
    if (professionalId.isBlank() || blockEndEpochMs <= blockStartEpochMs) return 0
    return appointments.count { appointment ->
        appointment.professionalId == professionalId &&
            appointment.status == SCHEDULE_STATUS_CONFIRMED &&
            appointment.endsAtEpochMs > nowEpochMs &&
            appointment.startsAtEpochMs < blockEndEpochMs &&
            appointment.endsAtEpochMs > blockStartEpochMs
    }
}

/**
 * Conta agendamentos em andamento ou futuros `CONFIRMED` (`endsAtEpochMs > nowEpochMs`) de
 * [professionalId] que cabiam em [currentHours] e deixam de caber em [proposedHours] no fuso
 * [zone].
 */
internal fun countFutureAppointmentsOutsideNewSchedule(
    professionalId: String,
    currentHours: List<WorkingHoursEntity>,
    proposedHours: List<WorkingHoursEntity>,
    appointments: List<AppointmentEntity>,
    zone: ZoneId,
    nowEpochMs: Long,
): Int {
    if (professionalId.isBlank()) return 0
    val ownCurrent = currentHours.filter { it.professionalId == professionalId }
    if (ownCurrent.isEmpty()) return 0
    val ownProposed = proposedHours.filter { it.professionalId == professionalId }
    val currentRangesByDate = HashMap<LocalDate, List<Pair<Long, Long>>>()
    val proposedRangesByDate = HashMap<LocalDate, List<Pair<Long, Long>>>()
    var affected = 0
    for (appointment in appointments) {
        if (appointment.professionalId != professionalId ||
            appointment.status != SCHEDULE_STATUS_CONFIRMED ||
            appointment.endsAtEpochMs <= nowEpochMs
        ) {
            continue
        }
        val date = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone).toLocalDate()
        val currentRanges = currentRangesByDate.getOrPut(date) {
            mergedWorkingHourEpochRanges(ownCurrent, professionalId, date, zone)
        }
        val wasInside = currentRanges.any { (from, until) ->
            appointment.startsAtEpochMs >= from && appointment.endsAtEpochMs <= until
        }
        if (!wasInside) continue
        val proposedRanges = proposedRangesByDate.getOrPut(date) {
            mergedWorkingHourEpochRanges(ownProposed, professionalId, date, zone)
        }
        val stillInside = proposedRanges.any { (from, until) ->
            appointment.startsAtEpochMs >= from && appointment.endsAtEpochMs <= until
        }
        if (!stillInside) {
            affected += 1
        }
    }
    return affected
}

/** Minutes are local wall-clock values; persisted instants use the business zone. */
data class ScheduleDraft(val days: Set<Int>, val start: Int, val end: Int, val breakStart: Int? = null, val breakEnd: Int? = null) {
    fun windows(professional: String): List<WorkingHoursEntity> {
        requireSchedule(professional.isNotBlank()) { "Selecione um profissional." }
        requireSchedule(days.isNotEmpty() && days.all { it in 1..7 }) { "Selecione ao menos um dia da semana." }
        requireSchedule(start in 0..1439 && end in 1..1440 && start < end) { "O fechamento deve ser depois da abertura, no mesmo dia." }
        requireSchedule((breakStart == null) == (breakEnd == null)) { "Selecione início e fim do intervalo." }
        val ranges = if (breakStart != null && breakEnd != null) {
            requireSchedule(breakStart > start && breakEnd < end && breakStart < breakEnd) { "O intervalo deve ficar entre a abertura e o fechamento." }
            listOf(start to breakStart, breakEnd to end)
        } else listOf(start to end)
        return days.sorted().flatMap { day -> ranges.map { (from,to) -> WorkingHoursEntity(UUID.randomUUID().toString(), professional, day, from, to) } }
    }
    fun validateAgainst(professional: String, existing: List<WorkingHoursEntity>) {
        val proposed = windows(professional)
        requireSchedule(proposed.none { row -> existing.any { old -> old.professionalId == professional && old.dayOfWeek == row.dayOfWeek && row.startMinute < old.endMinute && row.endMinute > old.startMinute } }) {
            "Já existe expediente nesse horário. Edite ou remova a janela existente antes de salvar."
        }
    }
}
fun scheduleBlockRange(date: LocalDate, zone: ZoneId, allDay: Boolean, start: Int, end: Int): Pair<Long, Long> {
    if (allDay) return date.atStartOfDay(zone).toInstant().toEpochMilli() to date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    requireSchedule(start in 0..1439 && end in 1..1440 && start < end) { "O fim do bloqueio deve ser depois do início." }
    fun atMinute(value: Int, isEnd: Boolean): Long {
        val local = date.atStartOfDay().plusMinutes(value.toLong())
        val transition = zone.rules.getTransition(local)
        if (transition != null && transition.isGap) {
            return transition.instant.toEpochMilli()
        }
        val zoned = local.atZone(zone)
        val resolved = if (isEnd && transition != null && transition.isOverlap && local.isAfter(transition.dateTimeAfter)) {
            zoned.withLaterOffsetAtOverlap()
        } else {
            zoned
        }
        return resolved.toInstant().toEpochMilli()
    }
    val range = atMinute(start, isEnd = false) to atMinute(end, isEnd = true)
    requireSchedule(range.second > range.first) { "Horário indisponível nesse fuso." }
    return range
}
suspend fun saveScheduleDraftCheckingConflicts(
    db: AppDatabase,
    professional: String,
    draft: ScheduleDraft,
    replacing: String? = null,
    zone: ZoneId,
    nowEpochMs: Long,
    force: Boolean = false,
): ScheduleSaveResult {
    val proposed = draft.windows(professional)
    return db.withTransaction {
        val dao = db.dao()
        requireSchedule(dao.professional(professional) != null) { "Profissional não encontrado." }
        val existing = dao.allWorkingHours()
        if (replacing != null) {
            requireSchedule(existing.any { it.id == replacing && it.professionalId == professional }) {
                "Este horário mudou. Feche a edição e selecione-o novamente."
            }
        }
        val remaining = existing.filterNot { it.id == replacing }
        draft.validateAgainst(professional, remaining)
        if (!force && replacing != null) {
            val futureAppointments = dao.futureConfirmedAppointmentsForProfessional(professional, nowEpochMs)
            val affected = countFutureAppointmentsOutsideNewSchedule(
                professionalId = professional,
                currentHours = existing,
                proposedHours = remaining + proposed,
                appointments = futureAppointments,
                zone = zone,
                nowEpochMs = nowEpochMs,
            )
            if (affected > 0) {
                return@withTransaction ScheduleSaveResult.NeedsConfirmation(affected)
            }
        }
        if (replacing != null) dao.deleteWorkingHours(replacing)
        proposed.forEach { dao.saveWorkingHours(it) }
        ScheduleSaveResult.Saved
    }
}

suspend fun saveScheduleDraft(db: AppDatabase, professional: String, draft: ScheduleDraft, replacing: String? = null) {
    saveScheduleDraftCheckingConflicts(
        db = db,
        professional = professional,
        draft = draft,
        replacing = replacing,
        zone = ZoneId.of("America/Sao_Paulo"),
        nowEpochMs = 0L,
        force = true,
    )
}

suspend fun saveTimeBlockCheckingConflicts(
    db: AppDatabase,
    professional: String,
    startsAtEpochMs: Long,
    endsAtEpochMs: Long,
    reason: String,
    nowEpochMs: Long,
    force: Boolean = false,
): ScheduleSaveResult = db.withTransaction {
    val dao = db.dao()
    requireSchedule(dao.professional(professional) != null) { "Profissional não encontrado." }
    requireSchedule(endsAtEpochMs > startsAtEpochMs) { "O fim do bloqueio deve ser depois do início." }
    requireSchedule(endsAtEpochMs > nowEpochMs) { "Escolha uma data ou horário futuro para o bloqueio." }
    requireSchedule(dao.blocked(professional, startsAtEpochMs, endsAtEpochMs) == 0) {
        "Já existe um bloqueio nesse período."
    }
    if (!force) {
        val affected = dao.futureConfirmedOverlappingCount(
            professionalId = professional,
            now = nowEpochMs,
            start = startsAtEpochMs,
            end = endsAtEpochMs,
        )
        if (affected > 0) {
            return@withTransaction ScheduleSaveResult.NeedsConfirmation(affected)
        }
    }
    dao.saveTimeBlock(
        TimeBlockEntity(
            id = UUID.randomUUID().toString(),
            professionalId = professional,
            startsAtEpochMs = startsAtEpochMs,
            endsAtEpochMs = endsAtEpochMs,
            reason = reason,
        ),
    )
    ScheduleSaveResult.Saved
}

internal suspend fun countAffectedAppointmentsForWorkingHoursRemoval(
    db: AppDatabase,
    professional: String,
    workingHoursId: String,
    zone: ZoneId,
    nowEpochMs: Long,
): Int = db.withTransaction {
    val dao = db.dao()
    val existing = dao.allWorkingHours()
    if (existing.none { it.id == workingHoursId && it.professionalId == professional }) {
        return@withTransaction 0
    }
    val remaining = existing.filterNot { it.id == workingHoursId }
    val futureAppointments = dao.futureConfirmedAppointmentsForProfessional(professional, nowEpochMs)
    countFutureAppointmentsOutsideNewSchedule(
        professionalId = professional,
        currentHours = existing,
        proposedHours = remaining,
        appointments = futureAppointments,
        zone = zone,
        nowEpochMs = nowEpochMs,
    )
}

internal suspend fun deleteWorkingHoursCheckingConflicts(
    db: AppDatabase,
    professional: String,
    workingHoursId: String,
    zone: ZoneId,
    nowEpochMs: Long,
    force: Boolean = false,
): ScheduleSaveResult = db.withTransaction {
    val dao = db.dao()
    val existing = dao.allWorkingHours()
    val target = existing.firstOrNull { it.id == workingHoursId }
        ?: return@withTransaction ScheduleSaveResult.Saved
    requireSchedule(target.professionalId == professional) {
        "Este horário mudou. Feche a edição e selecione-o novamente."
    }
    if (!force) {
        val remaining = existing.filterNot { it.id == workingHoursId }
        val futureAppointments = dao.futureConfirmedAppointmentsForProfessional(professional, nowEpochMs)
        val affected = countFutureAppointmentsOutsideNewSchedule(
            professionalId = professional,
            currentHours = existing,
            proposedHours = remaining,
            appointments = futureAppointments,
            zone = zone,
            nowEpochMs = nowEpochMs,
        )
        if (affected > 0) {
            return@withTransaction ScheduleSaveResult.NeedsConfirmation(affected)
        }
    }
    dao.deleteWorkingHours(workingHoursId)
    ScheduleSaveResult.Saved
}

/**
 * Verdadeiro quando `[from, to)` começa e termina exatamente no início do dia local em [zone]
 * (um ou mais dias inteiros). Compara [Instant] diretamente para evitar overflow de `toEpochMilli()`
 * em timestamps próximos de `Long.MIN_VALUE` ou `Long.MAX_VALUE`.
 */
internal fun isAllDayBlock(from: Instant, to: Instant, zone: ZoneId): Boolean {
    val startDate = from.atZone(zone).toLocalDate()
    val endDate = to.atZone(zone).toLocalDate()
    if (!endDate.isAfter(startDate)) return false
    return from == startDate.atStartOfDay(zone).toInstant() &&
        to == endDate.atStartOfDay(zone).toInstant()
}

/**
 * Verdadeiro quando `[from, to)` cobre exatamente um único dia inteiro local em [zone]
 * (do início do dia de [from] ao início do dia seguinte, preservando a semântica de DST).
 */
internal fun isSingleDayAllDayBlock(from: Instant, to: Instant, zone: ZoneId): Boolean {
    val startDate = from.atZone(zone).toLocalDate()
    return from == startDate.atStartOfDay(zone).toInstant() &&
        to == startDate.plusDays(1).atStartOfDay(zone).toInstant()
}

/**
 * Se [block] começa e termina exatamente no início do dia local em [oldZone] (folga de dia inteiro,
 * de um ou vários dias), devolve uma cópia reancorada nas mesmas datas locais em [newZone];
 * bloqueios com hora definida (ou quando o instante não muda) devolvem `null`.
 */
fun reanchorAllDayTimeBlock(
    block: TimeBlockEntity,
    oldZone: ZoneId,
    newZone: ZoneId,
): TimeBlockEntity? {
    if (oldZone == newZone) return null
    val startInstant = Instant.ofEpochMilli(block.startsAtEpochMs)
    val endInstant = Instant.ofEpochMilli(block.endsAtEpochMs)
    if (!isAllDayBlock(startInstant, endInstant, oldZone)) return null
    val startDate = startInstant.atZone(oldZone).toLocalDate()
    val endDate = endInstant.atZone(oldZone).toLocalDate()
    val newStartMs = runCatching { startDate.atStartOfDay(newZone).toInstant().toEpochMilli() }.getOrNull() ?: return null
    val newEndMs = runCatching { endDate.atStartOfDay(newZone).toInstant().toEpochMilli() }.getOrNull() ?: return null
    if (newEndMs <= newStartMs) return null
    if (newStartMs == block.startsAtEpochMs && newEndMs == block.endsAtEpochMs) return null
    return block.copy(startsAtEpochMs = newStartMs, endsAtEpochMs = newEndMs)
}

/**
 * Salva o fuso horário da barbearia e, na mesma transação, reancora folgas de dia inteiro
 * do fuso anterior para as mesmas datas no fuso novo. Devolve quantas folgas foram ajustadas.
 */
suspend fun saveBusinessTimezone(db: AppDatabase, newZone: ZoneId): Int = db.withTransaction {
    val dao = db.dao()
    val current = dao.settingsValue() ?: BotSettingsEntity()
    val oldZone = runCatching { ZoneId.of(current.timezone) }
        .getOrDefault(ZoneId.of("America/Sao_Paulo"))
    dao.saveSettings(current.copy(timezone = newZone.id))
    if (oldZone == newZone) return@withTransaction 0
    var adjusted = 0
    for (block in dao.allTimeBlocks()) {
        val updated = reanchorAllDayTimeBlock(block, oldZone = oldZone, newZone = newZone)
        if (updated != null) {
            dao.saveTimeBlock(updated)
            adjusted += 1
        }
    }
    adjusted
}
