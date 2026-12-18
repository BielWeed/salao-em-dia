package com.barberflow.app.messaging

import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
