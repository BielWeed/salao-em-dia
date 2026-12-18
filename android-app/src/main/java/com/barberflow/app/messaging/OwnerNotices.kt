package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.agenda.AGENDA_LOCALE
import com.barberflow.app.agenda.TIME_FORMATTER
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.conversation.BookingChange
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

/**
 * O que o robô acabou de fazer e o dono precisa saber no celular. É recolhido DENTRO da transação do lote e só entregue
 * depois que ela gravou ([OperationalMessageProcessor]): lote desfeito não avisa, evento repetido não avisa.
 */
sealed interface OwnerNotice {
    /** O cliente desta conversa pediu um atendente (a conversa foi para HUMAN). */
    data class BarberRequested(val conversationId: String) : OwnerNotice

    /** O robô criou, cancelou ou remarcou um horário de verdade. */
    data class BookingChanged(val change: BookingChange) : OwnerNotice
}

/** Tudo que o aviso de horário precisa para ser escrito. Separado do banco para o texto ser testado sozinho. */
internal data class BookingNotice(
    val kind: BookingChangeKind,
    val appointmentId: String,
    val clientName: String,
    val startsAtEpochMs: Long,
    val previousStartsAtEpochMs: Long?,
    val serviceName: String,
    val professionalName: String,
    val zone: ZoneId,
)

/** Lê o que falta no banco (já gravado) e entrega o aviso. Nunca lança, para nada daqui derrubar o robô. */
internal object OwnerNoticeDelivery {
    private const val TAG = "OwnerNoticeDelivery"

