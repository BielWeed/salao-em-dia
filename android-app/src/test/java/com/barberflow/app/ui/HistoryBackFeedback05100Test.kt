package com.barberflow.app.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HistoryDataFlows
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Regressões de 0.5.100 em [OperationsHistoryPanel]:
 * - MEDIA #1: voltar enquanto Feito, Cancelar ou Criar lembrete grava no Room devolve sucesso ou
 *   [FeedbackNotice] para o host ([OperationalApp]) exibir o banner em Instalação em vez de sumir com `""`.
 * - BAIXA #1: BookingPickerDialog aberto quando a lista de horários futuros esvazia exibe texto claro.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HistoryBackFeedback05100Test : ClientesHarness() {
    private var db: AppDatabase? = null

    @After
    fun limpaBanco() {
        fechaHarness()
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("completed", true)
            .commit()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }
    }

    private fun seedReminderAndFutureBooking(
        database: AppDatabase,
        clientId: String = "c-1",
        clientName: String = "Caio Prado",
        appointmentId: String = "a-1",
        reminderId: String? = "r-1",
        futureStart: Long = System.currentTimeMillis() + 2L * 86_400_000L,
    ) {
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            database.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            database.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            database.dao().saveClient(ClientEntity(clientId, clientName, "34994445566"))
            database.dao().insertAppointment(
                AppointmentEntity(
                    id = appointmentId,
                    clientId = clientId,
                    professionalId = "p1",
                    serviceId = "s1",
                    startsAtEpochMs = futureStart,
                    endsAtEpochMs = futureStart + 1_800_000L,
                    status = "CONFIRMED",
                ),
            )
            if (reminderId != null) {
                database.dao().insertReminder(
                    ReminderEntity(
                        id = reminderId,
                        appointmentId = appointmentId,
                        dueAtEpochMs = futureStart - 30 * 60_000L,
                        status = "PENDING",
                        requestKey = "req-$reminderId",
                    ),
                )
            }
        }
    }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 160) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(description, condition())
    }

    private fun dialogTexts(): List<String> =
        roots().last().walk().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }.toList()

    @Test(timeout = 30_000)
    fun `unmounting history panel returns success message to host runner`() {
        val database = openInMemoryDb()
        seedReminderAndFutureBooking(database, reminderId = "r-unmount-ok")

        var showPanel by mutableStateOf(true)
        var hostBusy by mutableStateOf(false)
        val returnedToHost = CopyOnWriteArrayList<Result<String>>()
        val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hostRunner: (suspend () -> String) -> Unit = { block ->
            hostBusy = true
            hostScope.launch {
                try {
                    val outcome = try {
                        Result.success(withContext(Dispatchers.IO) { block() })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }
                    returnedToHost.add(outcome)
                } finally {
                    hostBusy = false
                }
            }
        }

        try {
            mostrar {
                if (showPanel) {
                    ScreenColumn {
                        OperationsHistoryPanel(
                            db = database,
                            hostBusy = hostBusy,
                            hostExecute = hostRunner,
                        )
                    }
                }
            }
            awaitCondition("painel carregou lembrete pendente") {
                texts().containsAll(listOf("Caio Prado", "Feito"))
            }

            // 1) Feito desmontado antes do fim da gravação devolve o texto de sucesso (não "").
            val holdDone = CountDownLatch(1)
            val holdingDone = CountDownLatch(1)
            val doneBlocker = thread {
                database.runInTransaction {
                    holdingDone.countDown()
                    assertTrue("trava de Feito expirou", holdDone.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue(holdingDone.await(10, TimeUnit.SECONDS))
                clicar("Feito")
                Thread.sleep(100)
                showPanel = false
                settle()
                naoMostra("Lembretes e histórico")
            } finally {
                holdDone.countDown()
                doneBlocker.join(10_000)
            }

            awaitCondition("host deve receber mensagem de sucesso após desmontagem") {
                returnedToHost.size == 1
            }
            assertEquals("Lembrete marcado como feito.", returnedToHost[0].getOrThrow())

            // 2) Criar lembrete desmontado antes do fim da gravação também devolve sucesso (não "").
            showPanel = true
            settle()
            awaitCondition("painel remontado pronto para criar lembrete") {
                texts().containsAll(listOf("Escolher horário", "Criar lembrete"))
            }
            clicar("Escolher horário")
            awaitCondition("diálogo de horário abriu") { roots().size == 2 && dialogTexts().contains("Caio Prado") }
            clicar("Caio Prado")
            awaitCondition("horário escolhido exibido") { texts().contains("Horário escolhido") }

            val holdCreate = CountDownLatch(1)
            val holdingCreate = CountDownLatch(1)
            val createBlocker = thread {
                database.runInTransaction {
                    holdingCreate.countDown()
                    assertTrue("trava de Criar expirou", holdCreate.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue(holdingCreate.await(10, TimeUnit.SECONDS))
                clicar("Criar lembrete")
                Thread.sleep(100)
                showPanel = false
                settle()
                naoMostra("Lembretes e histórico")
            } finally {
                holdCreate.countDown()
                createBlocker.join(10_000)
            }

            awaitCondition("host deve receber sucesso da criação após desmontagem") {
                returnedToHost.size == 2
            }
            assertEquals("Lembrete criado. Ele aparece nesta tela.", returnedToHost[1].getOrThrow())
        } finally {
            hostScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `pressing back during reminder save is blocked and finishes on history screen`() {
        val database = openInMemoryDb()
        seedReminderAndFutureBooking(database, reminderId = "r-back-ok")

        val launched = mostrar {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)),
            )
        }
        awaitCondition("tela Histórico carregou no OperationalApp") {
            texts().containsAll(listOf("Lembretes e histórico", "Caio Prado", "Feito"))
        }

        val holdDone = CountDownLatch(1)
        val holdingDone = CountDownLatch(1)
        val blocker = thread {
            database.runInTransaction {
                holdingDone.countDown()
                assertTrue("trava do banco expirou", holdDone.await(15, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(holdingDone.await(10, TimeUnit.SECONDS))
            clicar("Feito")
            Thread.sleep(100)
            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            mostra("Lembretes e histórico")
            naoMostra("Para o robô funcionar")
        } finally {
            holdDone.countDown()
            blocker.join(10_000)
        }

        awaitCondition("gravação termina e aviso aparece mantendo tela Histórico") {
            runBlocking { database.dao().reminder("r-back-ok")?.status } == "DONE" &&
                texts().contains("Lembrete marcado como feito.")
        }
    }

    @Test(timeout = 30_000)
    fun `unmounting history panel propagates FeedbackNotice error to host runner`() {
        val database = openInMemoryDb()
        seedReminderAndFutureBooking(database, reminderId = "r-unmount-err")

        var showPanel by mutableStateOf(true)
        var hostBusy by mutableStateOf(false)
        val returnedToHost = CopyOnWriteArrayList<Result<String>>()
        val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hostRunner: (suspend () -> String) -> Unit = { block ->
            hostBusy = true
            hostScope.launch {
                try {
                    val outcome = try {
                        Result.success(withContext(Dispatchers.IO) { block() })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }
                    returnedToHost.add(outcome)
                } finally {
                    hostBusy = false
                }
            }
        }

        try {
            mostrar {
                if (showPanel) {
                    ScreenColumn {
                        OperationsHistoryPanel(
                            db = database,
                            hostBusy = hostBusy,
                            hostExecute = hostRunner,
                        )
                    }
                }
            }
            awaitCondition("painel carregou lembrete para erro") {
                texts().containsAll(listOf("Caio Prado", "Feito"))
            }

            val holdChanged = CountDownLatch(1)
            val holdingChanged = CountDownLatch(1)
            val blocker = thread {
                database.runInTransaction {
                    database.openHelper.writableDatabase.execSQL(
                        "UPDATE reminders SET status = 'CANCELLED' WHERE id = 'r-unmount-err'",
                    )
                    holdingChanged.countDown()
                    assertTrue("trava de erro expirou", holdChanged.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue(holdingChanged.await(10, TimeUnit.SECONDS))
                clicar("Feito")
                Thread.sleep(100)
                showPanel = false
                settle()
                naoMostra("Lembretes e histórico")
            } finally {
                holdChanged.countDown()
                blocker.join(10_000)
            }

            awaitCondition("host deve receber FeedbackNotice após desmontagem") {
                returnedToHost.size == 1
            }
            val failure = returnedToHost[0].exceptionOrNull()
            assertTrue("esperava FeedbackNotice; veio ${returnedToHost[0]}", failure is FeedbackNotice)
            assertEquals("Esse lembrete já mudou de estado.", failure?.message)
        } finally {
            hostScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `pressing back during failing reminder action is blocked and shows error inline`() {
        val database = openInMemoryDb()
        seedReminderAndFutureBooking(database, reminderId = "r-back-err")

        val launched = mostrar {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)),
            )
        }
        awaitCondition("tela Histórico carregou no OperationalApp") {
            texts().containsAll(listOf("Lembretes e histórico", "Caio Prado", "Feito"))
        }

        val holdChanged = CountDownLatch(1)
        val holdingChanged = CountDownLatch(1)
        val blocker = thread {
            database.runInTransaction {
                database.openHelper.writableDatabase.execSQL(
                    "UPDATE reminders SET status = 'CANCELLED' WHERE id = 'r-back-err'",
                )
                holdingChanged.countDown()
                assertTrue("trava de erro expirou", holdChanged.await(15, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(holdingChanged.await(10, TimeUnit.SECONDS))
            clicar("Feito")
            Thread.sleep(100)
            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            mostra("Lembretes e histórico")
            naoMostra("Para o robô funcionar")
        } finally {
            holdChanged.countDown()
            blocker.join(10_000)
        }

        awaitCondition("aviso aparece na tela Histórico após erro em segundo plano") {
            texts().contains("Esse lembrete já mudou de estado.")
        }
    }

    @Test(timeout = 30_000)
    fun `mounted history panel keeps inline feedback and returns empty to host`() {
        val database = openInMemoryDb()
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        seedReminderAndFutureBooking(
            database = database,
            clientName = "Lucas Neves",
            reminderId = "r-inline-ok",
            futureStart = futureStart,
        )
        val stalePending = ReminderEntity(
            id = "r-inline-stale",
            appointmentId = "a-1",
            dueAtEpochMs = futureStart - 45 * 60_000L,
            status = "PENDING",
            requestKey = "req-inline-stale",
        )
        val displayRemindersFlow = MutableStateFlow(
            runBlocking { database.dao().displayReminders().first() },
        )
        val flows = HistoryDataFlows(
            appointments = { database.dao().appointments() },
            displayReminders = { displayRemindersFlow },
            auditEvents = { database.dao().auditEvents() },
            clients = { database.dao().clients() },
            settings = { database.dao().settings() },
        )

        var hostBusy by mutableStateOf(false)
        val returnedToHost = CopyOnWriteArrayList<Result<String>>()
        val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hostRunner: (suspend () -> String) -> Unit = { block ->
            hostBusy = true
            hostScope.launch {
                try {
                    val outcome = try {
                        Result.success(withContext(Dispatchers.IO) { block() })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }
                    returnedToHost.add(outcome)
                } finally {
                    hostBusy = false
                }
            }
        }

        try {
            mostrar {
                ScreenColumn {
                    OperationsHistoryPanel(
                        db = database,
                        dataFlows = flows,
                        hostBusy = hostBusy,
                        hostExecute = hostRunner,
                    )
                }
            }
            awaitCondition("painel montado carregou lembretes") {
                texts().containsAll(listOf("Lucas Neves", "Feito"))
            }

            // 1) Sucesso montado: mostra aviso inline e devolve "" ao host.
            clicar("Feito")
            awaitCondition("sucesso inline apareceu") {
                returnedToHost.size == 1 && texts().contains("Lembrete marcado como feito.")
            }
            assertEquals("", returnedToHost[0].getOrThrow())

            // 2) Erro montado (lembrete obsoleto inexistente no banco): mostra aviso inline e devolve "" ao host.
            displayRemindersFlow.value = emptyList()
            settle()
            awaitCondition("lista esvaziou") { !texts().contains("Feito") }
            displayRemindersFlow.value = listOf(stalePending)
            settle()
            awaitCondition("cartão obsoleto visível") { texts().contains("Feito") }
            clicar("Feito")
            awaitCondition("erro inline apareceu") {
                returnedToHost.size == 2 && texts().contains("Esse lembrete já mudou de estado.")
            }
            assertEquals("", returnedToHost[1].getOrThrow())
        } finally {
            hostScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `empty bookings inside open BookingPickerDialog shows empty state text`() {
        val database = openInMemoryDb()
        val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
        val booking = AppointmentEntity(
            id = "a-picker",
            clientId = "c-picker",
            professionalId = "p1",
            serviceId = "s1",
            startsAtEpochMs = futureStart,
            endsAtEpochMs = futureStart + 1_800_000L,
            status = "CONFIRMED",
        )
        val appointmentsFlow = MutableStateFlow(listOf(booking))
        val remindersFlow = MutableStateFlow(emptyList<ReminderEntity>())
        val auditFlow = MutableStateFlow(emptyList<AuditEventEntity>())
        val clientsFlow = MutableStateFlow(listOf(ClientEntity("c-picker", "Marina Costa", "34991112233")))
        val settingsFlow = MutableStateFlow<BotSettingsEntity?>(null)
        val flows = HistoryDataFlows(
            appointments = { appointmentsFlow },
            displayReminders = { remindersFlow },
            auditEvents = { auditFlow },
            clients = { clientsFlow },
            settings = { settingsFlow },
        )

        mostrar {
            ScreenColumn {
                OperationsHistoryPanel(db = database, dataFlows = flows)
            }
        }
        awaitCondition("botão Escolher horário pronto") {
            texts().contains("Escolher horário") && clickableWithText("Escolher horário").isEnabled()
        }

        clicar("Escolher horário")
        awaitCondition("diálogo aberto com horário futuro") {
            roots().size == 2 && dialogTexts().contains("Marina Costa")
        }

        appointmentsFlow.value = emptyList()
        settle()

        awaitCondition("diálogo aberto sem horários mostra estado vazio claro") {
            val currentDialogTexts = dialogTexts()
            roots().size == 2 &&
                currentDialogTexts.contains("Escolher horário") &&
                currentDialogTexts.contains("Nenhum horário futuro disponível agora.") &&
                currentDialogTexts.none { it == "Marina Costa" }
        }

        clicar("Fechar")
        settle()
        assertEquals(1, roots().size)
    }
}
