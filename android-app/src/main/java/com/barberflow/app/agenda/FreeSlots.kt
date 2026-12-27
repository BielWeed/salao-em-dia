package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

private const val MINUTES_PER_DAY = 1440

/**
 * Filtra as janelas de expediente de [professionalId] no dia da semana de [date] e funde
 * janelas contíguas ou sobrepostas (`start <= previousEnd`), devolvendo os intervalos
 * `[fromEpochMs, untilEpochMs)` ordenados no fuso [zone].
 *
 * Se a última janela fundida de [date] terminar em `1440` (`24:00`) e a primeira janela fundida de
 * `date.plusDays(1)` começar em `0` (`00:00`), estende a última janela de [date] até o fim dessa
 * primeira janela de `D+1` no fuso [zone] (preservando precisão em DST).
 */
internal fun mergedWorkingHourEpochRanges(
    workingHours: List<WorkingHoursEntity>,
    professionalId: String,
    date: LocalDate,
    zone: ZoneId,
): List<Pair<Long, Long>> {
    if (professionalId.isBlank()) return emptyList()
    val dayOfWeek = date.dayOfWeek.value
    val filtered = workingHours.filter { it.professionalId == professionalId && it.dayOfWeek == dayOfWeek }
    if (filtered.isEmpty()) return emptyList()
    val mergedMinutes = mergeMinuteRanges(filtered)
    val nextDayMergedMinutes = if (mergedMinutes.lastOrNull()?.second == MINUTES_PER_DAY) {
        val nextDayOfWeek = date.plusDays(1).dayOfWeek.value
        val nextFiltered = workingHours.filter { it.professionalId == professionalId && it.dayOfWeek == nextDayOfWeek }
        if (nextFiltered.isEmpty()) emptyList() else mergeMinuteRanges(nextFiltered)
    } else {
        emptyList()
    }
    return minuteRangesToMergedEpochRanges(mergedMinutes, date, zone, nextDayMergedMinutes)
}

private fun mergeMinuteRanges(hours: List<WorkingHoursEntity>): List<Pair<Int, Int>> {
    val sortedMinutes = hours.sortedWith(compareBy<WorkingHoursEntity>({ it.startMinute }, { it.endMinute }))
    val mergedMinutes = mutableListOf<Pair<Int, Int>>()
    for (entry in sortedMinutes) {
        val last = mergedMinutes.lastOrNull()
        if (last != null && entry.startMinute <= last.second) {
            mergedMinutes[mergedMinutes.lastIndex] = last.first to maxOf(last.second, entry.endMinute)
        } else {
            mergedMinutes.add(entry.startMinute to entry.endMinute)
        }
    }
    return mergedMinutes
}

private fun localDateTimeToEpochMsResolvingGap(local: LocalDateTime, zone: ZoneId): Long {
    val transition = zone.rules.getTransition(local)
    return if (transition != null && transition.isGap) {
        transition.instant.toEpochMilli()
    } else {
        local.atZone(zone).toInstant().toEpochMilli()
    }
}

private fun minuteRangesToMergedEpochRanges(
    mergedMinutes: List<Pair<Int, Int>>,
    date: LocalDate,
    zone: ZoneId,
    nextDayMergedMinutes: List<Pair<Int, Int>> = emptyList(),
): List<Pair<Long, Long>> {
    val dayStartLocal = date.atStartOfDay()
    val epochRanges = mergedMinutes
        .mapNotNull { (startMinute, endMinute) ->
            val from = localDateTimeToEpochMsResolvingGap(dayStartLocal.plusMinutes(startMinute.toLong()), zone)
            val until = localDateTimeToEpochMsResolvingGap(dayStartLocal.plusMinutes(endMinute.toLong()), zone)
            if (until > from) from to until else null
        }
        .sortedWith(compareBy<Pair<Long, Long>>({ it.first }, { it.second }))

    val mergedEpoch = mutableListOf<Pair<Long, Long>>()
    for (range in epochRanges) {
        val last = mergedEpoch.lastOrNull()
        if (last != null && range.first <= last.second) {
            mergedEpoch[mergedEpoch.lastIndex] = last.first to maxOf(last.second, range.second)
        } else {
            mergedEpoch.add(range)
        }
    }

    val lastMinutes = mergedMinutes.lastOrNull()
    val firstNextMinutes = nextDayMergedMinutes.firstOrNull()
    if (mergedEpoch.isNotEmpty() &&
        lastMinutes != null &&
        lastMinutes.first < lastMinutes.second &&
        lastMinutes.second == MINUTES_PER_DAY &&
        firstNextMinutes != null &&
        firstNextMinutes.first == 0 &&
        firstNextMinutes.second > 0
    ) {
        val nextDate = date.plusDays(1)
        val nextDayStartEpochMs = nextDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val lastEpoch = mergedEpoch.last()
        if (lastEpoch.second == nextDayStartEpochMs) {
            val extendedUntil = localDateTimeToEpochMsResolvingGap(
                nextDate.atStartOfDay().plusMinutes(firstNextMinutes.second.toLong()),
                zone,
            )
            if (extendedUntil > lastEpoch.second) {
                mergedEpoch[mergedEpoch.lastIndex] = lastEpoch.first to extendedUntil
            }
        }
    }
    return mergedEpoch
}

