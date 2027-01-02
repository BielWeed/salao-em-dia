package com.barberflow.app.messaging

import android.content.Context
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.conversation.MenuSnapshot
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.conversation.menuOptionNumber
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** numero digitado do menu que ESTA na tela, com o menu reconstruido ainda na fila. */
class MenuRebuildRaceTest : BarberWaitingTestBase() {
    @Test fun `added service - number typed from the menu on screen keeps the service the client saw`() = runBlocking {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))
        clientSays("r1", "oi", 0)
        clientSays("r2", "1", 1)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        db.dao().saveService(ServiceEntity("acab", "Acabamento", 10, 1000))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "acab")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "acab"))
        t = clock + 2 * 60_000L
        proc().process(batch(event("r3", "barba", t - 1), event("r4", "1", t)))
        val session = db.dao().conversation(chat)
        assertEquals("o cliente viu 1 = Barba", "beard", session?.service)
        assertEquals("o 1 da lista de servicos nao escolhe profissional", "PROFESSIONAL", session?.step)
        assertNull(session?.professional)
    }

    @Test fun `deactivated service - number typed from the menu on screen is never silently remapped`() = runBlocking {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))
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
        proc().process(batch(event("b5", "1", t - 1), event("b6", "2", t)))

        val session = db.dao().conversation(chat)
        assertEquals("REVIEW", session?.step)
        assertEquals("2026-09-16", session?.date)
        assertEquals("10:00", session?.time)
        assertEquals("so a resposta final sai no lote", before + 1, sent().size)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b5")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:b6")?.state)
        assertTrue(sent().last(), sent().last().contains("*Hora:* 10:00"))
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
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-$code"))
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
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-$code"))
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
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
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
        assertTrue(sent().last(), sent().last().contains("9️⃣ Ver mais"))

        val beforeMore = sent().size
        t = clock + 3 * 60_000L
        proc().process(batch(event("pp4", "9", t - 1), event("pp5", "1", t)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull("o 1 do burst nao escolhe prof-09", db.dao().conversation(chat)?.professional)
        assertEquals(beforeMore + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barbeiro 09"))
        assertTrue(sent().last(), sent().last().contains("4️⃣ Anteriores"))

        val beforePrev = sent().size
        t = clock + 4 * 60_000L
        proc().process(batch(event("pp6", "4", t - 1), event("pp7", "1", t)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull("o 1 do burst nao escolhe prof-01", db.dao().conversation(chat)?.professional)
        assertEquals(beforePrev + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barbeiro 01"))

        clientSays("pp8", "9", 5)
        clientSays("pp9", "1", 6)
        val picked = db.dao().conversation(chat)
        assertEquals("DATE", picked?.step)
        assertEquals("prof-09", picked?.professional)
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
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("reply:bl2", MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)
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
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:bl2")?.state)
        assertNull(db.dao().outboxMessage("reply:bl3"))
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evOne, evExtra)))
        assertEquals("SENT", db.dao().outboxMessage("reply:bl2")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Você já tem 2 horários"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertTrue(sent().last(), sent().last().contains("3️⃣ *Falar com atendente*"))
        assertTrue(sent().last(), sent().last().contains("0️⃣ Menu principal"))
        assertFalse(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        clientSays("bl4", "2", 2)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Corte com João"))

        clientSays("bl5", "0", 3)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        clientSays("bl6", "1", 4)
        assertTrue(sent().last(), sent().last().contains("Você já tem 2 horários"))
        clientSays("bl7", "menu", 5)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        clientSays("bl8", "1", 6)
        assertTrue(sent().last(), sent().last().contains("Você já tem 2 horários"))
        clientSays("bl9", "3", 7)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `burst 2 or 3 after booking-limit refusal is ignored until refusal reaches client`() = runBlocking {
        db.dao().saveClient(ClientEntity("client", "João Silva", "", source = "whatsapp", nameConfirmed = true))
        val start1 = clock + 60 * 60_000L
        val start2 = clock + 120 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("lim-b1", "client", "barber", "cut", start1, start1 + 30 * 60_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("lim-b2", "client", "barber", "cut", start2, start2 + 30 * 60_000L, "CONFIRMED"))

        clientSays("blb1", "oi", 0)
        val before = sent().size
        var snapshotValid = true
        t = clock + 60_000L
        val evOne = event("blb2", "1", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evOne)),
        )
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("reply:blb2", MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)
        assertEquals("PENDING", db.dao().outboxMessage("reply:blb2")?.state)

        // Com reply:blb2 ainda PENDING, rajada "2" e "3" não abrem agendamentos nem chamam atendente.
        val evTwo = event("blb3", "2", t + 300L)
        t += 600L
        val evThree = event("blb4", "3", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evOne, evTwo, evThree)),
        )
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("PENDING", db.dao().outboxMessage("reply:blb2")?.state)
        assertNull(db.dao().outboxMessage("reply:blb3"))
        assertNull(db.dao().outboxMessage("reply:blb4"))
        assertEquals(before, sent().size)

        assertEquals(SendResult.Sent, proc().process(batch(evOne, evTwo, evThree)))
        assertEquals("SENT", db.dao().outboxMessage("reply:blb2")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Você já tem 2 horários"))
        assertFalse(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        // Depois que o menu reconstruído chegou ao cliente, "2" funciona direto.
        clientSays("blb5", "2", 2)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Corte com João"))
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

    private suspend fun linkedChat(chatId: String, clientId: String, name: String) {
        db.dao().saveClient(ClientEntity(clientId, name, ""))
        bindings.observe(chatId, name, clock)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0))
    }

    @Test fun `failed services menu from main - next 2 shows services instead of picking second service and repeated failure does not loop`() = runBlocking {
        db.dao().saveService(ServiceEntity("shave", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "shave")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "shave"))
        clientSays("fm1", "oi", 0)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)

        val before = sent().size
        t = clock + 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fm2", "1", t))) is SendResult.Failed)
        val failedMenu = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("SERVICES", failedMenu.kind)
        assertEquals("reply:fm2", failedMenu.outboxId)
        assertEquals("FAILED", db.dao().outboxMessage("reply:fm2")?.state)
        assertEquals(before, sent().size)

        // Segunda falha seguida tambem nao escolhe o 2o servico, nao conta como invalida e nao cria laco.
        t = clock + 2 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fm3", "2", t))) is SendResult.Failed)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("2 apos falha nao pode escolher o 2o servico", db.dao().conversation(chat)?.service)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("FAILED", db.dao().outboxMessage("reply:fm3")?.state)
        assertEquals("reply:fm3", MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)
        assertEquals("reply:fm3", MenuSnapshot.read(db.menus().get(chat))?.outboxId)
        assertEquals(before, sent().size)

        // Proxima mensagem com envio normal reexibe a lista atualizada sem contar invalida.
        clientSays("fm4", "2", 3)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("ainda nao escolhe antes de o cliente ver a lista", db.dao().conversation(chat)?.service)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:fm4")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ Corte"))

        // Depois que a lista saiu, o 2 escolhe o 2o servico normalmente.
        clientSays("fm5", "2", 4)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `failed action menu from appointments - next 2 shows chosen booking with reschedule or cancel and cancels nothing`() = runBlocking {
        val start1 = clock + 60 * 60_000L
        val start2 = clock + 120 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-fa1", "client", "barber", "cut", start1, start1 + 30 * 60_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("bk-fa2", "client", "barber", "cut", start2, start2 + 30 * 60_000L, "CONFIRMED"))

        clientSays("fa1", "oi", 0)
        clientSays("fa2", "2", 1)
        assertTrue(sent().last(), sent().last().contains("10:00"))
        assertTrue(sent().last(), sent().last().contains("11:00"))

        val before = sent().size
        t = clock + 2 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fa3", "1", t))) is SendResult.Failed)
        val failedAction = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("ACTION", failedAction.kind)
        assertEquals("bk-fa1", failedAction.target?.id)
        assertEquals("reply:fa3", failedAction.outboxId)
        assertEquals("FAILED", db.dao().outboxMessage("reply:fa3")?.state)
        assertEquals(before, sent().size)

        // Com ACTION nao entregue, "2" nao pode abrir o cancelamento do 1o agendamento.
        clientSays("fa4", "2", 3)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.targetAppointmentId)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("bk-fa1", MenuSnapshot.read(db.menus().get(chat))?.target?.id)
        assertEquals("CONFIRMED", db.dao().appointment("bk-fa1")?.status)
        assertEquals("CONFIRMED", db.dao().appointment("bk-fa2")?.status)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:fa4")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("10:00"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))
        assertFalse(sent().last(), sent().last().contains("Confirmar cancelamento"))

        // Depois que ACTION saiu, "2" abre normalmente a revisao de cancelamento.
        clientSays("fa5", "2", 4)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("bk-fa1", db.dao().conversation(chat)?.targetAppointmentId)
        assertEquals("CONFIRMED", db.dao().appointment("bk-fa1")?.status)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar cancelamento*"))
    }

    @Test fun `burst 1 1 1 with pending replies keeps advancing and legacy menu without outboxId still accepts number`() = runBlocking {
        // Parte A: rajada "1", "1", "1" com respostas ainda PENDING no coordenador operacional.
        clientSays("bu0", "oi", 0)
        val coord = PersistentConversationCoordinator(db, operational = true, pauseGate = { false })
        t = clock + 60_000L
        val r1 = coord.process("bu1", chat, "client", "1", t, preservePendingPrompt = true)
        assertEquals(Step.SERVICE, r1.session.step)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("PENDING", db.dao().outboxMessage("reply:bu1")?.state)

        val r2 = coord.process("bu2", chat, "client", "1", t + 1, preservePendingPrompt = true)
        assertEquals(Step.PROFESSIONAL, r2.session.step)
        assertEquals("cut", r2.session.service)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:bu1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:bu2")?.state)

        val r3 = coord.process("bu3", chat, "client", "1", t + 2, preservePendingPrompt = true)
        assertEquals(Step.DATE, r3.session.step)
        assertEquals("barber", r3.session.professional)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:bu2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:bu3")?.state)

        // Parte B: rajada no mesmo lote pelo processador (mensagens distintas) avanca todos os menus pendentes.
        db.dao().saveService(ServiceEntity("shave", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "shave")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "shave"))
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-b", "Rafael Souza")
        clientSays("bub0", "oi", 2, chatId = chatB)
        t = clock + 3 * 60_000L
        assertEquals(
            SendResult.Sent,
            proc().process(batch(event("bub1", "1", t - 2), event("bub2", "2", t - 1), event("bub3", "1", t), chatId = chatB)),
        )
        val sessionB = db.dao().conversation(chatB)
        assertEquals("DATE", sessionB?.step)
        assertEquals("cut", sessionB?.service)
        assertEquals("barber", sessionB?.professional)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:bub1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:bub2")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:bub3")?.state)

        // Parte C: menu gravado por versao anterior (sem outboxId no JSON) continua aceitando numero.
        val chatC = "wa:" + "c".repeat(64)
        linkedChat(chatC, "client-c", "Lucas Rocha")
        clientSays("buc0", "oi", 4, chatId = chatC)
        clientSays("buc1", "1", 5, chatId = chatC)
        val storedMenu = requireNotNull(db.menus().get(chatC))
        val legacyJson = JSONObject(storedMenu.itemsJson).apply {
            remove("outboxId")
            remove("rebuiltOutboxId")
        }.toString()
        db.menus().save(ConversationMenuEntity(chatC, storedMenu.kind, legacyJson, storedMenu.createdAt))
        assertNull(MenuSnapshot.read(db.menus().get(chatC))?.outboxId)

        clientSays("buc2", "1", 6, chatId = chatC)
        assertEquals("PROFESSIONAL", db.dao().conversation(chatC)?.step)
        assertEquals("shave", db.dao().conversation(chatC)?.service)
    }

    @Test fun `pending services menu from previous batch does not let 2 pick second service and shows services instead`() = runBlocking {
        db.dao().saveService(ServiceEntity("shave", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "shave")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "shave"))
        clientSays("ps0", "oi", 0)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)

        // Caso A: notificacao some durante o pacing -> lista de servicos fica PENDING no lote 1.
        val beforeA = sent().size
        var snapshotValid = true
        t = clock + 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("ps1", "1", t))),
        )
        val pendingMenu = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("SERVICES", pendingMenu.kind)
        assertEquals("reply:ps1", pendingMenu.outboxId)
        assertNull(pendingMenu.rebuiltOutboxId)
        assertEquals("PENDING", db.dao().outboxMessage("reply:ps1")?.state)
        assertEquals(beforeA, sent().size)

        // Nova notificacao com "2": nao pode escolher o 2o servico (Corte); mostra a lista de servicos.
        clientSays("ps2", "2", 2)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("2 em nova notificacao nao pode escolher o 2o servico", db.dao().conversation(chat)?.service)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ps1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:ps2")?.state)
        assertEquals(beforeA + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ Corte"))

        // Depois que a lista saiu, "2" escolhe normalmente o 2o servico.
        clientSays("ps3", "2", 3)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("cut", db.dao().conversation(chat)?.service)

        // Caso B: envio deu Unavailable -> linha fica PENDING (attempts = 1); "2" em novo lote reenvia servicos.
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-ps-b", "Bruno Dias")
        clientSays("psb0", "oi", 4, chatId = chatB)
        val beforeB = sent().size
        val unavailable = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação sumiu")
        }
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = unavailable).process(batch(event("psb1", "1", t), chatId = chatB)) is SendResult.Unavailable)
        assertEquals("PENDING", db.dao().outboxMessage("reply:psb1")?.state)
        assertEquals(1, db.dao().outboxMessage("reply:psb1")?.attempts)

        clientSays("psb2", "2", 6, chatId = chatB)
        assertEquals("SERVICE", db.dao().conversation(chatB)?.step)
        assertNull("2 apos Unavailable nao escolhe o 2o servico", db.dao().conversation(chatB)?.service)
        assertEquals(0, bindings.get(chatB)?.invalidStreak)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:psb1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:psb2")?.state)
        assertEquals(beforeB + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ Corte"))

        clientSays("psb3", "2", 7, chatId = chatB)
        assertEquals("PROFESSIONAL", db.dao().conversation(chatB)?.step)
        assertEquals("cut", db.dao().conversation(chatB)?.service)

        // Caso C: rajada "2" e "1" num novo lote apos SERVICES PENDING tambem nao escolhe nada antes da lista sair.
        val chatC = "wa:" + "c".repeat(64)
        linkedChat(chatC, "client-ps-c", "Fábio Neri")
        clientSays("psc0", "oi", 8, chatId = chatC)
        val beforeC = sent().size
        var snapshotValidC = true
        t = clock + 9 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValidC = false },
                snapshotCurrent = { snapshotValidC },
            ).process(batch(event("psc1", "1", t), chatId = chatC)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:psc1")?.state)

        t = clock + 10 * 60_000L
        assertEquals(
            SendResult.Sent,
            proc().process(batch(event("psc2", "2", t - 1), event("psc3", "1", t), chatId = chatC)),
        )
        assertEquals("SERVICE", db.dao().conversation(chatC)?.step)
        assertNull("rajada no novo lote nao seleciona servico antes da lista sair", db.dao().conversation(chatC)?.service)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:psc1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:psc2")?.state)
        assertNull(db.dao().outboxMessage("reply:psc3"))
        assertEquals(beforeC + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
    }

    @Test fun `pending action menu from previous batch resends action instead of opening cancel on 2`() = runBlocking {
        val start1 = clock + 60 * 60_000L
        val start2 = clock + 120 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-pa1", "client", "barber", "cut", start1, start1 + 30 * 60_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("bk-pa2", "client", "barber", "cut", start2, start2 + 30 * 60_000L, "CONFIRMED"))

        clientSays("pa1", "oi", 0)
        clientSays("pa2", "2", 1)

        val before = sent().size
        var snapshotValid = true
        t = clock + 2 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("pa3", "1", t))),
        )
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("PENDING", db.dao().outboxMessage("reply:pa3")?.state)
        assertEquals(before, sent().size)

        // Nova notificacao com "2": nao abre revisao de cancelamento; reenvia opcoes do agendamento escolhido.
        clientSays("pa4", "2", 3)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.targetAppointmentId)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("bk-pa1", MenuSnapshot.read(db.menus().get(chat))?.target?.id)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:pa3")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:pa4")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))
        assertFalse(sent().last(), sent().last().contains("Confirmar cancelamento"))

        clientSays("pa5", "2", 4)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("bk-pa1", db.dao().conversation(chat)?.targetAppointmentId)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar cancelamento*"))
    }

    @Test fun `failed professionals date and time menus resend updated screen on number while zero still returns to main`() = runBlocking {
        clientSays("fp0", "oi", 0)
        clientSays("fp1", "1", 1)

        // PROFESSIONALS com envio falho -> numero reenvia PROFESSIONALS sem escolher profissional.
        t = clock + 2 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fp2", "1", t))) is SendResult.Failed)
        assertEquals("PROFESSIONALS", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("reply:fp2", MenuSnapshot.read(db.menus().get(chat))?.outboxId)
        clientSays("fp3", "1", 3)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.professional)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("1️⃣ João"))

        // DATE com envio falho -> numero reenvia DATE sem escolher dia.
        t = clock + 4 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fp4", "1", t))) is SendResult.Failed)
        assertEquals("DATE", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("reply:fp4", MenuSnapshot.read(db.menus().get(chat))?.outboxId)
        clientSays("fp5", "1", 5)
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.date)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Hoje 16/09"))

        // TIME com linha de outbox inexistente -> numero reenvia TIME sem avancar para REVIEW.
        clientSays("fp6", "1", 6)
        assertEquals("TIME", MenuSnapshot.read(db.menus().get(chat))?.kind)
        val timeOutboxId = requireNotNull(MenuSnapshot.read(db.menus().get(chat))?.outboxId)
        db.openHelper.writableDatabase.execSQL("DELETE FROM outbox WHERE id = ?", arrayOf<Any>(timeOutboxId))
        clientSays("fp7", "1", 7)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.time)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))

        // Comando "0" continua voltando ao menu principal mesmo com o menu atual nao entregue.
        val timeOutboxId2 = requireNotNull(MenuSnapshot.read(db.menus().get(chat))?.outboxId)
        db.openHelper.writableDatabase.execSQL("DELETE FROM outbox WHERE id = ?", arrayOf<Any>(timeOutboxId2))
        clientSays("fp8", "0", 8)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `failed booking review - 2 and free text resend full summary without discarding choice or counting invalid`() = runBlocking {
        clientSays("rb0", "oi", 0)
        clientSays("rb1", "1", 1)
        clientSays("rb2", "1", 2)
        clientSays("rb3", "1", 3)
        clientSays("rb4", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)

        val before = sent().size
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rb5", "2", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("FAILED", db.dao().outboxMessage("reply:rb5")?.state)
        assertEquals(before, sent().size)

        // Texto livre com resumo nao entregue (e novo envio falho) monta o resumo completo sem contar invalida.
        t = clock + 6 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rb6", "ok", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        val failedRetryBody = requireNotNull(db.dao().outboxMessage("reply:rb6")?.body)
        assertTrue(failedRetryBody, failedRetryBody.contains("*Serviço:* Corte"))
        assertTrue(failedRetryBody, failedRetryBody.contains("*Hora:* 10:00"))
        assertTrue(failedRetryBody, failedRetryBody.contains("1️⃣ *Confirmar*"))

        // "2" com resumo nao entregue nao descarta a escolha; mostra o resumo completo de novo sem contar invalida.
        clientSays("rb7", "2", 7)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("*Serviço:* Corte"))
        assertTrue(sent().last(), sent().last().contains("*Profissional:* João"))
        assertTrue(sent().last(), sent().last().contains("*Hora:* 10:00"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Corrigir*"))

        // Depois que o resumo saiu, "1" confirma normalmente.
        clientSays("rb8", "1", 8)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
    }

    @Test fun `failed cancel review - 2 and free text resend cancel summary without giving up or counting invalid`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-rc", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
        clientSays("rc0", "oi", 0)
        clientSays("rc1", "2", 1)
        clientSays("rc2", "1", 2)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)

        val before = sent().size
        t = clock + 3 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rc3", "2", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CANCEL", db.dao().conversation(chat)?.mode)
        assertEquals("FAILED", db.dao().outboxMessage("reply:rc3")?.state)
        assertEquals(before, sent().size)

        // Texto livre com resumo de cancelamento falho reenvia o resumo completo sem contar invalida.
        t = clock + 4 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rc4", "sim", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CANCEL", db.dao().conversation(chat)?.mode)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(requireNotNull(db.dao().outboxMessage("reply:rc4")?.body).contains("Cancelar *"))

        // "2" com resumo nao entregue nao desiste do cancelamento nem volta ao menu principal.
        clientSays("rc5", "2", 5)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CANCEL", db.dao().conversation(chat)?.mode)
        assertEquals("CONFIRMED", db.dao().appointment("bk-rc")?.status)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Cancelar *"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar cancelamento*"))
        assertFalse(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        // Depois que o resumo saiu, "2" volta ao menu principal sem cancelar.
        clientSays("rc6", "2", 6)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("CONFIRMED", db.dao().appointment("bk-rc")?.status)
    }

    @Test fun `failed booking review revalidates occupied or past slot before resending`() = runBlocking {
        // Caso A: horario ficou ocupado antes do reenvio -> volta para TIME com aviso de ocupado.
        clientSays("rs0", "oi", 0)
        clientSays("rs1", "1", 1)
        clientSays("rs2", "1", 2)
        clientSays("rs3", "1", 3)
        clientSays("rs4", "1", 4)
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rs5", "2", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)

        db.dao().saveClient(ClientEntity("other-rs", "Outro", ""))
        db.dao().insertAppointment(
            AppointmentEntity("taken-1000-rs", "other-rs", "barber", "cut", clock + 60 * 60_000L, clock + 90 * 60_000L, "CONFIRMED"),
        )
        clientSays("rs6", "ok", 6)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.time)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("acabou de ser ocupado"))
        assertFalse(sent().last(), sent().last().contains("10:00"))
        assertNotNull(MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)

        // Caso B: horario escolhido ja passou antes do reenvio -> volta para TIME com aviso de horario passado.
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-rs-b", "Diego Alves")
        clientSays("rsp0", "oi", 10, chatId = chatB)
        clientSays("rsp1", "1", 11, chatId = chatB)
        clientSays("rsp2", "1", 12, chatId = chatB)
        clientSays("rsp3", "1", 13, chatId = chatB)
        clientSays("rsp4", "1", 14, chatId = chatB)
        t = clock + 15 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rsp5", "1", t), chatId = chatB)) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chatB)?.step)
        assertEquals("09:30", db.dao().conversation(chatB)?.time)

        // 09:35 (20 min depois, dentro do timeout de 30 min): 09:30 ja passou.
        clientSays("rsp6", "2", 35, chatId = chatB)
        assertEquals("TIME", db.dao().conversation(chatB)?.step)
        assertNull(db.dao().conversation(chatB)?.time)
        assertEquals(0, bindings.get(chatB)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("já passou"))
        assertFalse(sent().last(), sent().last().contains("09:30"))
    }

    @Test fun `failed booking review revalidates changed service and deactivated professional before resending`() = runBlocking {
        // Caso A: servico mudou de preco antes do reenvio -> volta para lista atualizada de servicos.
        clientSays("rv0", "oi", 0)
        clientSays("rv1", "1", 1)
        clientSays("rv2", "1", 2)
        clientSays("rv3", "1", 3)
        clientSays("rv4", "1", 4)
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rv5", "1", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500))
        clientSays("rv6", "ok", 6)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("Esse serviço mudou ou não está disponível"))
        assertTrue(sent().last(), sent().last().contains("R$ 35"))

        // Caso B: profissional foi desativado antes do reenvio -> volta para escolha de profissional.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2-rv", "barber2", 3, 9 * 60, 18 * 60))
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-rv-b", "Tiago Mendes")
        clientSays("rvp0", "oi", 7, chatId = chatB)
        clientSays("rvp1", "1", 8, chatId = chatB)
        clientSays("rvp2", "1", 9, chatId = chatB)
        clientSays("rvp3", "1", 10, chatId = chatB)
        clientSays("rvp4", "1", 11, chatId = chatB)
        t = clock + 12 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rvp5", "1", t), chatId = chatB)) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chatB)?.step)
        assertEquals("barber", db.dao().conversation(chatB)?.professional)

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        clientSays("rvp6", "2", 13, chatId = chatB)
        assertEquals("PROFESSIONAL", db.dao().conversation(chatB)?.step)
        assertEquals("PROFESSIONALS", MenuSnapshot.read(db.menus().get(chatB))?.kind)
        assertEquals(0, bindings.get(chatB)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("Esse profissional não está mais disponível"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ Pedro"))
    }

    @Test fun `failed reschedule review validates target and slot and resends when still valid`() = runBlocking {
        // Caso A: tudo valido -> "2" reenvia resumo de remarcacao sem descartar escolha, e "1" conclui.
        val start1 = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-rr1", "client", "barber", "cut", start1, start1 + 30 * 60_000L, "CONFIRMED"))
        clientSays("rr0", "oi", 0)
        clientSays("rr1", "2", 1)
        clientSays("rr2", "1", 2)
        clientSays("rr3", "1", 3)
        clientSays("rr4", "1", 4)
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rr5", "1", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chat)?.mode)
        assertEquals("09:30", db.dao().conversation(chat)?.time)

        clientSays("rr6", "2", 6)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chat)?.mode)
        assertEquals("09:30", db.dao().conversation(chat)?.time)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals(start1, db.dao().appointment("bk-rr1")?.startsAtEpochMs)
        assertTrue(sent().last(), sent().last().contains("*Novo horário:*"))
        assertTrue(sent().last(), sent().last().contains("*Hora:* 09:30"))

        clientSays("rr7", "1", 7)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(clock + 30 * 60_000L, db.dao().appointment("bk-rr1")?.startsAtEpochMs)

        // Caso B: alvo do reagendamento cancelado pelo dono -> avisa agendamento indisponivel.
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-rr-b", "Bruno Costa")
        val start2 = clock + 3 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-rr2", "client-rr-b", "barber", "cut", start2, start2 + 30 * 60_000L, "CONFIRMED"))
        clientSays("rrb0", "oi", 8, chatId = chatB)
        clientSays("rrb1", "2", 9, chatId = chatB)
        clientSays("rrb2", "1", 10, chatId = chatB)
        clientSays("rrb3", "1", 11, chatId = chatB)
        clientSays("rrb4", "1", 12, chatId = chatB)
        t = clock + 13 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rrb5", "1", t), chatId = chatB)) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chatB)?.step)

        assertTrue(BookingStore(db).cancel("bk-rr2"))
        clientSays("rrb6", "ok", 14, chatId = chatB)
        assertEquals("START", db.dao().conversation(chatB)?.step)
        assertEquals(0, bindings.get(chatB)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("Esse agendamento mudou ou não está disponível."))

        // Caso C: novo horario escolhido ficou ocupado -> volta para TIME mantendo RESCHEDULE.
        val chatC = "wa:" + "c".repeat(64)
        linkedChat(chatC, "client-rr-c", "Andre Silva")
        val start3 = clock + 4 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-rr3", "client-rr-c", "barber", "cut", start3, start3 + 30 * 60_000L, "CONFIRMED"))
        clientSays("rrc0", "oi", 15, chatId = chatC)
        clientSays("rrc1", "2", 16, chatId = chatC)
        clientSays("rrc2", "1", 17, chatId = chatC)
        clientSays("rrc3", "1", 18, chatId = chatC)
        clientSays("rrc4", "1", 19, chatId = chatC)
        t = clock + 20 * 60_000L
        // 09:30 esta ocupado por bk-rr1, entao 1 = 10:00.
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("rrc5", "1", t), chatId = chatC)) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chatC)?.step)
        assertEquals("10:00", db.dao().conversation(chatC)?.time)

        db.dao().saveClient(ClientEntity("other-rr", "Outro", ""))
        db.dao().insertAppointment(
            AppointmentEntity("taken-1000-rr", "other-rr", "barber", "cut", clock + 60 * 60_000L, clock + 90 * 60_000L, "CONFIRMED"),
        )
        clientSays("rrc6", "ok", 21, chatId = chatC)
        assertEquals("TIME", db.dao().conversation(chatC)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chatC)?.mode)
        assertNull(db.dao().conversation(chatC)?.time)
        assertEquals(0, bindings.get(chatC)?.invalidStreak)
        assertTrue(sent().last(), sent().last().contains("acabou de ser ocupado"))
        assertFalse(sent().last(), sent().last().contains("10:00"))
    }

    @Test fun `pending review in burst swallows 2 and free text keeping pending summary`() = runBlocking {
        clientSays("pr0", "oi", 0)
        clientSays("pr1", "1", 1)
        clientSays("pr2", "1", 2)
        clientSays("pr3", "1", 3)
        clientSays("pr4", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)

        val before = sent().size
        var snapshotValid = true
        t = clock + 5 * 60_000L
        val evPick = event("pr5", "2", t)
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evPick)),
        )
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:pr5")?.state)

        t = clock + 5 * 60_000L + 500L
        val evTwo = event("pr6", "2", t)
        snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(evPick, evTwo)),
        )
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("PENDING", db.dao().outboxMessage("reply:pr5")?.state)
        assertNull(db.dao().outboxMessage("reply:pr6"))

        t = clock + 5 * 60_000L + 1_000L
        val evText = event("pr7", "ok", t)
        assertEquals(SendResult.Sent, proc().process(batch(evPick, evTwo, evText)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("10:00", db.dao().conversation(chat)?.time)
        assertEquals("SENT", db.dao().outboxMessage("reply:pr5")?.state)
        assertNull(db.dao().outboxMessage("reply:pr7"))
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("*Hora:* 10:00"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `voltar followed by number in burst never selects blindly from reopened service professional date or time list`() = runBlocking {
        clientSays("vb0", "oi", 0)
        clientSays("vb1", "1", 1)
        clientSays("vb2", "1", 2)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)

        // PROFESSIONAL -> voltar + 1 nao escolhe servico antes da lista reaberta sair.
        val beforeSvc = sent().size
        t = clock + 3 * 60_000L
        proc().process(batch(event("vb3", "voltar", t - 1), event("vb4", "1", t)))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.service)
        assertEquals(beforeSvc + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Corte"))
        assertEquals("SENT", db.dao().outboxMessage("reply:vb3")?.state)
        assertNull(db.dao().outboxMessage("reply:vb4"))

        // Avanca ate DATE; DATE -> voltar + 1 nao escolhe profissional antes da lista reaberta sair.
        clientSays("vb5", "1", 4)
        clientSays("vb6", "1", 5)
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        val beforeProf = sent().size
        t = clock + 6 * 60_000L
        proc().process(batch(event("vb7", "voltar", t - 1), event("vb8", "1", t)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.professional)
        assertEquals(beforeProf + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ João"))
        assertEquals("SENT", db.dao().outboxMessage("reply:vb7")?.state)
        assertNull(db.dao().outboxMessage("reply:vb8"))

        // Avanca ate TIME; TIME -> voltar + 1 nao escolhe dia antes da lista de datas reaberta sair.
        clientSays("vb9", "1", 7)
        clientSays("vb10", "1", 8)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        val beforeDate = sent().size
        t = clock + 9 * 60_000L
        proc().process(batch(event("vb11", "voltar", t - 1), event("vb12", "1", t)))
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.date)
        assertEquals(beforeDate + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Hoje 16/09"))
        assertEquals("SENT", db.dao().outboxMessage("reply:vb11")?.state)
        assertNull(db.dao().outboxMessage("reply:vb12"))

        // Avanca ate REVIEW; REVIEW -> voltar + 1 nao escolhe horario antes da lista de horarios reaberta sair.
        clientSays("vb13", "1", 10)
        clientSays("vb14", "1", 11)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val beforeTime = sent().size
        t = clock + 12 * 60_000L
        proc().process(batch(event("vb15", "voltar", t - 1), event("vb16", "1", t)))
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.time)
        assertEquals(beforeTime + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertEquals("SENT", db.dao().outboxMessage("reply:vb15")?.state)
        assertNull(db.dao().outboxMessage("reply:vb16"))

        clientSays("vb17", "1", 13)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("09:30", db.dao().conversation(chat)?.time)
    }

    @Test fun `voltar followed by number in burst in reschedule never selects blindly from reopened date or time list`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-vr", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
        clientSays("vr0", "oi", 0)
        clientSays("vr1", "2", 1)
        clientSays("vr2", "1", 2)
        clientSays("vr3", "1", 3)
        clientSays("vr4", "1", 4)
        clientSays("vr5", "1", 5)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chat)?.mode)

        // REVIEW -> voltar + 1 fica em TIME (lista de horarios reaberta).
        val beforeTime = sent().size
        t = clock + 6 * 60_000L
        proc().process(batch(event("vr6", "voltar", t - 1), event("vr7", "1", t)))
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chat)?.mode)
        assertNull(db.dao().conversation(chat)?.time)
        assertEquals(beforeTime + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))

        // TIME -> voltar + 1 fica em DATE (lista de datas reaberta).
        val beforeDate = sent().size
        t = clock + 7 * 60_000L
        proc().process(batch(event("vr8", "voltar", t - 1), event("vr9", "1", t)))
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chat)?.mode)
        assertNull(db.dao().conversation(chat)?.date)
        assertEquals(beforeDate + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Hoje 16/09"))

        clientSays("vr10", "1", 8)
        clientSays("vr11", "1", 9)
        clientSays("vr12", "1", 10)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(clock + 30 * 60_000L, db.dao().appointment("bk-vr")?.startsAtEpochMs)
    }

    @Test fun `leading zero 01 works across main lists action and review while 00 plus and minus are refused everywhere`() = runBlocking {
        assertEquals(0, menuOptionNumber("0"))
        assertEquals(0, menuOptionNumber("0️⃣"))
        assertEquals(1, menuOptionNumber("01"))
        assertEquals(9, menuOptionNumber("09"))
        assertEquals(10, menuOptionNumber("10"))
        assertEquals(10, menuOptionNumber("🔟"))
        assertNull(menuOptionNumber("00"))
        assertNull(menuOptionNumber("+1"))
        assertNull(menuOptionNumber("-1"))
        assertNull(menuOptionNumber("+0"))
        assertNull(menuOptionNumber("-0"))
        assertNull(menuOptionNumber("001"))
        assertNull(menuOptionNumber("010"))

        // MAIN: +1 e 00 recusados; 01 abre SERVICES.
        clientSays("lz0", "oi", 0)
        clientSays("lz1", "+1", 1)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz2", "00", 2)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz3", "01", 3)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)

        // SERVICES: +1 e -1 recusados; 01 escolhe servico.
        clientSays("lz4", "+1", 4)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz5", "-1", 5)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz6", "01", 6)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("cut", db.dao().conversation(chat)?.service)

        // PROFESSIONALS, DATE, TIME: 01 avanca em todas as listas.
        clientSays("lz7", "01", 7)
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        clientSays("lz8", "01", 8)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        clientSays("lz9", "01", 9)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("09:30", db.dao().conversation(chat)?.time)

        // REVIEW (BOOK): +1 e 00 recusados; 02 corrige; 01 escolhe horario; 01 confirma.
        clientSays("lz10", "+1", 10)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        clientSays("lz11", "00", 11)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        clientSays("lz12", "02", 12)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        clientSays("lz13", "01", 13)
        clientSays("lz14", "01", 14)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        val booked = db.dao().appointments().first().single()
        assertEquals("CONFIRMED", booked.status)

        // "0" volta ao MAIN; -1 recusado em MAIN; 02 abre APPOINTMENTS; 01 abre ACTION.
        clientSays("lz15", "0", 15)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz16", "-1", 16)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz17", "02", 17)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz18", "01", 18)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)

        // ACTION: +1 e -1 recusados; 02 abre REVIEW CANCEL; 00 e -1 recusados; 01 confirma cancelamento.
        clientSays("lz19", "+1", 19)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz20", "-1", 20)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        clientSays("lz21", "02", 21)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CANCEL", db.dao().conversation(chat)?.mode)
        clientSays("lz22", "00", 22)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CONFIRMED", db.dao().appointment(booked.id)?.status)
        clientSays("lz23", "-1", 23)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        clientSays("lz24", "01", 24)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals("CANCELLED", db.dao().appointment(booked.id)?.status)
        clientSays("lz25", "0", 25)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)

        // ACTION "01" (Reagendar) e MAIN "03" (Atendente) tambem funcionam.
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-lz-b", "Caio Pinto")
        val startB = clock + 5 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-lz-b", "client-lz-b", "barber", "cut", startB, startB + 30 * 60_000L, "CONFIRMED"))
        clientSays("lzb0", "oi", 26, chatId = chatB)
        clientSays("lzb1", "02", 27, chatId = chatB)
        clientSays("lzb2", "01", 28, chatId = chatB)
        clientSays("lzb3", "01", 29, chatId = chatB)
        assertEquals("DATE", db.dao().conversation(chatB)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chatB)?.mode)
        clientSays("lzb4", "0", 30, chatId = chatB)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatB))?.kind)
        clientSays("lzb5", "03", 31, chatId = chatB)
        assertEquals("HUMAN", db.dao().conversation(chatB)?.step)
    }

    @Test fun `failed booking review - professional who stopped doing the service is not offered again`() = runBlocking {
        // Só do Salão: a dona tirou o serviço da profissional entre o resumo que não saiu e a mensagem seguinte.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2-lk", "barber2", 3, 9 * 60, 18 * 60))
        clientSays("lk0", "oi", 0)
        clientSays("lk1", "1", 1)
        clientSays("lk2", "1", 2)
        clientSays("lk3", "1", 3)
        clientSays("lk4", "1", 4)
        t = clock + 5 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("lk5", "1", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("barber", db.dao().conversation(chat)?.professional)

        db.dao().deleteServicesForProfessional("barber")
        clientSays("lk6", "1", 6)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertTrue(sent().last(), sent().last().contains("1️⃣ Pedro"))
        assertFalse(sent().last(), sent().last().contains("João"))
        assertEquals(0, bindings.get(chat)?.invalidStreak)
    }

    @Test fun `three separate batches 1 then 2 then 1 with first two deferred send one service list and next number selects`() = runBlocking {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))
        clientSays("ts0", "oi", 0)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        val before = sent().size

        // 1º lote ("1") após menu principal com envio adiado: enfileira lista de serviços sem enviar.
        var snapshotValid1 = true
        t = clock + 1 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid1 = false },
                snapshotCurrent = { snapshotValid1 },
            ).process(batch(event("ts1", "1", t))),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:ts1")?.state)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.service)
        assertEquals(before, sent().size)

        // 2º lote separado ("2") também com envio adiado: cancela o anterior e remonta a lista sem escolher serviço.
        var snapshotValid2 = true
        t = clock + 2 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid2 = false },
                snapshotCurrent = { snapshotValid2 },
            ).process(batch(event("ts2", "2", t))),
        )
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ts1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:ts2")?.state)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("2 em lote separado com lista pendente nao escolhe servico", db.dao().conversation(chat)?.service)
        assertEquals(before, sent().size)

        // 3º lote separado ("1") agora envia: sai UMA lista de serviços só, sem serviço escolhido.
        t = clock + 3 * 60_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("ts3", "1", t))))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("1 no 3o lote enquanto a lista remontada nao tinha saido nao escolhe servico", db.dao().conversation(chat)?.service)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ts1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:ts2")?.state)
        assertNull(db.dao().outboxMessage("reply:ts3"))
        assertEquals("uma lista de servicos so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Barba"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ Corte"))

        // O número seguinte, depois de a lista sair, escolhe o serviço normalmente.
        clientSays("ts4", "2", 4)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `failed action menu - exact words cancelar and reagendar resend action card and work after delivered`() = runBlocking {
        val start1 = clock + 60 * 60_000L
        val start2 = clock + 120 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-aw1", "client", "barber", "cut", start1, start1 + 30 * 60_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("bk-aw2", "client", "barber", "cut", start2, start2 + 30 * 60_000L, "CONFIRMED"))

        clientSays("aw1", "oi", 0)
        clientSays("aw2", "2", 2)
        assertTrue(sent().last(), sent().last().contains("10:00"))

        val beforeCancelWord = sent().size
        t = clock + 4 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("aw3", "1", t))) is SendResult.Failed)
        val failedAction = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("ACTION", failedAction.kind)
        assertEquals("bk-aw1", failedAction.target?.id)
        assertEquals("FAILED", db.dao().outboxMessage("reply:aw3")?.state)
        assertEquals(beforeCancelWord, sent().size)

        // Com cartão ACTION não entregue, a palavra "cancelar" não pode abrir o cancelamento: mostra o cartão de novo.
        clientSays("aw4", "cancelar", 6)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.targetAppointmentId)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("bk-aw1", MenuSnapshot.read(db.menus().get(chat))?.target?.id)
        assertEquals("CONFIRMED", db.dao().appointment("bk-aw1")?.status)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:aw4")?.state)
        assertEquals(beforeCancelWord + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("10:00"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))
        assertFalse(sent().last(), sent().last().contains("Confirmar cancelamento"))

        // Depois que o cartão ACTION saiu, "cancelar" abre normalmente a revisão de cancelamento.
        clientSays("aw5", "cancelar", 8)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CANCEL", db.dao().conversation(chat)?.mode)
        assertEquals("bk-aw1", db.dao().conversation(chat)?.targetAppointmentId)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar cancelamento*"))

        // Mesmo cuidado para a palavra "reagendar" em outra conversa com cartão ACTION não entregue.
        val chatB = "wa:" + "d".repeat(64)
        linkedChat(chatB, "client-aw-b", "Rafael Costa")
        val startB = clock + 3 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-aw-b1", "client-aw-b", "barber", "cut", startB, startB + 30 * 60_000L, "CONFIRMED"))

        clientSays("awb1", "oi", 10, chatId = chatB)
        clientSays("awb2", "2", 12, chatId = chatB)
        val beforeRescheduleWord = sent().size
        t = clock + 14 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("awb3", "1", t), chatId = chatB)) is SendResult.Failed)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatB))?.kind)
        assertEquals("FAILED", db.dao().outboxMessage("reply:awb3")?.state)

        clientSays("awb4", " Reagendar ", 16, chatId = chatB)
        assertEquals("SERVICE", db.dao().conversation(chatB)?.step)
        assertEquals("BOOK", db.dao().conversation(chatB)?.mode)
        assertNull(db.dao().conversation(chatB)?.targetAppointmentId)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatB))?.kind)
        assertEquals("bk-aw-b1", MenuSnapshot.read(db.menus().get(chatB))?.target?.id)
        assertEquals(0, bindings.get(chatB)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:awb4")?.state)
        assertEquals(beforeRescheduleWord + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("12:00"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))

        // Depois que o cartão ACTION saiu, "reagendar" abre normalmente a escolha de nova data.
        clientSays("awb5", "reagendar", 18, chatId = chatB)
        assertEquals("DATE", db.dao().conversation(chatB)?.step)
        assertEquals("RESCHEDULE", db.dao().conversation(chatB)?.mode)
        assertEquals("bk-aw-b1", db.dao().conversation(chatB)?.targetAppointmentId)
    }

    @Test fun `pending action menu from previous batch - exact word cancelar resends action card instead of opening cancel review`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-ap1", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))

        clientSays("apw1", "oi", 0)
        clientSays("apw2", "2", 2)
        val before = sent().size

        // Cartão ACTION fica PENDING (adiado antes do envio) no lote anterior.
        var snapshotValid = true
        t = clock + 4 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("apw3", "1", t))),
        )
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("PENDING", db.dao().outboxMessage("reply:apw3")?.state)
        assertEquals(before, sent().size)

        // Lote novo com "cancelar" enquanto o cartão ainda não chegou: cancela o pendente e reenvia o cartão ACTION.
        t = clock + 6 * 60_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("apw4", "cancelar", t))))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.targetAppointmentId)
        assertEquals("CONFIRMED", db.dao().appointment("bk-ap1")?.status)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:apw3")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:apw4")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("11:00"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))
        assertFalse(sent().last(), sent().last().contains("Confirmar cancelamento"))

        // Depois de entregue, "cancelar" abre a revisão de cancelamento normalmente.
        clientSays("apw5", "cancelar", 8)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("CANCEL", db.dao().conversation(chat)?.mode)
        assertEquals("bk-ap1", db.dao().conversation(chat)?.targetAppointmentId)
    }

    @Test fun `undelivered main menu - 3 resends main menu without calling attendant and works after delivered`() = runBlocking {
        // Caso A: envio do menu principal falha -> "3" reenvia o menu sem chamar atendente; depois de entregue, "3" chama.
        t = clock
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("mm1", "oi", t))) is SendResult.Failed)
        val failedMain = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("MAIN", failedMain.kind)
        assertEquals("reply:mm1", failedMain.outboxId)
        assertEquals("FAILED", db.dao().outboxMessage("reply:mm1")?.state)
        assertTrue(sent().isEmpty())

        clientSays("mm2", "3", 1)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("menu principal não entregue + 3 não chama atendente", posted())
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:mm2")?.state)
        assertEquals(1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
        assertTrue(sent().last(), sent().last().contains("3️⃣ *Falar com atendente*"))
        assertFalse(sent().last(), sent().last().contains("Já avisei a equipe do salão"))

        clientSays("mm3", "3", 2)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())
        assertEquals(confirmation, sent().last())

        // Caso B: menu principal pendente de lote anterior (adiado no pacing) + "3" em lote novo -> reenvia sem chamar atendente.
        val chatB = "wa:" + "b".repeat(64)
        linkedChat(chatB, "client-mm-b", "Carlos Neto")
        val beforeB = sent().size
        var snapshotValid = true
        t = clock + 3 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("mmb1", "oi", t), chatId = chatB)),
        )
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatB))?.kind)
        assertEquals("PENDING", db.dao().outboxMessage("reply:mmb1")?.state)
        assertEquals(beforeB, sent().size)

        clientSays("mmb2", "3", 4, chatId = chatB)
        assertEquals("SERVICE", db.dao().conversation(chatB)?.step)
        assertNull("menu principal pendente de lote anterior + 3 não chama atendente", posted(chatB))
        assertEquals(0, bindings.get(chatB)?.invalidStreak)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:mmb1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:mmb2")?.state)
        assertEquals(beforeB + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        clientSays("mmb3", "3", 5, chatId = chatB)
        assertEquals("HUMAN", db.dao().conversation(chatB)?.step)
        assertNotNull(posted(chatB))

        // Caso C: menu principal após cadastro do nome (ASK_NAME -> name_registered) falha -> "3" reenvia sem chamar atendente.
        val chatC = "wa:" + "c".repeat(64)
        bindings.observe(chatC, "Visitante", clock)
        clientSays("mmc0", "Oi", 6, chatId = chatC)
        assertEquals("ASK_NAME", db.dao().conversation(chatC)?.step)
        val beforeC = sent().size
        t = clock + 7 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("mmc1", "Pedro", t), chatId = chatC)) is SendResult.Failed)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatC))?.kind)
        assertEquals("reply:mmc1", MenuSnapshot.read(db.menus().get(chatC))?.outboxId)
        assertEquals("FAILED", db.dao().outboxMessage("reply:mmc1")?.state)

        clientSays("mmc2", "3", 8, chatId = chatC)
        assertEquals("SERVICE", db.dao().conversation(chatC)?.step)
        assertNull("name_registered não entregue + 3 não chama atendente", posted(chatC))
        assertEquals(0, bindings.get(chatC)?.invalidStreak)
        assertEquals(beforeC + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))

        clientSays("mmc3", "3", 9, chatId = chatC)
        assertEquals("HUMAN", db.dao().conversation(chatC)?.step)
        assertNotNull(posted(chatC))

        // Caso D: menu principal JÁ entregue + resposta inválida que falha não desfaz a entrega -> "3" continua chamando atendente.
        val chatD = "wa:" + "d".repeat(64)
        linkedChat(chatD, "client-mm-d", "Bruno Alves")
        clientSays("mmd0", "oi", 10, chatId = chatD)
        assertEquals("reply:mmd0", MenuSnapshot.read(db.menus().get(chatD))?.outboxId)
        t = clock + 11 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("mmd1", "abc", t), chatId = chatD)) is SendResult.Failed)
        assertEquals("reply:mmd0", MenuSnapshot.read(db.menus().get(chatD))?.outboxId)

        clientSays("mmd2", "3", 12, chatId = chatD)
        assertEquals("HUMAN", db.dao().conversation(chatD)?.step)
        assertNotNull(posted(chatD))
    }

    /** Só uma pessoa faz o corte e está de férias: do serviço a conversa cai em "nenhum dia". */
    private suspend fun onlyProfessionalOnVacation() {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        db.dao().saveTimeBlock(TimeBlockEntity("ferias", "barber", clock - 86_400_000L, clock + 9 * 86_400_000L, "Férias"))
    }

    @Test fun `no free days - 3 sent in the same burst does not call the owner before the client reads the message`() = runBlocking {
        onlyProfessionalOnVacation()
        clientSays("nd1", "oi", 0)
        clientSays("nd2", "1", 1)
        val before = sent().size
        t = clock + 2 * 60_000L
        proc().process(batch(event("nd3", "1", t - 1), event("nd4", "3", t)))
        assertEquals("START", db.dao().conversation(chat)?.step)
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Nenhum dia disponível nos próximos 7 dias."))
        assertEquals(0, bindings.get(chat)?.invalidStreak)

        clientSays("nd5", "3", 3)
        assertEquals("depois de ler, o 3 vale", "HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `no free days - when the message was not delivered 3 opens the main menu instead of calling the owner`() = runBlocking {
        onlyProfessionalOnVacation()
        clientSays("nf1", "oi", 0)
        clientSays("nf2", "1", 1)
        t = clock + 2 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("nf3", "1", t))) is SendResult.Failed)
        assertEquals("NO_AVAILABILITY", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("FAILED", db.dao().outboxMessage("reply:nf3")?.state)

        clientSays("nf4", "3", 3)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
        assertEquals(0, bindings.get(chat)?.invalidStreak)
    }

    @Test fun `nothing booked - 1 sent in the same burst does not open the services before the client reads the message`() = runBlocking {
        clientSays("na1", "oi", 0)
        val before = sent().size
        t = clock + 60_000L
        proc().process(batch(event("na2", "2", t - 1), event("na3", "1", t)))
        assertEquals("START", db.dao().conversation(chat)?.step)
        assertEquals("uma resposta só", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Você ainda não tem próximos horários marcados."))

        clientSays("na4", "1", 2)
        assertEquals("depois de ler, o 1 vale", "SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
    }

    @Test fun `nothing booked - when the message was not delivered 1 opens the main menu`() = runBlocking {
        clientSays("nb1", "oi", 0)
        t = clock + 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("nb2", "2", t))) is SendResult.Failed)
        assertEquals("NO_APPOINTMENTS", MenuSnapshot.read(db.menus().get(chat))?.kind)

        clientSays("nb3", "1", 2)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
    }

    private suspend fun beard() {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))
    }

    @Test fun `ok written before the summary left never books and ok written after it does`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1").withIndex()) clientSays("late$i", text, i.toLong())
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        // O resumo demora 3 segundos para sair; o "ok" foi escrito no primeiro deles.
        t = clock + 6 * 60_000L
        val askedAt = t
        proc(pacing = ReplyPacing { t += 3_000L }).process(batch(event("late-time", "1", askedAt)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("a hora do envio fica gravada", askedAt + 3_000L, db.dao().outboxMessage("reply:late-time")?.nextAttemptAt)
        t += 1_000L
        proc().process(batch(event("late-ok", "ok", askedAt + 1_000L)))
        assertNotNull("o ok atrasado chegou ao robo e foi recusado por ele", db.dao().outboxMessage("reply:late-ok"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        clientSays("late-yes", "ok", 9)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `ok with the summary not delivered resends it and books only after it arrives`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1").withIndex()) clientSays("fail$i", text, i.toLong())
        t = clock + 6 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("fail-time", "1", t))) is SendResult.Failed)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        clientSays("fail-ok", "ok", 7)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar*"))
        clientSays("fail-yes", "ok", 8)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
    }

    @Test fun `ok after a summary that may not have arrived never books`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1").withIndex()) clientSays("unc$i", text, i.toLong())
        clientSays("unc-time", "1", 6)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        db.openHelper.writableDatabase.execSQL("UPDATE outbox SET state = 'UNCERTAIN' WHERE id = 'reply:unc-time'")
        clientSays("unc-hello", "alô?", 7)
        clientSays("unc-ok", "beleza", 8)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `ok in the same batch as the time never books`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1").withIndex()) clientSays("same$i", text, i.toLong())
        t = clock + 6 * 60_000L
        proc().process(batch(event("same-time", "1", t - 1_000L), event("same-ok", "ok", t)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `number sent together with a search never picks from the short list the client did not see`() = runBlocking {
        beard()
        clientSays("n1", "oi", 0)
        clientSays("n2", "1", 1)
        t = clock + 2 * 60_000L
        proc().process(batch(event("n3", "cabelo", t - 1), event("n4", "1", t)))
        assertNull(db.dao().conversation(chat)?.service)
        assertTrue(sent().last(), sent().last().startsWith("Você quis dizer *Corte*"))
        clientSays("n5", "sim", 3)
        assertEquals("cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `common questions in the same burst do not replace the list nor call the salon`() = runBlocking {
        clientSays("q1", "oi", 0)
        val before = sent().size
        t = clock + 60_000L
        proc().process(
            batch(event("q2", "1", t - 3), event("q3", "quanto custa o corte", t - 2), event("q4", "tem corte?", t - 1), event("q5", "e o corte", t)),
        )
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("Ou só escreva o que você quer, que a gente verifica."))
    }

    @Test fun `yes and 1 together answer the question and never pick a professional`() = runBlocking {
        clientSays("y1", "oi", 0)
        clientSays("y2", "1", 1)
        clientSays("y3", "cabelo", 2)
        assertTrue(sent().last(), sent().last().startsWith("Você quis dizer *Corte*"))
        t = clock + 3 * 60_000L
        proc().process(batch(event("y4", "sim", t - 1), event("y5", "1", t)))
        assertEquals("cut", db.dao().conversation(chat)?.service)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.professional)
        assertTrue(sent().last(), sent().last().contains("1️⃣ João"))
    }

    @Test fun `a professional name and 1 together never pick the day`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1").withIndex()) clientSays("pn$i", text, i.toLong())
        t = clock + 4 * 60_000L
        proc().process(batch(event("pn-name", "João", t - 1), event("pn-one", "1", t)))
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertEquals("barber", db.dao().conversation(chat)?.professional)
        assertNull(db.dao().conversation(chat)?.date)
    }

    @Test fun `with one professional a service name and 1 together never pick the day`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        clientSays("o1", "oi", 0)
        clientSays("o2", "1", 1)
        t = clock + 2 * 60_000L
        proc().process(batch(event("o3", "corte", t - 1), event("o4", "1", t)))
        assertEquals("DATE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.date)
    }

    @Test fun `cancel and 1 together open the list and no booking card`() = runBlocking {
        val start = clock + 24 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("mine", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
        clientSays("w1", "oi", 0)
        clientSays("w2", "1", 1)
        t = clock + 2 * 60_000L
        proc().process(batch(event("w3", "cancelar", t - 1), event("w4", "1", t)))
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("CONFIRMED", db.dao().appointment("mine")?.status)
    }

    @Test fun `three searches in a row that choose nothing still call the salon`() = runBlocking {
        clientSays("z1", "oi", 0)
        clientSays("z2", "1", 1)
        for (i in 3L..5L) clientSays("z$i", "cabelo", i)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `short list not delivered is sent again and chooses nothing`() = runBlocking {
        beard()
        clientSays("u1", "oi", 0)
        clientSays("u2", "1", 1)
        t = clock + 2 * 60_000L
        assertTrue(proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("u3", "cabelo", t))) is SendResult.Failed)
        clientSays("u4", "1", 3)
        assertNull("o 1 e da lista antiga, a unica que chegou", db.dao().conversation(chat)?.service)
        assertTrue(sent().last(), sent().last().startsWith("Você quis dizer *Corte*"))
        clientSays("u5", "1", 4)
        assertEquals("cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `a request to change followed by ok in the same batch never books`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) clientSays("chg$i", text, i.toLong())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        t = clock + 7 * 60_000L
        proc().process(batch(event("chg-ask", "só muda o horário pra 16h", t - 1_000L), event("chg-ok", "ok", t)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar*"))
        clientSays("chg-yes", "ok", 8)
        assertEquals("depois da nova pergunta, o ok vale", "COMPLETE", db.dao().conversation(chat)?.step)
    }

    @Test fun `ok to a summary sent by the previous version never books and the number does`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) clientSays("old$i", text, i.toLong())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        db.openHelper.writableDatabase.execSQL("UPDATE outbox SET nextAttemptAt = 0")
        t = clock + 7 * 60_000L
        proc().process(batch(event("old-ok", "ok", t)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        clientSays("old-one", "1", 8)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
    }

    @Test fun `ok right after asking for a change in another batch before the reply leaves never books`() = runBlocking {
        for ((i, text) in listOf("oi", "1", "1", "1", "1").withIndex()) clientSays("two$i", text, i.toLong())
        clientSays("two-time", "1", 6)
        t = clock + 8 * 60_000L
        var valid = true
        val ask = event("two-ask", "só muda o horário pra 16h", t)
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(ask))
        assertEquals("PENDING", db.dao().outboxMessage("reply:two-ask")?.state)
        t += 1_000L
        proc().process(batch(ask, event("two-ok", "ok", t)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    /** Leva a conversa ate o resumo entregue e devolve quantas mensagens ja sairam. */
    private suspend fun untilReview(tag: String): Int {
        for ((i, text) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) clientSays("$tag$i", text, i.toLong())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        return sent().size
    }

    private suspend fun assertOkRefusedAndNextOkBooks(tag: String) {
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue("o ok nao marca", db.dao().appointments().first().isEmpty())
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar*"))
        clientSays("$tag-next", "ok", 20)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    private suspend fun okAfterLostReply(state: String) {
        untilReview("lost")
        t = clock + 8 * 60_000L
        proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("lost-ask", "só muda o horário pra 16h", t)))
        assertEquals("FAILED", db.dao().outboxMessage("reply:lost-ask")?.state)
        db.openHelper.writableDatabase.execSQL("UPDATE outbox SET state = '$state' WHERE id = 'reply:lost-ask'")
        clientSays("lost-ok", "ok", 10)
        assertOkRefusedAndNextOkBooks("lost")
    }

    @Test fun `ok after a change whose reply failed never books the old time`() = runBlocking { okAfterLostReply("FAILED") }

    @Test fun `ok after a change whose reply was cancelled never books the old time`() = runBlocking { okAfterLostReply("CANCELLED") }

    @Test fun `ok after a change swallowed by the hourly limit never books`() = runBlocking {
        untilReview("lim")
        t = clock + 7 * 60_000L
        var n = 0
        while (settings.checkOperationalQuota("chat-$n", t, 0L) == OperationalQuotaResult.ALLOWED) {
            settings.claimOperationalReplyOutcome("chat-$n", t)
            n++
        }
        clientSays("lim-ask", "só muda o horário pra 16h", 8)
        assertNull("engolida pelo limite", db.dao().outboxMessage("reply:lim-ask"))
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        clientSays("lim-ok", "ok", 9)
        assertOkRefusedAndNextOkBooks("lim")
    }

    @Test fun `ok after an audio in the same batch never books`() = runBlocking {
        untilReview("aud")
        t = clock + 8 * 60_000L
        proc().process(batch(OperationalEvent("aud-media", "🎤 Áudio", t - 1_000L, own = false, media = true), event("aud-ok", "ok", t)))
        assertOkRefusedAndNextOkBooks("aud")
    }

    @Test fun `ok after an audio in an earlier batch never books`() = runBlocking {
        val before = untilReview("old")
        t = clock + 8 * 60_000L
        proc().process(batch(OperationalEvent("old-media", "🎤 Áudio", t, own = false, media = true)))
        assertEquals("o robo nao responde audio", before, sent().size)
        // A notificacao do audio ja sumiu: so o "ok" chega.
        clientSays("old-ok", "ok", 9)
        assertOkRefusedAndNextOkBooks("old")
    }

    @Test fun `sticker sent after the ok does not undo the ok`() = runBlocking {
        untilReview("stk")
        t = clock + 8 * 60_000L
        proc().process(batch(event("stk-ok", "ok", t - 1_000L), OperationalEvent("stk-media", "Figurinha", t, own = false, media = true)))
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `ok after a change written while the robot was off never books`() = runBlocking {
        untilReview("off")
        settings.paused = true
        clientSays("off-ask", "só muda o horário pra 16h", 8)
        settings.paused = false
        clientSays("off-ok", "ok", 9)
        assertOkRefusedAndNextOkBooks("off")
    }


    @Test fun `ok after the owner spoke never books the summary that was on screen`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 120))
        untilReview("own")
        t = clock + 8 * 60_000L
        proc().process(batch(OperationalEvent("own-talk", "pode ser às 16h?", t, own = true, media = false)))
        t += 61 * 60_000L
        proc().process(batch(event("own-ok", "ok", t)))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `ok that arrives with an older request to change never books`() = runBlocking {
        untilReview("late")
        t = clock + 15 * 60_000L
        // O celular do salao ficou sem internet: o pedido de 7 minutos atras chega junto com o ok.
        proc().process(batch(event("late-ask", "só muda o horário pra 16h", t - 7 * 60_000L), event("late-ok2", "ok", t - 1_000L)))
        assertOkRefusedAndNextOkBooks("late")
    }

    @Test fun `ok still books with answered old messages in the notification`() = runBlocking {
        untilReview("hist")
        t = clock + 15 * 60_000L
        proc().process(batch(event("hist4", "1", clock + 4 * 60_000L), event("hist5", "1", clock + 5 * 60_000L), event("hist-ok", "ok", t)))
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `ok after a request whose notification was dismissed never books`() = runBlocking {
        untilReview("gone")
        t = clock + 8 * 60_000L
        proc(snapshotCurrent = { false }).process(batch(event("gone-ask", "só muda o horário pra 16h", t)))
        clientSays("gone-ok", "ok", 9)
        assertOkRefusedAndNextOkBooks("gone")
    }

    @Test fun `ok after a request the service dropped from the queue never books`() = runBlocking {
        untilReview("drop")
        t = clock + 8 * 60_000L
        proc().recordOwnerSpeechOfStaleBatch(batch(event("drop-ask", "só muda o horário pra 16h", t)))
        clientSays("drop-ok", "ok", 9)
        assertOkRefusedAndNextOkBooks("drop")
    }

    @Test fun `a yes dropped with thanks behind it still books when the notification comes back`() = runBlocking {
        untilReview("thx")
        t = clock + 8 * 60_000L
        val one = event("thx-one", "1", t - 1_000L)
        val thanks = event("thx-end", "obrigado", t)
        proc().recordOwnerSpeechOfStaleBatch(batch(one, thanks))
        proc().process(batch(one, thanks))
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `a yes dropped with a refusal sign behind it never books when the notification comes back`() = runBlocking {
        untilReview("sign")
        t = clock + 8 * 60_000L
        val one = event("sign-one", "1", t - 1_000L)
        val refused = event("sign-end", "obrigada ❌", t)
        proc().recordOwnerSpeechOfStaleBatch(batch(one, refused))
        proc().process(batch(one, refused))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    private suspend fun yesThenChangeDropped(tag: String, answer: String) {
        untilReview(tag)
        t = clock + 8 * 60_000L
        proc().recordOwnerSpeechOfStaleBatch(batch(event("$tag-yes", "ok", t - 2_000L), event("$tag-ask", "não, só muda pra 16h", t - 1_000L)))
        clientSays("$tag-answer", answer, 9)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue("$answer nao marca", db.dao().appointments().first().isEmpty())
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Confirmar*"))
        clientSays("$tag-next", answer, 20)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `ok after a yes and a change dropped together never books`() = runBlocking { yesThenChangeDropped("yesask", "ok") }

    @Test fun `1 after a yes and a change dropped together shows the summary again`() = runBlocking { yesThenChangeDropped("yesask1", "1") }

    @Test fun `ok dropped with a sticker behind it still books when the notification comes back`() = runBlocking {
        untilReview("back")
        t = clock + 8 * 60_000L
        val ok = event("back-ok", "ok", t - 1_000L)
        proc().recordOwnerSpeechOfStaleBatch(batch(ok))
        proc().process(batch(ok, OperationalEvent("back-media", "Figurinha", t, own = false, media = true)))
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
    }

    /** O 1 volta com o resumo inteiro (dia e hora na tela) e o proximo 1 marca. */
    private suspend fun assertOneShowsSummaryAgainAndNextOneBooks(tag: String) {
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue("o 1 nao marca", db.dao().appointments().first().isEmpty())
        assertTrue(sent().last(), sent().last().contains("*Hora:*"))
        clientSays("$tag-next", "1", 20)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    private suspend fun oneAfterLostReply(state: String) {
        untilReview("lost1")
        t = clock + 8 * 60_000L
        proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("lost1-ask", "só muda o horário pra 16h", t)))
        db.openHelper.writableDatabase.execSQL("UPDATE outbox SET state = '$state' WHERE id = 'reply:lost1-ask'")
        clientSays("lost1-one", "1", 10)
        assertOneShowsSummaryAgainAndNextOneBooks("lost1")
    }

    @Test fun `1 after a change whose reply failed shows the summary again`() = runBlocking { oneAfterLostReply("FAILED") }

    @Test fun `1 after a change whose reply was cancelled shows the summary again`() = runBlocking { oneAfterLostReply("CANCELLED") }

    @Test fun `1 after a change whose reply may not have arrived shows the summary again`() = runBlocking { oneAfterLostReply("UNCERTAIN") }

    @Test fun `1 in the same batch as a change never books`() = runBlocking {
        val before = untilReview("same1")
        t = clock + 8 * 60_000L
        proc().process(batch(event("same1-ask", "só muda o horário pra 16h", t - 1_000L), event("same1-one", "1", t)))
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("uma resposta so", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Corrigir*"))
        clientSays("same1-next", "1", 10)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `1 typed before the reply to the change arrived shows the summary again`() = runBlocking {
        untilReview("early1")
        val asked = clock + 8 * 60_000L
        val ask = event("early1-ask", "só muda o horário pra 16h", asked)
        t = asked + 5_000L
        proc().process(batch(ask))
        assertEquals("SENT", db.dao().outboxMessage("reply:early1-ask")?.state)
        t = asked + 8_000L
        proc().process(batch(ask, event("early1-one", "1", asked + 2_000L)))
        assertOneShowsSummaryAgainAndNextOneBooks("early1")
    }

    @Test fun `1 after an audio shows the summary again`() = runBlocking {
        untilReview("aud1")
        t = clock + 8 * 60_000L
        proc().process(batch(OperationalEvent("aud1-media", "🎤 Áudio", t, own = false, media = true)))
        clientSays("aud1-one", "1", 9)
        assertOneShowsSummaryAgainAndNextOneBooks("aud1")
    }

    @Test fun `1 after reading the reply to the change books at once`() = runBlocking {
        untilReview("read1")
        clientSays("read1-ask", "só muda o horário pra 16h", 8)
        clientSays("read1-one", "1", 9)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `phone clock ahead repeats the summary only once`() = runBlocking {
        untilReview("skew")
        val base = clock + 8 * 60_000L
        for ((i, text) in listOf("só muda o horário pra 16h", "1", "1").withIndex()) {
            t = base + i * 60_000L + 90_000L
            proc().process(batch(event("ahead$i", text, base + i * 60_000L)))
        }
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `1 after a question on the cancel summary never cancels the booking at once`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-un", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
        for ((i, text) in listOf("oi", "2", "1", "2").withIndex()) clientSays("un$i", text, i.toLong())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        t = clock + 5 * 60_000L
        proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("un-ask", "melhor só mudar a hora", t)))
        clientSays("un-one", "1", 6)
        assertEquals("CONFIRMED", db.dao().appointment("bk-un")?.status)
        assertTrue(sent().last(), sent().last().contains("Cancelar *"))
        clientSays("un-next", "1", 7)
        assertEquals("CANCELLED", db.dao().appointment("bk-un")?.status)
    }

    @Test fun `1 that arrives with an older request to change shows the summary again`() = runBlocking {
        untilReview("late1")
        t = clock + 15 * 60_000L
        proc().process(batch(event("late1-ask", "só muda o horário pra 16h", t - 7 * 60_000L), event("late1-one", "1", t - 1_000L)))
        assertOneShowsSummaryAgainAndNextOneBooks("late1")
    }

    @Test fun `1 dropped and read again with a sticker and thanks still books at once`() = runBlocking {
        untilReview("again1")
        t = clock + 8 * 60_000L
        val one = event("again1-one", "1", t - 3_000L)
        proc().recordOwnerSpeechOfStaleBatch(batch(one))
        proc().process(batch(one, OperationalEvent("again1-media", "Figurinha", t - 2_000L, own = false, media = true), event("again1-thx", "obrigada", t)))
        assertEquals(1, db.dao().appointments().first().size)
    }

    /** O 1 da hora, já respondido, segue na notificação: não pode esconder o pedido de mudança que veio depois dele. */
    private fun answered(tag: String) = event("${tag}5", "1", clock + 5 * 60_000L)

    @Test fun `answered 1 in the history does not hide a late request to change`() = runBlocking {
        untilReview("hl")
        t = clock + 15 * 60_000L
        proc().process(batch(answered("hl"), event("hl-ask", "só muda o horário pra 16h", t - 7 * 60_000L), event("hl-one", "1", t - 1_000L)))
        assertOneShowsSummaryAgainAndNextOneBooks("hl")
    }

    @Test fun `answered 1 in the history does not hide a late request before ok`() = runBlocking {
        untilReview("ho")
        t = clock + 15 * 60_000L
        proc().process(batch(answered("ho"), event("ho-ask", "só muda o horário pra 16h", t - 7 * 60_000L), event("ho-ok", "ok", t - 1_000L)))
        assertOkRefusedAndNextOkBooks("ho")
    }

    @Test fun `answered 1 in the history does not hide a dismissed request`() = runBlocking {
        untilReview("hg")
        t = clock + 8 * 60_000L
        proc(snapshotCurrent = { false }).process(batch(answered("hg"), event("hg-ask", "só muda o horário pra 16h", t)))
        clientSays("hg-one", "1", 9)
        assertOneShowsSummaryAgainAndNextOneBooks("hg")
    }

    @Test fun `answered 1 in the history does not hide a request the service dropped`() = runBlocking {
        untilReview("hd")
        t = clock + 8 * 60_000L
        proc().recordOwnerSpeechOfStaleBatch(batch(answered("hd"), event("hd-ask", "só muda o horário pra 16h", t)))
        clientSays("hd-ok", "ok", 9)
        assertOkRefusedAndNextOkBooks("hd")
    }

    @Test fun `request written after a dropped 1 also counts`() = runBlocking {
        untilReview("hp")
        t = clock + 8 * 60_000L
        proc().recordOwnerSpeechOfStaleBatch(batch(event("hp-one", "1", t - 2_000L), event("hp-ask", "pera, muda pra 16h", t)))
        clientSays("hp-ok", "beleza", 9)
        assertOkRefusedAndNextOkBooks("hp")
    }

    @Test fun `1 after a question on the reschedule summary never moves the booking at once`() = runBlocking {
        val start = clock + 2 * 60 * 60_000L
        db.dao().insertAppointment(AppointmentEntity("bk-mv", "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
        for ((i, text) in listOf("oi", "2", "1", "1", "1", "1").withIndex()) clientSays("mv$i", text, i.toLong())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        t = clock + 8 * 60_000L
        proc(adapter = FakeMessagingAdapter(fail = true)).process(batch(event("mv-ask", "melhor outro horário", t)))
        clientSays("mv-one", "1", 9)
        assertEquals(start, db.dao().appointment("bk-mv")?.startsAtEpochMs)
        clientSays("mv-next", "1", 10)
        assertTrue(db.dao().appointment("bk-mv")?.startsAtEpochMs != start)
    }

    private suspend fun likeThen(yes: String) {
        untilReview("like")
        t = clock + 8 * 60_000L
        proc().process(batch(OperationalEvent("like-media", "Reagiu com 👍 a: \"Confira seu horário\"", t, own = false, media = true)))
        clientSays("like-yes", yes, 9)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `a thumbs up reaction to the summary does not get in the way of 1`() = runBlocking { likeThen("1") }

    @Test fun `a thumbs up reaction to the summary does not get in the way of ok`() = runBlocking { likeThen("ok") }

    @Test fun `a thumbs down reaction to the summary makes 1 show it again`() = runBlocking {
        untilReview("dislike")
        t = clock + 8 * 60_000L
        proc().process(batch(OperationalEvent("dislike-media", "Reagiu com 👎 a: \"Confira seu horário\"", t, own = false, media = true)))
        clientSays("dislike-one", "1", 9)
        assertOneShowsSummaryAgainAndNextOneBooks("dislike")
    }
}
