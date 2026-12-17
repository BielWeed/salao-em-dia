package com.barberflow.app

import androidx.room.withTransaction
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.first

/** Only deliberate, static validation messages may be surfaced by the UI. */
class ScheduleInputException internal constructor(message: String) : IllegalArgumentException(message)

internal inline fun requireSchedule(condition: Boolean, message: () -> String) {
    if (!condition) throw ScheduleInputException(message())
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
    fun atMinute(value: Int) = date.atStartOfDay().plusMinutes(value.toLong()).atZone(zone).toInstant().toEpochMilli()
    val range = atMinute(start) to atMinute(end)
    requireSchedule(range.second > range.first) { "Horário indisponível nesse fuso." }
    return range
}
suspend fun saveScheduleDraft(db: AppDatabase, professional: String, draft: ScheduleDraft, replacing: String? = null) {
    val proposed = draft.windows(professional)
    db.withTransaction {
        val dao = db.dao()
        requireSchedule(dao.professional(professional) != null) { "Profissional não encontrado." }
        val existing = dao.workingHours().first()
        if (replacing != null) requireSchedule(existing.any { it.id == replacing && it.professionalId == professional }) { "Este horário mudou. Feche a edição e selecione-o novamente." }
        draft.validateAgainst(professional, existing.filterNot { it.id == replacing })
        if (replacing != null) dao.deleteWorkingHours(replacing)
        proposed.forEach { dao.saveWorkingHours(it) }
    }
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
    val startZoned = Instant.ofEpochMilli(block.startsAtEpochMs).atZone(oldZone)
    val endZoned = Instant.ofEpochMilli(block.endsAtEpochMs).atZone(oldZone)
    val startDate = startZoned.toLocalDate()
    val endDate = endZoned.toLocalDate()
    if (!endDate.isAfter(startDate)) return null
    val expectedStartMs = startDate.atStartOfDay(oldZone).toInstant().toEpochMilli()
    val expectedEndMs = endDate.atStartOfDay(oldZone).toInstant().toEpochMilli()
    if (block.startsAtEpochMs != expectedStartMs || block.endsAtEpochMs != expectedEndMs) return null
    val newStartMs = startDate.atStartOfDay(newZone).toInstant().toEpochMilli()
    val newEndMs = endDate.atStartOfDay(newZone).toInstant().toEpochMilli()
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