/**
 * Intervalos ocupados de um único profissional ordenados por início e fundidos (`start <= prevEnd`),
 * permitindo localizar o início do dia em O(log M) e avançar o ponteiro em O(1) amortizado por candidato.
 */
private class BusySchedule(
    val mergedStarts: LongArray,
    val mergedEnds: LongArray,
    val degenerateStarts: LongArray,
    val degenerateEnds: LongArray,
) {
    val size: Int get() = mergedStarts.size

    fun firstEndingAfter(epochMs: Long): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (mergedEnds[mid] <= epochMs) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    fun hasDegenerateOverlap(startEpochMs: Long, endEpochMs: Long): Boolean {
        for (i in degenerateStarts.indices) {
            if (degenerateStarts[i] < endEpochMs && degenerateEnds[i] > startEpochMs) {
                return true
            }
        }
        return false
    }

    companion object {
        val EMPTY = BusySchedule(LongArray(0), LongArray(0), LongArray(0), LongArray(0))

        fun fromIntervals(
            normal: MutableList<Pair<Long, Long>>,
            degenerate: List<Pair<Long, Long>>,
        ): BusySchedule {
            val mergedStarts: LongArray
            val mergedEnds: LongArray
            if (normal.isEmpty()) {
                mergedStarts = LongArray(0)
                mergedEnds = LongArray(0)
            } else {
                normal.sortWith(compareBy<Pair<Long, Long>>({ it.first }, { it.second }))
                val tempStarts = LongArray(normal.size)
                val tempEnds = LongArray(normal.size)
                var count = 0
                for ((start, end) in normal) {
                    if (count > 0 && start <= tempEnds[count - 1]) {
                        if (end > tempEnds[count - 1]) {
                            tempEnds[count - 1] = end
                        }
                    } else {
                        tempStarts[count] = start
                        tempEnds[count] = end
                        count++
                    }
                }
                mergedStarts = if (count == tempStarts.size) tempStarts else tempStarts.copyOf(count)
                mergedEnds = if (count == tempEnds.size) tempEnds else tempEnds.copyOf(count)
            }
            val degStarts = LongArray(degenerate.size) { degenerate[it].first }
            val degEnds = LongArray(degenerate.size) { degenerate[it].second }
            return BusySchedule(mergedStarts, mergedEnds, degStarts, degEnds)
        }
    }
}

private inline fun scanDaySlots(
    date: LocalDate,
    durationMs: Long,
    nowEpochMs: Long,
    zone: ZoneId,
    dayWindows: List<Pair<Long, Long>>,
    busy: BusySchedule,
    excludedStartEpochMs: Long?,
    onValidSlot: (LocalTime) -> Boolean,
) {
    if (dayWindows.isEmpty()) return
    val mergedStarts = busy.mergedStarts
    val mergedEnds = busy.mergedEnds
    val busySize = busy.size
    val hasDegenerate = busy.degenerateStarts.isNotEmpty()
    val nextDayStartEpochMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val firstStart = maxOf(dayWindows.first().first, nowEpochMs)
    var busyIndex = if (busySize > 0) busy.firstEndingAfter(firstStart) else 0

    for ((from, until) in dayWindows) {
        if (from >= nextDayStartEpochMs) break
        if (until - from < durationMs) continue
        var start = if (from > nowEpochMs) {
            from
        } else {
            if (nowEpochMs >= until || until - nowEpochMs <= durationMs) continue
            val steps = (nowEpochMs - from) / durationMs + 1L
            from + steps * durationMs
        }
        while (until - start >= durationMs) {
            if (start >= nextDayStartEpochMs) break
            val end = start + durationMs
            while (busyIndex < busySize && mergedEnds[busyIndex] <= start) {
                busyIndex++
            }
            val occupied = (busyIndex < busySize && mergedStarts[busyIndex] < end) ||
                (hasDegenerate && busy.hasDegenerateOverlap(start, end))
            if (!occupied && (excludedStartEpochMs == null || start != excludedStartEpochMs)) {
                val local = Instant.ofEpochMilli(start).atZone(zone).toLocalDateTime()
                if (local.toLocalDate() == date && zone.rules.getValidOffsets(local).size == 1) {
                    if (!onValidSlot(local.toLocalTime())) return
                }
            }
            start = end
        }
    }
}

