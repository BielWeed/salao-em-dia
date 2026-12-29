package com.barberflow.app.conversation

import com.barberflow.app.barbearia.SEARCH_WHITESPACE
import com.barberflow.app.barbearia.trimUnicodeSpaces
import com.barberflow.app.contatos.stripIgnoredNameProbeCodePoints
import java.text.Normalizer
import java.util.Locale

enum class Step { START, ASK_NAME, SERVICE, PROFESSIONAL, DATE, TIME, REVIEW, CONFIRMING, COMPLETE, HUMAN }
enum class ConversationMode { BOOK, CANCEL, RESCHEDULE }
data class Session(val step: Step = Step.START, val service: String? = null, val professional: String? = null, val date: String? = null, val time: String? = null, val paused: Boolean = false,
    val mode: ConversationMode = ConversationMode.BOOK, val targetAppointmentId: String? = null)
data class Transition(
    val session: Session,
    val reply: String,
    val command: Command? = null,
    val messageKey: String? = null,
    val menuPrefix: String? = null,
    val unrecognizedInput: Boolean = false,
    val menuRendered: Boolean = false,
    val menuRebuilt: Boolean = false,
)
sealed interface Command {
    data class ConfirmBooking(val service: String, val professional: String, val date: String, val time: String): Command
    data class CancelBooking(val appointmentId: String): Command
    data class RescheduleBooking(val appointmentId: String, val date: String, val time: String): Command
}

private val ENGINE_COMBINING_MARKS = Regex("\\p{M}+")
internal const val ENGINE_COMMAND_START_TRIM = "*_~` "
internal const val ENGINE_COMMAND_END_TRIM = "*_~`.,)! "
internal fun trimCommandFormatting(text: String): String = text
    .trimStart { it in ENGINE_COMMAND_START_TRIM }
    .trimEnd { it in ENGINE_COMMAND_END_TRIM }
internal val CLOCK_TIME_REGEX = Regex("([01]\\d|2[0-3]):[0-5]\\d")
private val SHORT_DATE_REGEX = Regex("\\d{2}/\\d{2}")
private val FULL_DATE_REGEX = Regex("\\d{2}/\\d{2}/\\d{4}")

/**
 * Pure, persistent-state-friendly state machine: no Android or messaging dependency.
 * With [menusOnly] the texts it can hand to the customer name numbers, never words to type (the hybrid wording stays as it was).
 */
