package com.barberflow.app.messaging

import com.barberflow.app.conversation.MenuSnapshot
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** numero digitado do menu que ESTA na tela, com o menu reconstruido ainda na fila. */
class MenuRebuildRaceTest : BarberWaitingTestBase() {
    @Test fun `added service - number typed from the menu on screen keeps the service the client saw`() = runBlocking {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        clientSays("r1", "oi", 0)
        clientSays("r2", "1", 1)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        db.dao().saveService(ServiceEntity("acab", "Acabamento", 10, 1000))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "acab")) // Salão: profissional só atende o serviço vinculado
        t = clock + 2 * 60_000L
        proc().process(batch(event("r3", "barba", t - 1), event("r4", "1", t)))
        val session = db.dao().conversation(chat)
        assertEquals("o cliente viu 1 = Barba", "beard", session?.service)
    }

    @Test fun `deactivated service - number typed from the menu on screen is never silently remapped`() = runBlocking {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        clientSays("d1", "oi", 0)
        clientSays("d2", "1", 1)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        val before = sent().size
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500, active = false))
        t = clock + 2 * 60_000L
        proc().process(batch(event("d3", "barba", t - 1), event("d4", "1", t)))
        val session = db.dao().conversation(chat)
        assertNull("o 1 da tela velha nao escolhe nada", session?.service)
        assertEquals("SERVICE", session?.step)
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Corte"))
        assertFalse(sent().last(), sent().last().contains("Barba"))
        clientSays("d5", "1", 3)
        assertEquals("depois de ver a lista nova, o 1 vale", "cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `taken time - burst after invalid input does not remap 1 to the new slot`() = runBlocking {
        clientSays("t1", "oi", 0)
        clientSays("t2", "1", 1)
        clientSays("t3", "1", 2)
        clientSays("t4", "1", 3)
        clientSays("t5", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ 10:00"))

        db.dao().saveClient(ClientEntity("other", "Outro Cliente", ""))
        db.dao().insertAppointment(
            AppointmentEntity("taken-0930", "other", "barber", "cut", clock + 30 * 60_000L, clock + 60 * 60_000L, "CONFIRMED"),
        )
        val before = sent().size
        t = clock + 5 * 60_000L
        proc().process(batch(event("t6", "abc", t - 1), event("t7", "1", t)))

        val session = db.dao().conversation(chat)
        assertEquals("TIME", session?.step)
        assertNull("o 1 da tela velha nao escolhe 10:00", session?.time)
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 10:00"))
        assertFalse(sent().last(), sent().last().contains("09:30"))
        assertEquals("SENT", db.dao().outboxMessage("reply:t6")?.state)
    }

    @Test fun `taken time - 1 stays blocked while reprint is pending and selects first item of new list after sent`() = runBlocking {
        clientSays("s1", "oi", 0)
        clientSays("s2", "1", 1)
        clientSays("s3", "1", 2)
        clientSays("s4", "1", 3)
        clientSays("s5", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ 10:00"))

        db.dao().saveClient(ClientEntity("other", "Outro Cliente", ""))
        db.dao().insertAppointment(
            AppointmentEntity("taken-0930-sent", "other", "barber", "cut", clock + 30 * 60_000L, clock + 60 * 60_000L, "CONFIRMED"),
        )
        val before = sent().size
        var snapshotValid = true
        t = clock + 5 * 60_000L
        val evInvalid = event("s6", "abc", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evInvalid)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:s6")?.state)
        assertEquals(before, sent().size)

        t = clock + 5 * 60_000L + 1_000L
        val evBlocked = event("s7", "1", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evInvalid, evBlocked)),
        )
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull("enquanto a nova lista esta PENDING, 1 nao escolhe 10:00", db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:s6")?.state)
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evInvalid, evBlocked)))
        assertEquals("SENT", db.dao().outboxMessage("reply:s6")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 10:00"))
        assertFalse(sent().last(), sent().last().contains("09:30"))

        clientSays("s8", "1", 6)
        val session = db.dao().conversation(chat)
        assertEquals("REVIEW", session?.step)
        assertEquals("depois de ver a lista nova, o 1 vale", "10:00", session?.time)
        assertTrue(sent().last(), sent().last().contains("*Hora:* 10:00"))
    }

    @Test fun `date without hours - burst after invalid input does not remap 1 to next day until reprint is sent`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        clientSays("dt1", "oi", 0)
        clientSays("dt2", "1", 1)
        clientSays("dt3", "1", 2)
        clientSays("dt4", "1", 3)
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Hoje 16/09"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ Amanhã 17/09"))

        db.dao().saveTimeBlock(TimeBlockEntity("blk-wed", "barber", clock, clock + 9 * 3_600_000L, "Lotado"))
        val before = sent().size
        t = clock + 4 * 60_000L
        proc().process(batch(event("dt5", "abc", t - 1), event("dt6", "1", t)))

        val session = db.dao().conversation(chat)
        assertEquals("DATE", session?.step)
        assertNull("o 1 da tela velha nao escolhe amanha", session?.date)
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Amanhã 17/09"))
        assertFalse(sent().last(), sent().last().contains("16/09"))

        clientSays("dt7", "1", 5)
        val afterSent = db.dao().conversation(chat)
        assertEquals("TIME", afterSent?.step)
        assertEquals("depois de ver a lista nova, o 1 vale", "2026-09-17", afterSent?.date)
    }

    @Test fun `date without hours - fallback from empty day blocks burst 1 until rebuilt date menu is sent`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        clientSays("df1", "oi", 0)
        clientSays("df2", "1", 1)
        clientSays("df3", "1", 2)
        clientSays("df4", "1", 3)
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Hoje 16/09"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ Amanhã 17/09"))

        db.dao().saveTimeBlock(TimeBlockEntity("blk-wed-fallback", "barber", clock, clock + 9 * 3_600_000L, "Lotado"))
        val before = sent().size
        t = clock + 4 * 60_000L
        proc().process(batch(event("df5", "1", t - 1), event("df6", "1", t)))

        val session = db.dao().conversation(chat)
        assertEquals("DATE", session?.step)
        assertNull("fallback para DATE bloqueia o segundo 1 do lote", session?.date)
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Amanhã 17/09"))
        assertFalse(sent().last(), sent().last().contains("16/09"))

        clientSays("df7", "1", 5)
        val afterSent = db.dao().conversation(chat)
        assertEquals("TIME", afterSent?.step)
        assertEquals("depois de ver a lista nova, o 1 vale", "2026-09-17", afterSent?.date)
    }

    @Test fun `regression - advancing DATE to TIME in a burst still works without reprint`() = runBlocking {
        clientSays("b1", "oi", 0)
        clientSays("b2", "1", 1)
        clientSays("b3", "1", 2)
        clientSays("b4", "1", 3)
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Hoje 16/09"))

        val before = sent().size
        t = clock + 4 * 60_000L
        proc().process(batch(event("b5", "1", t - 1), event("b6", "1", t)))

        val session = db.dao().conversation(chat)
        assertEquals("REVIEW", session?.step)
        assertEquals("2026-09-16", session?.date)
        assertEquals("09:30", session?.time)
        assertEquals("so a resposta final sai no lote", before + 1, sent().size)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b5")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:b6")?.state)
        assertTrue(sent().last(), sent().last().contains("*Hora:* 09:30"))
    }

    @Test fun `unchanged time list - burst after invalid input still accepts 1 from the same list`() = runBlocking {
        clientSays("u1", "oi", 0)
        clientSays("u2", "1", 1)
        clientSays("u3", "1", 2)
        clientSays("u4", "1", 3)
        clientSays("u5", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))

        t = clock + 5 * 60_000L
        proc().process(batch(event("u6", "abc", t - 1), event("u7", "1", t)))

        val session = db.dao().conversation(chat)
        assertEquals("lista igual: o 1 vale o que o cliente viu", "REVIEW", session?.step)
        assertEquals("09:30", session?.time)
    }

    @Test fun `taken at confirmation - burst 1 after review never picks the first slot of the new list`() = runBlocking {
        clientSays("c1", "oi", 0)
        clientSays("c2", "1", 1)
        clientSays("c3", "1", 2)
        clientSays("c4", "1", 3)
        clientSays("c5", "1", 4)
        clientSays("c6", "1", 5)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("09:30", db.dao().conversation(chat)?.time)

        db.dao().saveClient(ClientEntity("other", "Outro Cliente", ""))
        db.dao().insertAppointment(
            AppointmentEntity("taken-review", "other", "barber", "cut", clock + 30 * 60_000L, clock + 60 * 60_000L, "CONFIRMED"),
        )
        t = clock + 6 * 60_000L
        proc().process(batch(event("c7", "1", t - 1), event("c8", "1", t)))

        val session = db.dao().conversation(chat)
        assertEquals("TIME", session?.step)
        assertNull("o segundo 1 foi digitado olhando o resumo, nao a lista nova", session?.time)
    }

    @Test fun `services pagination - burst 10 then 1 does not select page 2 item until page 2 is sent`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = false))
        for (i in 1..11) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 2000))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "svc-$code")) // Salão: profissional só atende o serviço vinculado
        }
        clientSays("sp1", "oi", 0)
        clientSays("sp2", "1", 1)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Serviço 01"))
        assertTrue(sent().last(), sent().last().contains("🔟 Ver mais"))
        assertFalse(sent().last(), sent().last().contains("Serviço 10"))

        val before = sent().size
        var snapshotValid = true
        t = clock + 2 * 60_000L
        val evMore = event("sp3", "10", t - 1)
        val evPick = event("sp4", "1", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evMore, evPick)),
        )
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("enquanto a pagina 2 esta PENDING, 1 nao escolhe svc-10", db.dao().conversation(chat)?.service)
        assertEquals("PENDING", db.dao().outboxMessage("reply:sp3")?.state)
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evMore, evPick)))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("o 1 do burst nao selecionou svc-10", db.dao().conversation(chat)?.service)
        assertEquals("SENT", db.dao().outboxMessage("reply:sp3")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Serviço 10"))
        assertTrue(sent().last(), sent().last().contains("3️⃣ Anteriores"))

        clientSays("sp5", "1", 3)
        val afterSent = db.dao().conversation(chat)
        assertEquals("PROFESSIONAL", afterSent?.step)
        assertEquals("depois de SENT, 1 seleciona o primeiro item da pagina 2", "svc-10", afterSent?.service)
    }

    @Test fun `services pagination - burst previous then 1 does not select page 1 item until page 1 is sent`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = false))
        for (i in 1..11) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 2000))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "svc-$code")) // Salão: profissional só atende o serviço vinculado
        }
        clientSays("sb1", "oi", 0)
        clientSays("sb2", "1", 1)
        clientSays("sb3", "10", 2)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Serviço 10"))
        assertTrue(sent().last(), sent().last().contains("3️⃣ Anteriores"))

        val before = sent().size
        t = clock + 3 * 60_000L
        proc().process(batch(event("sb4", "3", t - 1), event("sb5", "1", t)))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("o 1 do burst nao escolhe svc-01 antes de a pagina 1 sair", db.dao().conversation(chat)?.service)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Serviço 01"))
        assertEquals("SENT", db.dao().outboxMessage("reply:sb4")?.state)

        clientSays("sb6", "1", 4)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("svc-01", db.dao().conversation(chat)?.service)
    }

    @Test fun `professionals pagination - burst more or previous then 1 does not select unseen page item until sent`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        for (i in 1..10) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveProfessional(ProfessionalEntity("prof-$code", "Barbeiro $code", active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("prof-$code", "cut")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveWorkingHours(WorkingHoursEntity("wh-$code", "prof-$code", 3, 9 * 60, 18 * 60))
        }
        clientSays("pp1", "oi", 0)
        clientSays("pp2", "1", 1)
        clientSays("pp3", "1", 2)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barbeiro 01"))
        assertTrue(sent().last(), sent().last().contains("🔟 Ver mais"))

        val beforeMore = sent().size
        t = clock + 3 * 60_000L
        proc().process(batch(event("pp4", "10", t - 1), event("pp5", "1", t)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull("o 1 do burst nao escolhe prof-10", db.dao().conversation(chat)?.professional)
        assertEquals(beforeMore + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barbeiro 10"))
        assertTrue(sent().last(), sent().last().contains("3️⃣ Anteriores"))

        val beforePrev = sent().size
        t = clock + 4 * 60_000L
        proc().process(batch(event("pp6", "3", t - 1), event("pp7", "1", t)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull("o 1 do burst nao escolhe prof-01", db.dao().conversation(chat)?.professional)
        assertEquals(beforePrev + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barbeiro 01"))

        clientSays("pp8", "10", 5)
        clientSays("pp9", "1", 6)
        val picked = db.dao().conversation(chat)
        assertEquals("DATE", picked?.step)
        assertEquals("prof-10", picked?.professional)
    }

    @Test fun `appointments pagination and action voltar - burst then 1 does not select unseen page item until sent`() = runBlocking {
        for (i in 1..11) {
            val code = "%02d".format(Locale.ROOT, i)
            val start = clock + i * 60 * 60_000L
            db.dao().insertAppointment(
                AppointmentEntity("bk-$code", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"),
            )
        }
        clientSays("ap1", "oi", 0)
        clientSays("ap2", "2", 1)
        assertTrue(sent().last(), sent().last().contains("10:00"))
        assertTrue(sent().last(), sent().last().contains("🔟 Ver mais"))

        val beforeMore = sent().size
        t = clock + 2 * 60_000L
        proc().process(batch(event("ap3", "10", t - 1), event("ap4", "1", t)))
        val page2Menu = MenuSnapshot.read(db.menus().get(chat))
        assertEquals("APPOINTMENTS", page2Menu?.kind)
        assertEquals(1, page2Menu?.page)
        assertEquals(beforeMore + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("19:00"))
        assertTrue(sent().last(), sent().last().contains("3️⃣ Anteriores"))
        assertFalse(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))

        val beforePrev = sent().size
        t = clock + 3 * 60_000L
        proc().process(batch(event("ap5", "3", t - 1), event("ap6", "1", t)))
        val page1Menu = MenuSnapshot.read(db.menus().get(chat))
        assertEquals("APPOINTMENTS", page1Menu?.kind)
        assertEquals(0, page1Menu?.page)
        assertEquals(beforePrev + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("10:00"))
        assertFalse(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))

        clientSays("ap7", "10", 4)
        clientSays("ap8", "1", 5)
        val actionMenu = MenuSnapshot.read(db.menus().get(chat))
        assertEquals("ACTION", actionMenu?.kind)
        assertEquals("bk-10", actionMenu?.target?.id)

        val beforeBack = sent().size
        t = clock + 6 * 60_000L
        proc().process(batch(event("ap9", "voltar", t - 1), event("ap10", "1", t)))
        val backMenu = MenuSnapshot.read(db.menus().get(chat))
        assertEquals("APPOINTMENTS", backMenu?.kind)
        assertEquals(0, backMenu?.page)
        assertEquals(beforeBack + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("10:00"))
        assertFalse("o 1 do burst apos voltar nao abre ACTION", sent().last().contains("1️⃣ *Reagendar*"))

        clientSays("ap11", "1", 7)
        val pickedAfterBack = MenuSnapshot.read(db.menus().get(chat))
        assertEquals("ACTION", pickedAfterBack?.kind)
        assertEquals("bk-01", pickedAfterBack?.target?.id)
    }

    @Test fun `burst 1 after unsent cancel review never cancels the booking`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("bk-cancel-race", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"),
        )
        clientSays("cr1", "oi", 0)
        clientSays("cr2", "2", 1)
        clientSays("cr3", "1", 2)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))

        val before = sent().size
        var snapshotValid = true
        t = clock + 3 * 60_000L
        val evCancel = event("cr4", "2", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evCancel)),
        )
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cr4")?.state)
        assertEquals(before, sent().size)

        t = clock + 3 * 60_000L + 500L
        val evConfirm = event("cr5", "1", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evCancel, evConfirm)),
        )
        assertEquals("CONFIRMED", db.dao().appointment("bk-cancel-race")?.status)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cr4")?.state)
        assertNull(db.dao().outboxMessage("reply:cr5"))
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evCancel, evConfirm)))
        assertEquals("CONFIRMED", db.dao().appointment("bk-cancel-race")?.status)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:cr4")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Cancelar *"))

        clientSays("cr6", "1", 4)
        assertEquals("CANCELLED", db.dao().appointment("bk-cancel-race")?.status)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
    }

    @Test fun `burst 2 then 1 on time list never books before review is sent`() = runBlocking {
        clientSays("tr1", "oi", 0)
        clientSays("tr2", "1", 1)
        clientSays("tr3", "1", 2)
        clientSays("tr4", "1", 3)
        clientSays("tr5", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ 10:00"))

        val before = sent().size
        var snapshotValid = true
        t = clock + 5 * 60_000L
        val evPick = event("tr6", "2", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evPick)),
        )
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:tr6")?.state)
        assertEquals(before, sent().size)

        t = clock + 5 * 60_000L + 500L
        val evConfirm = event("tr7", "1", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evPick, evConfirm)),
        )
        assertTrue("nenhum agendamento criado antes do resumo sair", db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:tr6")?.state)
        assertNull(db.dao().outboxMessage("reply:tr7"))
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evPick, evConfirm)))
        assertTrue("ainda nenhum agendamento criado", db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("SENT", db.dao().outboxMessage("reply:tr6")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("*Hora:* 10:00"))

        clientSays("tr8", "1", 6)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
    }

    @Test fun `burst after booking-limit refusal keeps the refusal`() = runBlocking {
        db.dao().saveClient(ClientEntity("client", "João Silva", "", source = "whatsapp", nameConfirmed = true))
        val start1 = clock + 60 * 60_000L
        val start2 = clock + 120 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("lim-1", "client", "barber", "cut", start1, start1 + 30 * 60_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("lim-2", "client", "barber", "cut", start2, start2 + 30 * 60_000L, "CONFIRMED"))

        clientSays("bl1", "oi", 0)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)

        val before = sent().size
        var snapshotValid = true
        t = clock + 60_000L
        val evOne = event("bl2", "1", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evOne)),
        )
        assertEquals("START", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:bl2")?.state)
        assertEquals(before, sent().size)

        t = clock + 60_000L + 500L
        val evExtra = event("bl3", "quero marcar", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evOne, evExtra)),
        )
        assertEquals("START", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:bl2")?.state)
        assertNull(db.dao().outboxMessage("reply:bl3"))
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evOne, evExtra)))
        assertEquals("SENT", db.dao().outboxMessage("reply:bl2")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Você já tem 2 horários"))
        assertFalse(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        clientSays("bl4", "oi", 2)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `burst 2 after correct never picks from the reopened time list`() = runBlocking {
        clientSays("cc1", "oi", 0)
        clientSays("cc2", "1", 1)
        clientSays("cc3", "1", 2)
        clientSays("cc4", "1", 3)
        clientSays("cc5", "1", 4)
        clientSays("cc6", "1", 5)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("09:30", db.dao().conversation(chat)?.time)

        val before = sent().size
        var snapshotValid = true
        t = clock + 6 * 60_000L
        val evCorrect = event("cc7", "2", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evCorrect)),
        )
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cc7")?.state)
        assertEquals(before, sent().size)

        t = clock + 6 * 60_000L + 500L
        val evPick = event("cc8", "2", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evCorrect, evPick)),
        )
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull("segundo 2 em rajada nao pode escolher da lista reaberta nao vista", db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cc7")?.state)
        assertNull(db.dao().outboxMessage("reply:cc8"))
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evCorrect, evPick)))
        val session = db.dao().conversation(chat)
        assertEquals("TIME", session?.step)
        assertNull("apos envio da lista reaberta, time segue nulo", session?.time)
        assertEquals("SENT", db.dao().outboxMessage("reply:cc7")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ 10:00"))

        clientSays("cc9", "2", 7)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
    }

    @Test fun `failed review summary is sent again and the next 1 never books`() = runBlocking {
        clientSays("fr1", "oi", 0)
        clientSays("fr2", "1", 1)
        clientSays("fr3", "1", 2)
        clientSays("fr4", "1", 3)
        clientSays("fr5", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ 10:00"))

        val before = sent().size
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fr6", "2", t))) is SendResult.Failed)
        assertTrue("nenhum agendamento criado antes do resumo sair", db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("FAILED", db.dao().outboxMessage("reply:fr6")?.state)
        assertEquals(before, sent().size)

        clientSays("fr7", "1", 6)
        assertTrue("1 depois de resumo FAILED nao grava na agenda", db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:fr7")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("*Hora:* 10:00"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar*"))

        clientSays("fr8", "1", 7)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        val booked = db.dao().appointments().first().single()
        assertEquals("CONFIRMED", booked.status)
        assertEquals(clock + 60 * 60_000L, booked.startsAtEpochMs)
    }

    @Test fun `failed cancel review is sent again and 1 never cancels`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("bk-cancel-fail", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"),
        )
        clientSays("fc1", "oi", 0)
        clientSays("fc2", "2", 1)
        clientSays("fc3", "1", 2)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))

        val before = sent().size
        t = clock + 3 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fc4", "2", t))) is SendResult.Failed)
        assertEquals("CONFIRMED", db.dao().appointment("bk-cancel-fail")?.status)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("FAILED", db.dao().outboxMessage("reply:fc4")?.state)
        assertEquals(before, sent().size)

        clientSays("fc5", "1", 4)
        assertEquals("CONFIRMED", db.dao().appointment("bk-cancel-fail")?.status)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:fc5")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Cancelar *"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar cancelamento*"))

        clientSays("fc6", "1", 5)
        assertEquals("CANCELLED", db.dao().appointment("bk-cancel-fail")?.status)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
    }
}
