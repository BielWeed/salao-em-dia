package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regressões do lote 0.5.115 (d29230e1 #1, #2, #3, #4a e #5):
 * - AgendaScreen exige `storeZoneLoaded` no botão do calendário, no `AgendaDatePickerDialog` e no `NovoAgendamentoFab`,
 *   e usa `Dispatchers.Main.immediate` no `delay` do relógio para avançar com `ShadowLooper.idleFor`.
 * - ClientesScreen usa `Dispatchers.Main.immediate` + `while (!relogioCongelado)` no relógio, exige
 *   `storeZoneLoaded && data.appointmentsLoaded` antes de exibir datas/horários e desabilita `LinhaAtalho` com `host.busy`.
 * - BarbeariaScreen guarda `onDismissRequest` e `Cancelar` com `isBarbeariaBusy` / `executionState.busy` nos diálogos
 *   "Desativar serviço?" e "Desativar profissional?".
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class ScreensBusyAndZone05115Test : ClientesHarness() {
    private val saoPaulo: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val rioBranco: ZoneId = ZoneId.of("America/Rio_Branco")
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var testScope: CoroutineScope? = null

    @Before
    fun setUp() {
        agendaNowEpochMs = System::currentTimeMillis
        clientesNowEpochMs = System::currentTimeMillis
        barbeariaNowEpochMs = System::currentTimeMillis
    }

    @After
    fun tearDown() {
        testScope?.cancel()
        testScope = null
        fechaHarness()
        agendaNowEpochMs = System::currentTimeMillis
        clientesNowEpochMs = System::currentTimeMillis
        barbeariaNowEpochMs = System::currentTimeMillis
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun epochAt(date: LocalDate, hour: Int, minute: Int, second: Int = 0, zone: ZoneId = saoPaulo): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute, second)).atZone(zone).toInstant().toEpochMilli()

    private fun robotLigado(): RobotStatus = RobotStatus(
        licensed = true,
        notificationPermission = true,
        listenerConnected = true,
        operationalConsent = true,
        paused = false,
    )

    private fun baseData(
        zone: ZoneId = saoPaulo,
        services: List<ServiceEntity> = emptyList(),
        professionals: List<ProfessionalEntity> = emptyList(),
        professionalServices: List<ProfessionalServiceEntity> = emptyList(),
        clients: List<ClientEntity> = emptyList(),
        appointments: List<AppointmentEntity> = emptyList(),
        messagingBindings: List<MessagingBindingEntity> = emptyList(),
        conversations: List<ConversationSessionEntity> = emptyList(),
        appointmentsLoaded: Boolean = true,
    ): AppData = AppData(
        services = services,
        professionals = professionals,
        clients = clients,
        appointments = appointments,
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = messagingBindings,
        botSettings = null,
        zone = zone,
        appointmentsLoaded = appointmentsLoaded,
        professionalServices = professionalServices,
        conversations = conversations,
    )

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 80) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun calendarButton(): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Escolher outra data")
        } ?: error("botão 'Escolher outra data' não encontrado; descrições=${descriptions()}")

    private fun pressTopDialogBack() {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava diálogo aberto para acionar onDismissRequest", dialog)
        dialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen guards calendar button DatePickerDialog and NovoAgendamentoFab while storeZoneLoaded is false`() {
        // 2031-02-04T03:30:00Z = 03/02 22:30 em Rio Branco, mas já 04/02 00:30 no fallback São Paulo.
        val fakeNow = Instant.parse("2031-02-04T03:30:00Z").toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val ana = ProfessionalEntity("p1", "Ana", active = true)
        var storeZoneLoadedState by mutableStateOf(false)
        var dataState by mutableStateOf(baseData(zone = saoPaulo, professionals = listOf(ana)))
        val navigated = mutableListOf<Destination>()

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                AgendaScreen(
                    db = database,
                    data = dataState,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = { navigated += it },
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        val calBusy = calendarButton()
        val fabBusy = clickableWithText("Novo agendamento")
        assertFalse("botão do calendário deve ficar desabilitado com storeZoneLoaded=false", calBusy.isEnabled())
        assertFalse("NovoAgendamentoFab deve ficar desabilitado com storeZoneLoaded=false", fabBusy.isEnabled())

        invokeOnClickDirectly(calBusy)
        invokeOnClickDirectly(fabBusy)
        naoMostra("Selecione a data", "Selecionar")
        assertTrue("não pode navegar com storeZoneLoaded=false; veio: $navigated", navigated.isEmpty())

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        val calReady = calendarButton()
        val fabReady = clickableWithText("Novo agendamento")
        assertTrue("botão do calendário deve habilitar após storeZoneLoaded=true", calReady.isEnabled())
        assertTrue("NovoAgendamentoFab deve habilitar após storeZoneLoaded=true", fabReady.isEnabled())

        tocar(calReady, "Escolher outra data")
        mostra("Selecione a data", "Selecionar")

        // Quadro de rotação com fuso pendente esconde o DatePickerDialog sem descartar showDatePicker.
        storeZoneLoadedState = false
        dataState = dataState.copy(zone = saoPaulo)
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Selecione a data", "Selecionar")

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()
        mostra("Selecione a data", "Selecionar")
        clicar("Cancelar")
        naoMostra("Selecione a data", "Selecionar")

        clicar("Novo agendamento")
        assertEquals(
            listOf<Destination>(Destination.NovoAgendamento(date = "2031-02-03", professionalId = "p1")),
            navigated,
        )
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen clock loop advances with ShadowLooper idleFor across midnight`() {
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = monday.plusDays(1)
        var fakeNow = epochAt(monday, 23, 59, 50, saoPaulo)
        agendaNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val ana = ProfessionalEntity("p1", "Ana", active = true)
        val joao = ClientEntity("c1", "João", "34991110001")
        val maria = ClientEntity("c2", "Maria", "34991110002")
        val mondayStart = epochAt(monday, 10, 0, zone = saoPaulo)
        val tuesdayStart = epochAt(tuesday, 10, 0, zone = saoPaulo)
        val data = baseData(
            zone = saoPaulo,
            services = listOf(corte),
            professionals = listOf(ana),
            professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
            clients = listOf(joao, maria),
            appointments = listOf(
                AppointmentEntity("a1", joao.id, ana.id, corte.id, mondayStart, mondayStart + 1_800_000L, "CONFIRMED", 3_500L),
                AppointmentEntity("a2", maria.id, ana.id, corte.id, tuesdayStart, tuesdayStart + 1_800_000L, "CONFIRMED", 3_500L),
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                AgendaScreen(
                    db = database,
                    data = data,
                    host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                )
            }
        }

        mostraUnmerged("João")
        naoMostraUnmerged("Maria")

        fakeNow = epochAt(tuesday, 0, 0, 20, saoPaulo)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        settle()

        mostraUnmerged("Maria")
        naoMostraUnmerged("João")
    }

    @Test(timeout = 30_000)
    fun `ClientesTela clock loop advances across midnight and short pause expiry with ShadowLooper idleFor`() {
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = monday.plusDays(1)
        var fakeNow = epochAt(monday, 23, 59, 50, saoPaulo)
        clientesNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val maria = ClientEntity("c1", "Maria", "34991234567")
        val bruno = ClientEntity("c2", "Bruno", "34991234568")
        val corteStart = epochAt(tuesday, 12, 0, zone = saoPaulo)
        val data = baseData(
            zone = saoPaulo,
            clients = listOf(maria, bruno),
            appointments = listOf(
                AppointmentEntity("a1", maria.id, "p1", "s1", corteStart, corteStart + 1_800_000L, "CONFIRMED", 3_500L),
            ),
            messagingBindings = listOf(
                MessagingBindingEntity(
                    conversationId = "wa:" + "b".repeat(64),
                    displayLabel = "Bruno",
                    clientId = bruno.id,
                    paused = true,
                    lastSeenAt = fakeNow,
                    pausedAt = epochAt(monday, 23, 0, 0, saoPaulo),
                    blocked = false,
                ),
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                ClientesTela(
                    db = database,
                    data = data,
                    host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                    robot = robotLigado(),
                )
            }
        }

        mostraUnmerged("Maria", "Amanhã, 12:00", "Bruno", "Com você · volta 00:00")

        // 1) Expiração curta de pausa (10 s) acorda pelo Looper sem pause/resume.
        fakeNow = epochAt(tuesday, 0, 0, 1, saoPaulo)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        settle()

        mostraUnmerged("Maria", "Hoje, 12:00", "Bruno")
        naoMostraUnmerged("Amanhã, 12:00", "Com você · volta 00:00")
    }

    @Test(timeout = 30_000)
    fun `ClientesTela clock loop backs off to 30s on clock step back and self-recovers when clock advances`() {
        val monday = LocalDate.of(2031, 2, 3)
        val tuesday = monday.plusDays(1)
        var fakeNow = epochAt(monday, 23, 59, 50, saoPaulo)
        val reads = AtomicInteger(0)
        clientesNowEpochMs = {
            reads.incrementAndGet()
            fakeNow
        }
        val database = openInMemoryDb()
        val bruno = ClientEntity("c2", "Bruno", "34991234568")
        val data = baseData(
            zone = saoPaulo,
            clients = listOf(bruno),
            messagingBindings = listOf(
                MessagingBindingEntity(
                    conversationId = "wa:" + "b".repeat(64),
                    displayLabel = "Bruno",
                    clientId = bruno.id,
                    paused = true,
                    lastSeenAt = fakeNow,
                    pausedAt = epochAt(monday, 23, 0, 0, saoPaulo),
                    blocked = false,
                ),
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                ClientesTela(
                    db = database,
                    data = data,
                    host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                    robot = robotLigado(),
                )
            }
        }

        mostraUnmerged("Bruno", "Com você · volta 00:00")

        // Simula recuo de relógio (NTP/NITZ) durante a espera curta de 10 s até 00:00:00.
        fakeNow = epochAt(monday, 23, 59, 45, saoPaulo)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        settle()
        val readsAposBackoff = reads.get()

        // Sem backoff para 30 s, a próxima tentativa curta de 15 s dispararia dentro desta janela de 20 s.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        settle()
        assertEquals(
            "durante backoff para CLOCK_REFRESH_MS (30 s) não deve haver tick extra em 20 s",
            readsAposBackoff,
            reads.get(),
        )
        mostraUnmerged("Bruno", "Com você · volta 00:00")

        // Relógio volta a avançar além do fim da pausa: apenas 1 tick (depois + antes) retoma e expira o selo.
        fakeNow = epochAt(tuesday, 0, 0, 1, saoPaulo)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        settle()
        assertEquals(
            "ao voltar a avançar deve executar exatamente 1 tick de recuperação (depois + antes)",
            readsAposBackoff + 2,
            reads.get(),
        )
        mostraUnmerged("Bruno")
        naoMostraUnmerged("Com você · volta 00:00")
    }

    @Test(timeout = 30_000)
    fun `ClientesTela hides fallback dates and waiting return time until storeZoneLoaded and appointmentsLoaded`() {
        // 2031-02-04T03:30:00Z = 03/02 22:30 em Rio Branco, 04/02 00:30 no fallback São Paulo.
        val fakeNow = Instant.parse("2031-02-04T03:30:00Z").toEpochMilli()
        clientesNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val maria = ClientEntity("c1", "Maria Souza", "34991234567")
        val jose = ClientEntity("c2", "José Lima", "34998765432")
        val chatJose = "wa:" + "a".repeat(64)
        val apptStart = Instant.parse("2031-02-04T04:00:00Z").toEpochMilli()
        val pausedAt = Instant.parse("2031-02-04T03:00:00Z").toEpochMilli()
        val askedAt = Instant.parse("2031-02-04T02:50:00Z").toEpochMilli()

        var storeZoneLoadedState by mutableStateOf(false)
        var dataState by mutableStateOf(
            baseData(
                zone = saoPaulo,
                clients = listOf(maria, jose),
                appointments = listOf(
                    AppointmentEntity("a1", maria.id, "p1", "s1", apptStart, apptStart + 1_800_000L, "CONFIRMED", 3_500L),
                ),
                messagingBindings = listOf(
                    MessagingBindingEntity(
                        conversationId = chatJose,
                        displayLabel = "José Lima",
                        clientId = jose.id,
                        paused = true,
                        lastSeenAt = fakeNow,
                        pausedAt = pausedAt,
                        blocked = false,
                    ),
                ),
                conversations = listOf(
                    ConversationSessionEntity(chatJose, jose.id, "HUMAN", null, null, null, null, false, askedAt, "k-jose"),
                ),
                appointmentsLoaded = true,
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                ClientesTela(
                    db = database,
                    data = dataState,
                    host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                    robot = robotLigado(),
                )
            }
        }

        mostra("Carregando…")
        naoMostraUnmerged(
            "Maria Souza",
            "José Lima",
            "Hoje, 01:00",
            "Amanhã, 01:00",
            "Hoje, 23:00",
            "Você respondeu · volta às 01:00",
            "Você respondeu · volta às 23:00",
        )

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco, appointmentsLoaded = false)
        Snapshot.sendApplyNotifications()
        settle()

        mostra("Carregando…")
        naoMostraUnmerged("Maria Souza", "José Lima", "Ainda não veio", "Hoje, 23:00")

        dataState = dataState.copy(appointmentsLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()

        mostraUnmerged("Maria Souza", "Hoje, 23:00", "José Lima", "Você respondeu · volta às 23:00")
        naoMostra("Carregando…")
        naoMostraUnmerged("Hoje, 01:00", "Você respondeu · volta às 01:00")
    }

    @Test(timeout = 30_000)
    fun `ClientesTela disables LinhaAtalho while host busy and reenables when idle`() {
        val day = LocalDate.of(2031, 2, 3)
        val fakeNow = epochAt(day, 9, 10, zone = saoPaulo)
        clientesNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val andre = ClientEntity("c1", "André Souza", "34998112020")
        val data = baseData(
            zone = saoPaulo,
            clients = listOf(andre),
            messagingBindings = listOf(
                MessagingBindingEntity("e1", "+55 34 99877-1203", null, false, epochAt(day, 9, 5, zone = saoPaulo)),
                MessagingBindingEntity("e2", "+55 34 99102-7744", null, false, epochAt(day, 9, 1, zone = saoPaulo)),
                MessagingBindingEntity("e3", "Thiago", null, false, epochAt(day, 8, 40, zone = saoPaulo)),
            ),
        )
        var busy by mutableStateOf(true)

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                ClientesTela(
                    db = database,
                    data = data,
                    host = ScreenHost(busy = busy, execute = {}, navigate = {}, onOpenAppointment = {}),
                    robot = robotLigado(),
                )
            }
        }

        val expandBusy = clickableWithText("Ver todos que escreveram (3)")
        assertFalse("LinhaAtalho deve desabilitar com host.busy=true", expandBusy.isEnabled())
        invokeOnClickDirectly(expandBusy)
        mostra("Ver todos que escreveram (3)")
        naoMostra("Mostrar menos")
        naoMostraUnmerged("Thiago")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val expandIdle = clickableWithText("Ver todos que escreveram (3)")
        assertTrue("LinhaAtalho deve habilitar com host.busy=false", expandIdle.isEnabled())
        tocar(expandIdle, "Ver todos que escreveram (3)")
        mostra("Mostrar menos")
        mostraUnmerged("Thiago")

        busy = true
        Snapshot.sendApplyNotifications()
        settle()

        val foldBusy = clickableWithText("Mostrar menos")
        assertFalse("Mostrar menos deve desabilitar com host.busy=true", foldBusy.isEnabled())
        invokeOnClickDirectly(foldBusy)
        mostra("Mostrar menos")
        mostraUnmerged("Thiago")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        clicar("Mostrar menos")
        mostra("Ver todos que escreveram (3)")
        naoMostra("Mostrar menos")
        naoMostraUnmerged("Thiago")
    }

    @Test(timeout = 30_000)
    fun `ClientesTela default esperarAviso dismisses undo banner with ShadowLooper idleFor`() {
        val day = LocalDate.of(2031, 2, 3)
        val fakeNow = epochAt(day, 9, 10, zone = saoPaulo)
        clientesNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val bruno = ClientEntity("c2", "Bruno Lima", "34991234568")
        val binding = MessagingBindingEntity(
            conversationId = "wa:" + "b".repeat(64),
            displayLabel = "Bruno Lima",
            clientId = bruno.id,
            paused = false,
            lastSeenAt = fakeNow,
            blocked = false,
        )
        runBlocking {
            database.dao().saveClient(bruno)
            database.dao().saveMessagingBinding(binding)
        }
        val executionState = OperationalExecutionState()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val data = baseData(
            zone = saoPaulo,
            clients = listOf(bruno),
            messagingBindings = listOf(binding),
        )

        mostrar {
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(Any(), message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(
                LocalStoreZoneLoaded provides true,
                LocalOperationalExecutionState provides executionState,
            ) {
                ClientesTela(
                    db = database,
                    data = data,
                    host = ScreenHost(
                        busy = executionState.busy,
                        execute = runExecute,
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    robot = robotLigado(),
                )
            }
        }

        clicarLinha("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        awaitCondition("esperava faixa Bruno Lima bloqueado. com Desfazer") {
            !executionState.busy &&
                !executionState.inFlight.get() &&
                texts().any { it == "Bruno Lima bloqueado." } &&
                texts().any { it == "Desfazer" }
        }

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        settle()
        mostra("Bruno Lima bloqueado.", "Desfazer")

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        settle()
        naoMostra("Bruno Lima bloqueado.", "Desfazer")
        mostra("Novo cliente")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen deactivate dialogs guard Cancelar and onDismissRequest while busy or inFlight`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = epochAt(day, 8, 0, zone = saoPaulo)
        barbeariaNowEpochMs = { fakeNow }
        val database = openInMemoryDb()
        val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val rafael = ProfessionalEntity("p1", "Rafael", active = true)
        val link = ProfessionalServiceEntity("p1", "s1")
        val client = ClientEntity("c1", "Bruno Lima", "34991234567")
        val appt = AppointmentEntity("a1", client.id, rafael.id, corte.id, fakeNow + 3_600_000L, fakeNow + 5_400_000L, "CONFIRMED", 3_500L)
        runBlocking {
            database.dao().saveServices(listOf(corte))
            database.dao().saveProfessionals(listOf(rafael))
            database.dao().saveProfessionalServices(listOf(link))
            database.dao().saveClient(client)
            database.dao().insertAppointment(appt)
        }
        val executionState = OperationalExecutionState()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val data = baseData(
            zone = saoPaulo,
            services = listOf(corte),
            professionals = listOf(rafael),
            professionalServices = listOf(link),
            clients = listOf(client),
            appointments = listOf(appt),
        )

        mostrar {
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(Any(), message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = data,
                    // Mantém host.busy = false propositalmente para isolar as guardas de executionState.busy e inFlight.
                    host = ScreenHost(busy = false, execute = runExecute, navigate = {}, onOpenAppointment = {}),
                )
            }
        }

        // 1) "Desativar serviço?"
        clicar("Corte")
        clicar("Serviço ativo")
        awaitCondition("esperava diálogo Desativar serviço?") {
            texts().any { it == "Desativar serviço?" } && !executionState.busy && !executionState.inFlight.get()
        }

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        val cancelServiceBusy = clickableWithText("Cancelar")
        assertFalse("Cancelar de Desativar serviço? deve desabilitar com executionState.busy=true", cancelServiceBusy.isEnabled())
        invokeOnClickDirectly(cancelServiceBusy)
        pressTopDialogBack()
        mostra("Desativar serviço?", "Editar serviço")

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        pressTopDialogBack()
        mostra("Desativar serviço?", "Editar serviço")

        executionState.inFlight.set(false)
        clicar("Cancelar")
        naoMostra("Desativar serviço?")
        clicar("Cancelar")
        naoMostra("Editar serviço")

        // 2) "Desativar profissional?"
        clicar("Rafael")
        clicar("Aceita novas reservas")
        awaitCondition("esperava diálogo Desativar profissional?") {
            texts().any { it == "Desativar profissional?" } && !executionState.busy && !executionState.inFlight.get()
        }

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        val cancelProBusy = clickableWithText("Cancelar")
        assertFalse("Cancelar de Desativar profissional? deve desabilitar com executionState.busy=true", cancelProBusy.isEnabled())
        invokeOnClickDirectly(cancelProBusy)
        pressTopDialogBack()
        mostra("Desativar profissional?", "Aceita novas reservas")

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        pressTopDialogBack()
        mostra("Desativar profissional?", "Aceita novas reservas")

        executionState.inFlight.set(false)
        clicar("Cancelar")
        naoMostra("Desativar profissional?")
    }
}
