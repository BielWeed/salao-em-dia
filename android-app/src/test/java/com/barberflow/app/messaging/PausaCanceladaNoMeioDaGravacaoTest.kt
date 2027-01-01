package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Só do Salão: [ConversationBindings] tinha uma cópia própria da função do pós-commit, com o mesmo defeito. Aqui o serviço é
 * cancelado no meio da transação (e não depois do COMMIT, como em [ConversationBindingsPostCommit05118Test]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PausaCanceladaNoMeioDaGravacaoTest {
    @Test(timeout = 30_000)
    fun `pausa gravada com o servico encerrado no meio ainda tira o aviso de quem esperava`() {
        val chat = "wa:" + "d".repeat(64)
        val stopOnce = AtomicReference<CoroutineScope?>(null)
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (sql.contains("UPDATE outbox SET state='CANCELLED'")) {
                        stopOnce.getAndSet(null)?.let { service ->
                            service.cancel()
                            // Segura o fio da transação: o cancelamento chega ao chamador antes do COMMIT.
                            Thread.sleep(300)
                        }
                    }
                },
                Executor { it.run() },
            )
            .build()
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("client", "Ana", ""))
                db.dao().saveMessagingBinding(
                    MessagingBindingEntity(
                        conversationId = chat,
                        displayLabel = "Ana",
                        clientId = "client",
                        paused = false,
                        lastSeenAt = 1_000L,
                        invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                        pausedAt = 1_000L,
                    ),
                )
                db.dao().saveConversation(
                    ConversationSessionEntity(
                        conversationId = chat,
                        clientId = "client",
                        step = "HUMAN",
                        service = null,
                        professional = null,
                        date = null,
                        time = null,
                        paused = false,
                        updatedAt = 1_000L,
                        bookingKey = "bk",
                    ),
                )
                val leftWaiting = CopyOnWriteArrayList<String>()
                val bindings = ConversationBindings(db, onLeftWaiting = { leftWaiting += it })
                val service = CoroutineScope(Job() + Dispatchers.IO)
                stopOnce.set(service)
                service.launch { bindings.pause(chat, now = 2_000L) }.join()

                assertNull("o cancelamento precisa cair dentro da transação", stopOnce.get())
                // Sem o conserto a transação solta termina depois: esta entra na fila do banco atrás dela.
                db.runCommittedTransaction<Unit>({ false }, {}) { }
                assertTrue("a pausa foi gravada", db.dao().messagingBinding(chat)!!.paused)
                assertEquals("o aviso sai uma vez", listOf(chat), leftWaiting.toList())
            }
        } finally {
            db.close()
        }
    }
}
