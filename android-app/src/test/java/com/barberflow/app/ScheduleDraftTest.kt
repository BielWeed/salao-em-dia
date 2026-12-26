package com.barberflow.app

import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ScheduleDraftTest {
    @Test fun expectedValidationHasSafeSpecificMessageForUi() {
        val failure = assertThrows(IllegalArgumentException::class.java) { ScheduleDraft(emptySet(),540,1080).windows("p") }
        assertEquals("ScheduleInputException",failure.javaClass.simpleName)
        assertEquals("Selecione ao menos um dia da semana.",failure.message)
        val blockFailure = assertThrows(IllegalArgumentException::class.java) { scheduleBlockRange(LocalDate.of(2026,9,17),ZoneId.of("America/Sao_Paulo"),false,1080,540) }
        assertEquals("ScheduleInputException",blockFailure.javaClass.simpleName)
        assertEquals("O fim do bloqueio deve ser depois do início.",blockFailure.message)
    }
    @Test fun multipleDaysAndLunchBecomeSeparateWindows() {
        val rows = ScheduleDraft(setOf(1, 5), 540, 1080, 720, 780).windows("p")
        assertEquals(listOf(1,1,5,5), rows.map { it.dayOfWeek })
        assertEquals(listOf(540 to 720,780 to 1080,540 to 720,780 to 1080), rows.map { it.startMinute to it.endMinute })
    }
    @Test fun invalidHoursAndLunchAreRejected() {
        listOf(ScheduleDraft(emptySet(),540,1080), ScheduleDraft(setOf(8),540,1080),
            ScheduleDraft(setOf(1),1080,540), ScheduleDraft(setOf(1),540,1080,540,780),
            ScheduleDraft(setOf(1),540,1080,780,720), ScheduleDraft(setOf(1),540,1080,720,null)
        ).forEach { assertThrows(IllegalArgumentException::class.java) { it.windows("p") } }
    }
    @Test fun overlapIsRejectedButAdjacentAndOtherProfessionalAreAllowed() {
        val draft = ScheduleDraft(setOf(1),540,720)
        draft.validateAgainst("p", listOf(WorkingHoursEntity("a","p",1,720,900),WorkingHoursEntity("b","q",1,540,720)))
        assertThrows(IllegalArgumentException::class.java) { draft.validateAgainst("p", listOf(WorkingHoursEntity("a","p",1,600,800))) }
    }
    @Test fun wholeDayUsesLocalMidnightAndNextDayAcrossDst() {
        val zone = ZoneId.of("America/New_York")
        val range = scheduleBlockRange(LocalDate.of(2026,3,8),zone,true,540,1080)
        assertEquals(23L*60*60*1000,range.second-range.first)
    }
    @Test fun partialBlockRejectsBackwardHours() {
        assertThrows(IllegalArgumentException::class.java) { scheduleBlockRange(LocalDate.of(2026,9,17),ZoneId.of("America/Sao_Paulo"),false,1080,540) }
    }

    @Test fun `reanchorAllDayTimeBlock moves single and multi day midnights to new zone and leaves timed blocks untouched`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")
        val noronha = ZoneId.of("America/Noronha")
        val christmas = LocalDate.of(2026, 12, 25)

        val (singleStart, singleEnd) = scheduleBlockRange(christmas, saoPaulo, allDay = true, start = 0, end = 0)
        val singleDay = TimeBlockEntity("single", "p1", singleStart, singleEnd, "Folga — dia inteiro")

        val toAcre = reanchorAllDayTimeBlock(singleDay, saoPaulo, rioBranco)
        assertEquals(Instant.parse("2026-12-25T05:00:00Z").toEpochMilli(), toAcre?.startsAtEpochMs)
        assertEquals(Instant.parse("2026-12-26T05:00:00Z").toEpochMilli(), toAcre?.endsAtEpochMs)
        assertEquals("Folga — dia inteiro", toAcre?.reason)

        val toNoronha = reanchorAllDayTimeBlock(singleDay, saoPaulo, noronha)
        assertEquals(Instant.parse("2026-12-25T02:00:00Z").toEpochMilli(), toNoronha?.startsAtEpochMs)
        assertEquals(Instant.parse("2026-12-26T02:00:00Z").toEpochMilli(), toNoronha?.endsAtEpochMs)

        assertNull(reanchorAllDayTimeBlock(singleDay, saoPaulo, saoPaulo))

        val multiDay = TimeBlockEntity(
            id = "multi",
            professionalId = "p1",
            startsAtEpochMs = LocalDate.of(2026, 12, 24).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            endsAtEpochMs = LocalDate.of(2026, 12, 27).atStartOfDay(saoPaulo).toInstant().toEpochMilli(),
            reason = "Recesso",
        )
        val multiToAcre = reanchorAllDayTimeBlock(multiDay, saoPaulo, rioBranco)
        assertEquals(Instant.parse("2026-12-24T05:00:00Z").toEpochMilli(), multiToAcre?.startsAtEpochMs)
        assertEquals(Instant.parse("2026-12-27T05:00:00Z").toEpochMilli(), multiToAcre?.endsAtEpochMs)

        val multiToNoronha = reanchorAllDayTimeBlock(multiDay, saoPaulo, noronha)
        assertEquals(Instant.parse("2026-12-24T02:00:00Z").toEpochMilli(), multiToNoronha?.startsAtEpochMs)
        assertEquals(Instant.parse("2026-12-27T02:00:00Z").toEpochMilli(), multiToNoronha?.endsAtEpochMs)

        val (timedStart, timedEnd) = scheduleBlockRange(christmas, saoPaulo, allDay = false, start = 14 * 60, end = 16 * 60)
        val timed = TimeBlockEntity("timed", "p1", timedStart, timedEnd, "Bloqueio manual")
        assertNull(reanchorAllDayTimeBlock(timed, saoPaulo, rioBranco))
        assertNull(reanchorAllDayTimeBlock(timed, saoPaulo, noronha))

        val (morningStart, morningEnd) = scheduleBlockRange(christmas, saoPaulo, allDay = false, start = 0, end = 12 * 60)
        assertNull(reanchorAllDayTimeBlock(TimeBlockEntity("am", "p1", morningStart, morningEnd, "Manhã"), saoPaulo, rioBranco))

        val (afternoonStart, afternoonEnd) = scheduleBlockRange(christmas, saoPaulo, allDay = false, start = 12 * 60, end = 24 * 60)
        assertNull(reanchorAllDayTimeBlock(TimeBlockEntity("pm", "p1", afternoonStart, afternoonEnd, "Tarde"), saoPaulo, rioBranco))
    }

    @Test fun `pendingSaveDraftSignature arms only for new windows without replacingId and runWithSavingDraftSignature clears only matching non-cancellation failures`() = runBlocking {
        val existing = listOf(WorkingHoursEntity("w1", "p1", 1, 540, 1080))

        // Sem replacingId e com janela ainda ausente -> arma assinatura.
        val armed = pendingSaveDraftSignature(
            hours = existing,
            professionalId = "p1",
            replacingId = null,
            dayMask = 1 shl 1, // terça
            start = 540,
            end = 1080,
            breakStart = null,
            breakEnd = null,
        )
        assertEquals("p1:2:540:1080", armed)

        // Sem replacingId mas todas as janelas já existem -> null.
        assertNull(
            pendingSaveDraftSignature(
                hours = existing,
                professionalId = "p1",
                replacingId = null,
                dayMask = 1 shl 0, // segunda já existe
                start = 540,
                end = 1080,
                breakStart = null,
                breakEnd = null,
            ),
        )

        // Com replacingId -> null.
        assertNull(
            pendingSaveDraftSignature(
                hours = existing,
                professionalId = "p1",
                replacingId = "w1",
                dayMask = 1 shl 1,
                start = 540,
                end = 1080,
                breakStart = null,
                breakEnd = null,
            ),
        )

        // Falha comum limpa quando a assinatura atual ainda é a esperada.
        var currentSig: String? = armed
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                runWithSavingDraftSignature(
                    expectedSignature = armed,
                    currentSignature = { currentSig },
                    clearSignature = { currentSig = null },
                    mainDispatcher = Dispatchers.Unconfined,
                ) { throw IllegalStateException("erro de banco") }
            }
        }
        assertNull(currentSig)

        // Falha comum não apaga uma assinatura mais nova armada depois.
        currentSig = "p1:3:600:1080"
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                runWithSavingDraftSignature(
                    expectedSignature = armed,
                    currentSignature = { currentSig },
                    clearSignature = { currentSig = null },
                    mainDispatcher = Dispatchers.Unconfined,
                ) { throw IllegalStateException("erro antigo") }
            }
        }
        assertEquals("p1:3:600:1080", currentSig)

        // CancellationException (rotação) preserva a assinatura para o LaunchedEffect limpar quando o banco emitir.
        currentSig = armed
        assertThrows(CancellationException::class.java) {
            runBlocking {
                runWithSavingDraftSignature(
                    expectedSignature = armed,
                    currentSignature = { currentSig },
                    clearSignature = { currentSig = null },
                    mainDispatcher = Dispatchers.Unconfined,
                ) { throw CancellationException("rotacionou") }
            }
        }
        assertEquals(armed, currentSig)
    }

    @Test fun `replacingDraftToken round-trips ids with delimiters and isReplacingDraftSaveComplete requires old row gone and all new windows present`() = runBlocking {
        val specialId = "w1:part|2"
        val token = replacingDraftToken(specialId, "p1:1:480:720|p1:1:780:1020")
        assertEquals(specialId to "p1:1:480:720|p1:1:780:1020", parseReplacingDraftToken(token))

        // Tokens nulos, vazios, id vazio ou truncados são recusados.
        assertNull(parseReplacingDraftToken(null))
        assertNull(parseReplacingDraftToken(""))
        assertNull(parseReplacingDraftToken("0::p1:1:480:1020"))
        assertNull(parseReplacingDraftToken("5:w1:p1"))
        assertNull(parseReplacingDraftToken("2:w1"))
        assertNull(parseReplacingDraftToken("abc:w1:p1:1:480:1020"))

        val oldRow = WorkingHoursEntity("w1", "p1", 1, 540, 1080)
        val sameToken = replacingDraftToken("w1", "p1:1:540:1080")
        // Edição mantendo os mesmos horários: enquanto w1 existir, NÃO considera concluída.
        assertFalse(isReplacingDraftSaveComplete(listOf(oldRow), "p1", sameToken))
        // Quando w1 some e nova linha com mesmos horários entra, considera concluída.
        assertTrue(isReplacingDraftSaveComplete(listOf(WorkingHoursEntity("w2", "p1", 1, 540, 1080)), "p1", sameToken))

        // Edição com intervalo de almoço (2 janelas): precisa das duas janelas E de w1 removida.
        val splitToken = replacingDraftToken("w1", "p1:1:480:720|p1:1:780:1020")
        val firstHalf = WorkingHoursEntity("w2", "p1", 1, 480, 720)
        val secondHalf = WorkingHoursEntity("w3", "p1", 1, 780, 1020)
        assertFalse(isReplacingDraftSaveComplete(listOf(oldRow, firstHalf, secondHalf), "p1", splitToken))
        assertFalse(isReplacingDraftSaveComplete(listOf(firstHalf), "p1", splitToken))
        assertTrue(isReplacingDraftSaveComplete(listOf(firstHalf, secondHalf), "p1", splitToken))

        // Outro profissional com w1 de mesmo id não bloqueia conclusão do profissional selecionado.
        val otherProRow = WorkingHoursEntity("w1", "p2", 1, 540, 1080)
        assertTrue(isReplacingDraftSaveComplete(listOf(otherProRow, firstHalf, secondHalf), "p1", splitToken))

        // Assinatura vazia nunca completa.
        assertFalse(isReplacingDraftSaveComplete(listOf(firstHalf, secondHalf), "p1", replacingDraftToken("w1", "")))

        // Falha não-cancelada limpa token correspondente; erro antigo não apaga token novo; rotação preserva.
        var currentToken: String? = splitToken
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                runWithSavingDraftSignature(
                    expectedSignature = splitToken,
                    currentSignature = { currentToken },
                    clearSignature = { currentToken = null },
                    mainDispatcher = Dispatchers.Unconfined,
                ) { throw IllegalStateException("conflito") }
            }
        }
        assertNull(currentToken)

        val newerToken = replacingDraftToken("w9", "p1:2:600:1080")
        currentToken = newerToken
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                runWithSavingDraftSignature(
                    expectedSignature = splitToken,
                    currentSignature = { currentToken },
                    clearSignature = { currentToken = null },
                    mainDispatcher = Dispatchers.Unconfined,
                ) { throw IllegalStateException("falha antiga") }
            }
        }
        assertEquals(newerToken, currentToken)

        currentToken = splitToken
        assertThrows(CancellationException::class.java) {
            runBlocking {
                runWithSavingDraftSignature(
                    expectedSignature = splitToken,
                    currentSignature = { currentToken },
                    clearSignature = { currentToken = null },
                    mainDispatcher = Dispatchers.Unconfined,
                ) { throw CancellationException("rotacionou") }
            }
        }
        assertEquals(splitToken, currentToken)
    }
}