class ConversationEngine(private val greeting: String = "Olá!", private val invalidInput: String = "Não entendi.",
    private val menuQuestion: String = MessageTemplates.defaultBody("menu_question"), private val menusOnly: Boolean = false) {
    init { require(greeting.isNotBlank() && greeting.length <= 240 && invalidInput.isNotBlank() && invalidInput.length <= 240) }
    fun handle(current: Session, raw: String): Transition {
        val input = stripIgnoredNameProbeCodePoints(raw)
            .replace(SEARCH_WHITESPACE, " ")
            .trimUnicodeSpaces()
            .lowercase(Locale.ROOT)
        if (current.paused || current.step == Step.HUMAN) return Transition(current, "")
        val commandInput = trimCommandFormatting(
            Normalizer.normalize(input, Normalizer.Form.NFD)
                .replace(ENGINE_COMBINING_MARKS, ""),
        )
        if (commandInput in setOf("atendente", "falar com atendente", "falar com o atendente", "falar com a atendente", "falar com um atendente"))
            return Transition(current.copy(step=Step.HUMAN), "Certo. Um atendente continuará por aqui.")
        if (commandInput in setOf("reiniciar", "menu")) return menu(Session())
        if (commandInput == "voltar") return back(current)
        if (input.isBlank()) return invalid(current)
        return when (current.step) {
            Step.START, Step.ASK_NAME -> menu(current.copy(step=Step.SERVICE))
            Step.SERVICE -> selected(
                current.copy(step = Step.PROFESSIONAL, service = raw.trimUnicodeSpaces()),
                "Escolha o profissional (ou digite qualquer):",
            )
            Step.PROFESSIONAL -> Transition(
                current.copy(step = Step.DATE, professional = raw.trimUnicodeSpaces()),
                "Informe a data (DD/MM ou DD/MM/AAAA):",
                messageKey = "choose_date",
            )
            Step.DATE -> if (validDate(input)) selected(current.copy(step=Step.TIME, date=input), "Informe o horário (HH:mm):") else invalid(current)
            Step.TIME -> if (CLOCK_TIME_REGEX.matches(input)) selected(current.copy(step=Step.REVIEW, time=input), "Revise os dados e digite confirmar.") else invalid(current)
            Step.REVIEW -> if (commandInput == "confirmar") {
                if (current.mode == ConversationMode.CANCEL) {
                    val target = current.targetAppointmentId?.takeIf { it.isNotBlank() } ?: return invalid(current)
                    return Transition(current.copy(step = Step.CONFIRMING), "", Command.CancelBooking(target))
                }
                if (current.service.isNullOrBlank() || current.professional.isNullOrBlank() || current.date.isNullOrBlank() || current.time.isNullOrBlank()) return invalid(current)
                val command = if (current.mode == ConversationMode.RESCHEDULE) {
                    val target = current.targetAppointmentId?.takeIf { it.isNotBlank() } ?: return invalid(current)
                    Command.RescheduleBooking(target, current.date!!, current.time!!)
                } else Command.ConfirmBooking(current.service!!, current.professional!!, current.date!!, current.time!!)
                Transition(current.copy(step=Step.CONFIRMING), "", command)
            } else invalid(current)
            Step.CONFIRMING -> Transition(current, "")
            Step.COMPLETE -> complete(current)
            Step.HUMAN -> Transition(current, "Atendimento humano ativo.")
        }
    }
    private fun validDate(input: String): Boolean = when {
        SHORT_DATE_REGEX.matches(input) -> try {
            java.time.MonthDay.of(input.substring(3).toInt(), input.substring(0, 2).toInt())
            true
        } catch (_: java.time.DateTimeException) {
            false
        }
        FULL_DATE_REGEX.matches(input) -> try {
            java.time.LocalDate.parse(
                input,
                java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu")
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT),
            )
            true
        } catch (_: java.time.DateTimeException) {
            false
        }
        else -> false
    }
    private fun menu(session: Session) = Transition(session.copy(step=Step.SERVICE), "$greeting $menuQuestion", messageKey = "greeting")
    private fun selected(session: Session, reply: String) = Transition(session, reply)
    fun invalid(
        session: Session,
        instructions: String = if (menusOnly) MenuCopy.MAIN_FOOTER + MenuCopy.menusFooter(true) else "Tente novamente, digite *voltar* ou *atendente*.",
    ) = Transition(session, "$invalidInput $instructions", messageKey = "invalid", unrecognizedInput = true)
    private fun complete(session: Session) = if (menusOnly) {
        Transition(session, "Esta ação já foi concluída.${MenuCopy.menusFooter(true)}", messageKey = "complete_menus")
    } else Transition(
        session,
        "Esta ação já foi concluída. Responda *menu* para começar novamente ou *agendamentos* para consultar.",
        messageKey = "complete",
    )
    private fun back(session: Session): Transition {
        if (session.step == Step.COMPLETE) return complete(session)
        if (session.mode == ConversationMode.CANCEL) return menu(Session())
        if (session.mode == ConversationMode.RESCHEDULE) {
            val next = when (session.step) {
                Step.REVIEW -> session.copy(step = Step.TIME, time = null)
                Step.TIME -> session.copy(step = Step.DATE, date = null, time = null)
                else -> session
            }
            val rescheduleDatePrompt = if (menusOnly) "Escolha a nova data pelo *número*.${MenuCopy.menusFooter(true)}" else "Informe a nova data, ou digite menu para sair."
            return Transition(next, if (next.step == Step.DATE) rescheduleDatePrompt else "Informe o novo horário.")
        }
        val next = when (session.step) {
            Step.SERVICE -> session.copy(step = Step.START, service = null, professional = null, date = null, time = null)
            Step.PROFESSIONAL -> session.copy(step = Step.SERVICE, service = null, professional = null, date = null, time = null)
            Step.DATE -> session.copy(step = Step.PROFESSIONAL, professional = null, date = null, time = null)
            Step.TIME -> session.copy(step = Step.DATE, date = null, time = null)
            Step.REVIEW -> session.copy(step = Step.TIME, time = null)
            else -> session
        }
        return Transition(next, "Voltamos uma etapa. Continue por favor.")
    }
}
