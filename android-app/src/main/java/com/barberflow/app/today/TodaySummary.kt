package com.barberflow.app.today

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.effectivePriceCents
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

const val APPOINTMENT_STATUS_CONFIRMED = "CONFIRMED"
const val APPOINTMENT_STATUS_CANCELLED = "CANCELLED"

val DEFAULT_BUSINESS_ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")

/**
 * Item da lista do dia na tela "Hoje", já com nomes resolvidos e horários locais no fuso da agenda.
 * Segue o mesmo critério do restante do app: apenas `CONFIRMED` conta como atendimento ativo;
 * qualquer outro status (em especial `CANCELLED`) é tratado como cancelado.
 */
data class TodayAppointment(
    val appointmentId: String,
    val clientName: String,
    val serviceName: String,
    val professionalName: String,
    val startsAt: LocalTime,
    val endsAt: LocalTime,
    val status: String,
) {
    val isCancelled: Boolean get() = status != APPOINTMENT_STATUS_CONFIRMED
}

/**
 * Resumo puro do dia para a tela "Hoje".
 * `expectedRevenueCents` usa centavos (`Long`), mesma unidade de `ServiceEntity.priceCents`.
 */
data class TodaySummary(
    val date: LocalDate,
    val totalAppointments: Int,
    val nextAppointment: TodayAppointment?,
    val appointments: List<TodayAppointment>,
    val expectedRevenueCents: Long,
)

internal data class TodayDayEntry(
    val appointment: AppointmentEntity,
    val item: TodayAppointment,
    val servicePriceCents: Long,
)

internal data class TodaySummaryResult(
    val summary: TodaySummary,
    val activeEntries: List<TodayDayEntry>,
)

/**
 * Calcula o resumo do dia sem depender de Room, Compose ou relógio do sistema.
 * Filtra os agendamentos cuja data local em [zone] coincide com [today], ordena por horário
 * crescente e ignora cancelados na contagem, no próximo atendimento e no faturamento previsto.
 * Quando um serviço não existe em [services], o atendimento continua contando, usa o preço guardado
 * no agendamento (ou `0L` se não houver) e recebe `serviceName` vazio.
 */
fun buildTodaySummary(
    appointments: List<AppointmentEntity>,
    services: List<ServiceEntity>,
    clients: List<ClientEntity>,
    professionals: List<ProfessionalEntity>,
    today: LocalDate,
    now: LocalTime,
    zone: ZoneId = DEFAULT_BUSINESS_ZONE,
    nowEpochMs: Long? = null,
): TodaySummary = buildTodaySummaryWithEntries(
    appointments = appointments,
    services = services,
    clients = clients,
    professionals = professionals,
    today = today,
    now = now,
    zone = zone,
    nowEpochMs = nowEpochMs,
).summary

internal fun buildTodaySummaryWithEntries(
    appointments: List<AppointmentEntity>,
    services: List<ServiceEntity>,
    clients: List<ClientEntity>,
    professionals: List<ProfessionalEntity>,
    today: LocalDate,
    now: LocalTime,
    zone: ZoneId = DEFAULT_BUSINESS_ZONE,
    nowEpochMs: Long? = null,
): TodaySummaryResult {
    val servicesById = services.associateBy { it.id }
    val clientsById = clients.associateBy { it.id }
    val professionalsById = professionals.associateBy { it.id }

    val dayStartMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
    // +2 dias no limite superior cobre zonas IANA com fall-back cruzando meia-noite para tras.
    val dayEndMs = today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()

    val dayEntries = appointments
        .mapNotNull { appointment ->
            val startsAtMs = appointment.startsAtEpochMs
            if (startsAtMs < dayStartMs || startsAtMs >= dayEndMs) return@mapNotNull null
            val startZoned = Instant.ofEpochMilli(startsAtMs).atZone(zone)
            if (startZoned.toLocalDate() != today) return@mapNotNull null
            val endZoned = Instant.ofEpochMilli(appointment.endsAtEpochMs).atZone(zone)
            val service = servicesById[appointment.serviceId]
            val item = TodayAppointment(
                appointmentId = appointment.id,
                clientName = clientsById[appointment.clientId]?.name.orEmpty(),
                serviceName = service?.name.orEmpty(),
                professionalName = professionalsById[appointment.professionalId]?.name.orEmpty(),
                startsAt = startZoned.toLocalTime(),
                endsAt = endZoned.toLocalTime(),
                status = appointment.status,
            )
            TodayDayEntry(
                appointment = appointment,
                item = item,
                servicePriceCents = effectivePriceCents(appointment, service),
            )
        }
        .sortedWith(compareBy<TodayDayEntry>({ it.appointment.startsAtEpochMs }, { it.appointment.id }))

    val activeEntries = dayEntries.filter { !it.item.isCancelled }
    val effectiveNowEpochMs = nowEpochMs ?: today.atTime(now).atZone(zone).toInstant().toEpochMilli()
    val nextAppointment = activeEntries
        .firstOrNull { it.appointment.startsAtEpochMs >= effectiveNowEpochMs }
        ?.item

    val summary = TodaySummary(
        date = today,
        totalAppointments = activeEntries.size,
        nextAppointment = nextAppointment,
        appointments = dayEntries.map { it.item },
        expectedRevenueCents = sumExpectedRevenueCents(activeEntries),
    )
    return TodaySummaryResult(
        summary = summary,
        activeEntries = activeEntries,
    )
}

private fun sumExpectedRevenueCents(entries: List<TodayDayEntry>): Long {
    var total = 0L
    for (entry in entries) {
        val price = entry.servicePriceCents.coerceAtLeast(0L)
        total = try {
            Math.addExact(total, price)
        } catch (_: ArithmeticException) {
            return Long.MAX_VALUE
        }
    }
    return total
}
