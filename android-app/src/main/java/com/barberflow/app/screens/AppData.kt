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
import com.barberflow.app.ui.shell.MainTab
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
    /** A leitura das sessões falhou (só elas): o cartão "Esperando o barbeiro" não tem de onde sair e Clientes avisa, calmo. */
    val conversationsFailed: Boolean = false,
    /** Nova tentativa de leitura das conversas (botão "Tentar de novo" do cartão 02d) em andamento. */
    val conversationsRetrying: Boolean = false,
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
    /** Abre a aba Clientes já no filtro "Com você" (o cartão e o banner da Hoje). */
    val openClientesComVoce: () -> Unit = { navigate(Destination.Tab(MainTab.CLIENTES)) },
) {
    fun openInstalacao() = navigate(Destination.Instalacao)
}