    suspend fun deliver(context: Context, db: AppDatabase, notice: OwnerNotice) {
        try {
            when (notice) {
                is OwnerNotice.BarberRequested -> deliverBarberRequest(context, db, notice.conversationId)
                is OwnerNotice.BookingChanged -> deliverBooking(context, db, notice.change)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "aviso ao dono não saiu: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun deliverBarberRequest(context: Context, db: AppDatabase, conversationId: String) {
        val dao = db.dao()
        val binding = dao.messagingBinding(conversationId) ?: return
        val client = binding.clientId?.let { dao.client(it) }
        // A mesma regra de nome da tela Conversas: nome confirmado do cadastro, senão o rótulo do contato (nunca o nome provisório).
        BarberRequestAlerts(context).raise(conversationId, safeConversationName(binding, client))
    }

    private suspend fun deliverBooking(context: Context, db: AppDatabase, change: BookingChange) {
        val dao = db.dao()
        val appointment = dao.appointment(change.appointmentId) ?: return
        val expected = if (change.kind == BookingChangeKind.CANCELLED) "CANCELLED" else "CONFIRMED"
        // O horário pode ter mudado de novo entre a gravação e agora: avisa só o estado que ainda é verdade.
        if (appointment.status != expected) return
        val client = dao.client(appointment.clientId)
        val binding = dao.bindingsForClient(appointment.clientId).firstOrNull()
        val name = when {
            binding != null -> safeConversationName(binding, client)
            client != null && client.nameConfirmed && client.name.isNotBlank() -> client.name.trim()
            else -> "Cliente"
        }
        val zone = try {
            ZoneId.of(dao.settingsValue()?.timezone ?: "America/Sao_Paulo")
        } catch (_: java.time.DateTimeException) {
            ZoneId.of("America/Sao_Paulo")
        }
        BookingAlerts(context).raise(
            BookingNotice(
                kind = change.kind,
                appointmentId = appointment.id,
                clientName = name,
                startsAtEpochMs = appointment.startsAtEpochMs,
                previousStartsAtEpochMs = change.previousStartsAtEpochMs,
                // Com "qualquer profissional" o agendamento já guarda o escolhido.
                serviceName = dao.service(appointment.serviceId)?.name ?: "Serviço",
                professionalName = dao.professional(appointment.professionalId)?.name ?: "Profissional",
                zone = zone,
            ),
        )
    }

    /** Apagar os dados ou restaurar uma cópia: nenhum aviso de cliente ou horário pode ficar na bandeja. Nunca lança. */
    fun cancelAll(context: Context) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            for (active in manager.activeNotifications) {
                if (active.id == BarberRequestAlerts.NOTIFICATION_ID || active.id == BookingAlerts.NOTIFICATION_ID) {
                    manager.cancel(active.tag, active.id)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar os avisos de cliente: ${error.javaClass.simpleName}")
        }
    }
}

/**
 * Aviso no celular quando o robô marca, cancela ou remarca um horário (plano aprovado 18/12/2026).
 *
 * - Canal `agenda_robo`, id 7106, uma notificação por TIPO de evento: `novo:<id>`, `cancelado:<id>`, `remarcado:<id>:<novoInicio>`
 *   (um não apaga o outro; o mesmo evento repetido substitui a si mesmo e não toca de novo).
 * - Toque abre o app em Hoje. Na tela bloqueada só aparece a versão genérica, sem nome.
 * - Nunca lança: sem permissão ou com erro do sistema, não posta e segue.
 */
internal class BookingAlerts(
    context: Context,
    private val notifier: ((String?, Int, Notification) -> Unit)? = null,
) {
    private val context: Context = context.applicationContext ?: context

    fun raise(notice: BookingNotice): Boolean = try {
        if (!RobotAlerts.canPost(context)) {
            false
        } else {
            ensureChannel()
            val tag = tagFor(notice)
            val notification = build(notice, tag)
            val send = notifier
            if (send != null) {
                send(tag, NOTIFICATION_ID, notification)
            } else {
                val manager = context.getSystemService(NotificationManager::class.java)
                    ?: throw IllegalStateException("NotificationManager unavailable")
                manager.notify(tag, NOTIFICATION_ID, notification)
            }
            true
        }
    } catch (error: Exception) {
        Log.w(TAG, "aviso de horário não saiu: ${error.javaClass.simpleName}")
        false
    }

    private fun build(notice: BookingNotice, tag: String): Notification {
        val title = title(notice.kind, notice.clientName)
        val text = text(notice)
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID * 31 + tag.hashCode(),
            // Abre em Hoje: sem atalho para um dia específico da Agenda.
            MainActivity.openTabIntent(context, MainTab.HOJE, Uri.Builder().scheme("barberflow").authority("horario").appendPath(tag).build()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val generic = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(publicTitle(notice.kind))
            .build()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(generic)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                description = "Avisa quando o robô marca, cancela ou remarca um horário."
            },
        )
    }

    companion object {
        private const val TAG = "BookingAlerts"
        const val CHANNEL_ID = "agenda_robo"
        const val CHANNEL_NAME = "Horários marcados pelo robô"
        const val NOTIFICATION_ID = 7106

        private val DAY_MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM", AGENDA_LOCALE)

        fun tagFor(notice: BookingNotice): String = when (notice.kind) {
            BookingChangeKind.BOOKED -> "novo:${notice.appointmentId}"
            BookingChangeKind.CANCELLED -> "cancelado:${notice.appointmentId}"
            BookingChangeKind.RESCHEDULED -> "remarcado:${notice.appointmentId}:${notice.startsAtEpochMs}"
        }

        fun title(kind: BookingChangeKind, clientName: String): String = when (kind) {
            BookingChangeKind.BOOKED -> "Novo horário: $clientName"
            BookingChangeKind.CANCELLED -> "Horário cancelado: $clientName"
            BookingChangeKind.RESCHEDULED -> "Horário remarcado: $clientName"
        }

        fun publicTitle(kind: BookingChangeKind): String = when (kind) {
            BookingChangeKind.BOOKED -> "Novo horário marcado pelo robô"
            BookingChangeKind.CANCELLED -> "Horário cancelado pelo robô"
            BookingChangeKind.RESCHEDULED -> "Horário remarcado pelo robô"
        }

        fun text(notice: BookingNotice): String {
            fun dayAndTime(epochMs: Long): String {
                val at = Instant.ofEpochMilli(epochMs).atZone(notice.zone)
                return "${at.format(DAY_MONTH)} às ${at.format(TIME_FORMATTER)}"
            }
            return when (notice.kind) {
                BookingChangeKind.BOOKED -> {
                    val at = Instant.ofEpochMilli(notice.startsAtEpochMs).atZone(notice.zone)
                    val weekday = at.dayOfWeek.getDisplayName(TextStyle.FULL, AGENDA_LOCALE)
                        .replaceFirstChar { it.titlecase(AGENDA_LOCALE) }
                    "$weekday ${dayAndTime(notice.startsAtEpochMs)} · ${notice.serviceName} com ${notice.professionalName}"
                }
                BookingChangeKind.CANCELLED ->
                    "${dayAndTime(notice.previousStartsAtEpochMs ?: notice.startsAtEpochMs)} ficou livre"
                BookingChangeKind.RESCHEDULED -> {
                    val old = notice.previousStartsAtEpochMs
                    if (old == null) "Agora ${dayAndTime(notice.startsAtEpochMs)}"
                    else "${dayAndTime(old)} → ${dayAndTime(notice.startsAtEpochMs)}"
                }
            }
        }
    }
}
