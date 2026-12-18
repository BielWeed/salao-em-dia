package com.barberflow.app.screens

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.Destination
import java.time.ZoneId

/**
 * Tudo que o dono do banco (OperationalApp) já leu, entregue a toda tela. Acrescentar um dado aqui não muda
 * a assinatura de nenhuma tela: é por isso que as telas de aba podem ser refeitas em paralelo sem tocar o host.
 */
internal data class AppData(
    val services: List<ServiceEntity>,
    val professionals: List<ProfessionalEntity>,
    val clients: List<ClientEntity>,
    val appointments: List<AppointmentEntity>,
    val workingHours: List<WorkingHoursEntity>,
    val timeBlocks: List<TimeBlockEntity>,
    val messagingBindings: List<MessagingBindingEntity>,
    /** `null` até o banco responder. Atenção: o `paused` daqui é do simulador, não do robô do WhatsApp. */
    val botSettings: BotSettingsEntity?,
    val zone: ZoneId,
    val servicesLoaded: Boolean = true,
    val professionalsLoaded: Boolean = true,
    val clientsLoaded: Boolean = true,
    val appointmentsLoaded: Boolean = true,
    val workingHoursLoaded: Boolean = true,
    val timeBlocksLoaded: Boolean = true,
    val messagingBindingsLoaded: Boolean = true,
    val professionalServices: List<ProfessionalServiceEntity> = emptyList(),
    val professionalServicesLoaded: Boolean = true,
    /** Sessões das conversas do robô; só o cartão "Esperando atendimento" da tela Clientes lê. */
    val conversations: List<ConversationSessionEntity> = emptyList(),
    val conversationsLoaded: Boolean = true,
)

/** O que a tela pode pedir ao host: gravar com aviso de resultado, ir a outro lugar, abrir um agendamento. */
internal class ScreenHost(
    /** Há uma gravação em andamento: os botões que gravam ficam desligados. */
    val busy: Boolean,
    /** Roda a gravação, mostra o texto devolvido no topo e trata o erro. É o `execute` de sempre. */
    val execute: Execute,
    val navigate: (Destination) -> Unit,
    /** Abre as ações de um agendamento (remarcar ou cancelar). */
    val onOpenAppointment: (appointmentId: String) -> Unit,
) {
    fun openInstalacao() = navigate(Destination.Instalacao)
}