/**
 * Índice reutilizável de expediente, folgas e agendamentos agrupados uma única vez por profissional
 * e dia da semana, com intervalos ocupados ordenados e fundidos para evitar varrer toda a agenda
 * a cada combinação de dia × profissional × horário candidato.
 */
internal class FreeSlotsIndex(
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
) {
    private val workingMinutesByProfAndDay: Map<String, Map<Int, List<Pair<Int, Int>>>>
    private val busyByProfessional: Map<String, BusySchedule>

    init {
        val hoursGrouped = mutableMapOf<String, MutableMap<Int, MutableList<WorkingHoursEntity>>>()
        for (hours in workingHours) {
            if (hours.professionalId.isBlank()) continue
            hoursGrouped
                .getOrPut(hours.professionalId) { mutableMapOf() }
                .getOrPut(hours.dayOfWeek) { mutableListOf() }
                .add(hours)
        }
        workingMinutesByProfAndDay = hoursGrouped.mapValues { (_, byDay) ->
            byDay.mapValues { (_, list) -> mergeMinuteRanges(list) }
        }

        val normalByProf = mutableMapOf<String, MutableList<Pair<Long, Long>>>()
        val degenerateByProf = mutableMapOf<String, MutableList<Pair<Long, Long>>>()

        fun addBusy(professionalId: String, start: Long, end: Long) {
            if (professionalId !in workingMinutesByProfAndDay) return
            if (end > start) {
                normalByProf.getOrPut(professionalId) { mutableListOf() }.add(start to end)
            } else {
                degenerateByProf.getOrPut(professionalId) { mutableListOf() }.add(start to end)
            }
        }

        for (block in blocks) {
            addBusy(block.professionalId, block.startsAtEpochMs, block.endsAtEpochMs)
        }
        for (appointment in appointments) {
            if (appointment.status == STATUS_CONFIRMED) {
                addBusy(appointment.professionalId, appointment.startsAtEpochMs, appointment.endsAtEpochMs)
            }
        }

        val busyProfessionals = normalByProf.keys + degenerateByProf.keys
        busyByProfessional = busyProfessionals.associateWith { pid ->
            BusySchedule.fromIntervals(
                normal = normalByProf[pid] ?: mutableListOf(),
                degenerate = degenerateByProf[pid].orEmpty(),
            )
        }
    }

    private fun dayWindowsFor(
        date: LocalDate,
        zone: ZoneId,
        professionalId: String,
    ): List<Pair<Long, Long>> {
        val byDay = workingMinutesByProfAndDay[professionalId] ?: return emptyList()
        val mergedMinutes = byDay[date.dayOfWeek.value] ?: return emptyList()
        val nextDayMergedMinutes = if (mergedMinutes.lastOrNull()?.second == MINUTES_PER_DAY) {
            byDay[date.plusDays(1).dayOfWeek.value].orEmpty()
        } else {
            emptyList()
        }
        return minuteRangesToMergedEpochRanges(mergedMinutes, date, zone, nextDayMergedMinutes)
    }

    fun freeSlots(
        date: LocalDate,
        durationMs: Long,
        nowEpochMs: Long,
        zone: ZoneId,
        professionalId: String,
        excludedStartEpochMs: Long? = null,
    ): List<LocalTime> {
        if (durationMs <= 0L || professionalId.isBlank()) return emptyList()
        val dayWindows = dayWindowsFor(date, zone, professionalId)
        if (dayWindows.isEmpty()) return emptyList()
        val busy = busyByProfessional[professionalId] ?: BusySchedule.EMPTY
        val result = mutableListOf<LocalTime>()
        scanDaySlots(date, durationMs, nowEpochMs, zone, dayWindows, busy, excludedStartEpochMs) { time ->
            if (result.lastOrNull() != time) {
                result.add(time)
            }
            true
        }
        return result
    }

    fun hasAnyFreeSlot(
        date: LocalDate,
        durationMs: Long,
        nowEpochMs: Long,
        zone: ZoneId,
        professionalId: String,
        excludedStartEpochMs: Long? = null,
    ): Boolean {
        if (durationMs <= 0L || professionalId.isBlank()) return false
        val dayWindows = dayWindowsFor(date, zone, professionalId)
        if (dayWindows.isEmpty()) return false
        val busy = busyByProfessional[professionalId] ?: BusySchedule.EMPTY
        var found = false
        scanDaySlots(date, durationMs, nowEpochMs, zone, dayWindows, busy, excludedStartEpochMs) {
            found = true
            false
        }
        return found
    }
}

