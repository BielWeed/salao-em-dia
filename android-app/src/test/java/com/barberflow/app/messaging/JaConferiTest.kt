package com.barberflow.app.messaging

import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.podeTerChegado
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Já conferi" só tira o aviso: a lista que pode ter chegado continua valendo para o número que o cliente manda. */
class JaConferiTest : BarberWaitingTestBase() {
    private suspend fun listaDeServicos(resultado: () -> SendResult) {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))
        clientSays("a1", "oi", 0)
        val adaptador = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult = resultado()
        }
        t = clock + 2 * 60_000L
        runCatching { proc(adapter = adaptador).process(batch(event("a2", "1", t))) }
    }

    @Test fun `numero depois de Ja conferi escolhe na lista que pode ter chegado`() = runBlocking {
        listaDeServicos { throw IllegalStateException("envio incerto") }
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:a2")?.state)

        db.dao().acknowledgeUncertainOutbox()
        val conferida = db.dao().outboxMessage("reply:a2")!!
        assertEquals("sai da contagem de incertos", "FAILED", conferida.state)
        assertTrue(conferida.podeTerChegado)

        clientSays("a4", "2", 4)
        assertEquals("cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `falha de verdade continua valendo como nao entregue`() = runBlocking {
        listaDeServicos { throw IllegalStateException("envio incerto") }
        db.dao().finishOutbox("reply:a2", "FAILED")
        assertFalse(db.dao().outboxMessage("reply:a2")!!.podeTerChegado)

        clientSays("a4", "2", 4)
        assertEquals("a lista sai de novo, sem escolher", null, db.dao().conversation(chat)?.service)
    }
}