/**
 * Calcula todos os horários de início livres de [professionalId] na data [date] (no fuso [zone])
 * para um serviço de duração [durationMs], sem depender de DAO, relógio do sistema ou Compose.
 *
 * Regras aplicadas (espelhando `BookingStore` e `PersistentConversationCoordinator`):
 * - Considera janelas de [workingHours] de [professionalId] cujo `dayOfWeek` coincide com
 *   `date.dayOfWeek.value` (ISO: 1=segunda .. 7=domingo), fundindo janelas contíguas ou sobrepostas.
 *   Quando a última janela fundida de [date] termina em `24:00` (`1440`) e a primeira de
 *   `date.plusDays(1)` começa em `00:00` (`0`), elas são fundidas para acomodar atendimentos que
 *   atravessam a meia-noite, emitindo apenas horários de início em [date].
 * - Em cada janela `[from, until]`, percorre candidatos a partir de `from` em passos de [durationMs]
 *   enquanto o atendimento couber inteiro na janela (`start + durationMs <= until`).
 * - Exige horário estritamente futuro (`start > nowEpochMs`).
 * - Exclui horários locais ambíguos ou inexistentes em transições de horário de verão
 *   (`zone.rules.getValidOffsets(local).size != 1`), espelhando `slot()` do coordenador.
 * - Exclui qualquer intervalo `[start, start + durationMs)` que sobreponha um bloqueio/folga
 *   ([TimeBlockEntity]) do mesmo profissional (`startsAtEpochMs < end && endsAtEpochMs > start`).
 * - Exclui qualquer intervalo que sobreponha um agendamento `CONFIRMED` ([AppointmentEntity]) do
 *   mesmo profissional (`startsAtEpochMs < end && endsAtEpochMs > start`). Agendamentos com outro
 *   status (ex.: `CANCELLED`) não ocupam; intervalos apenas adjacentes não conflitam.
 * - Devolve a lista ordenada cronologicamente e sem duplicatas (sem truncar a quantidade).
 */
fun freeSlots(
    date: LocalDate,
    durationMs: Long,
    nowEpochMs: Long,
    zone: ZoneId,
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    professionalId: String,
): List<LocalTime> {
    if (durationMs <= 0L || professionalId.isBlank()) return emptyList()

    val dayWindows = mergedWorkingHourEpochRanges(workingHours, professionalId, date, zone)
    if (dayWindows.isEmpty()) return emptyList()

    val dayStart = dayWindows.first().first
    val dayEnd = dayWindows.last().second
    val normal = mutableListOf<Pair<Long, Long>>()
    val degenerate = mutableListOf<Pair<Long, Long>>()
    for (block in blocks) {
        if (block.professionalId == professionalId &&
            block.startsAtEpochMs < dayEnd &&
            block.endsAtEpochMs > dayStart
        ) {
            if (block.endsAtEpochMs > block.startsAtEpochMs) {
                normal.add(block.startsAtEpochMs to block.endsAtEpochMs)
            } else {
                degenerate.add(block.startsAtEpochMs to block.endsAtEpochMs)
            }
        }
    }
    for (appointment in appointments) {
        if (appointment.professionalId == professionalId &&
            appointment.status == STATUS_CONFIRMED &&
            appointment.startsAtEpochMs < dayEnd &&
            appointment.endsAtEpochMs > dayStart
        ) {
            if (appointment.endsAtEpochMs > appointment.startsAtEpochMs) {
                normal.add(appointment.startsAtEpochMs to appointment.endsAtEpochMs)
            } else {
                degenerate.add(appointment.startsAtEpochMs to appointment.endsAtEpochMs)
            }
        }
    }

    val busy = BusySchedule.fromIntervals(normal, degenerate)
    val result = mutableListOf<LocalTime>()
    scanDaySlots(date, durationMs, nowEpochMs, zone, dayWindows, busy, excludedStartEpochMs = null) { time ->
        if (result.lastOrNull() != time) {
            result.add(time)
        }
        true
    }
    return result
}
