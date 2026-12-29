package com.barberflow.app.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de `LocalStoreZoneLoaded` e guards de carregamento (0.5.113) em `AgendaScreen` e `HojeScreen`:
 * - Antes de `bot_settings` emitir o fuso salvo, nenhuma tela exibe horários, datas, vazios falsos
 *   ou prazos calculados no fuso fallback `America/Sao_Paulo`.
 * - `AgendaScreen` não afirma dia vazio enquanto `servicesLoaded` ou `professionalServicesLoaded` forem `false`,
 *   e preserva `selectedDate` ("Amanhã" / "Ir para hoje") na rotação durante a virada de dia em Rio Branco.
 * - `HojeScreen` guarda `SummaryDarkCard`, `Próximos`, `TabHeader`, `TrialBanner` e `paidExpiredMessage`.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class AgendaHojeStoreZoneLoaded05113Test : ClientesHarness() {
    private val saoPaulo: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val rioBranco: ZoneId = ZoneId.of("America/Rio_Branco")
    private val monday: LocalDate = LocalDate.of(2031, 2, 3)
    private val tuesday: LocalDate = LocalDate.of(2031, 2, 4)

    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val corte = ServiceEntity("s1", "Corte", 30, 5_000L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")
    private val andre = ClientEntity("c1", "André Souza", "(68) 99999-0001")
    private val joao = ClientEntity("c2", "João", "(68) 99999-0002")
    private val maria = ClientEntity("c3", "Maria Souza", "(68) 99999-0003")
    private val jornadaSeg = WorkingHoursEntity("w1", "p1", dayOfWeek = 1, startMinute = 9 * 60, endMinute = 18 * 60)

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private val keysDirs = mutableListOf<File>()
    private var storeZoneLoadedState by mutableStateOf(true)

    @Before
    fun preparaAmbiente() {
        ActivationRuntime.resetForTest()
        storeZoneLoadedState = true
        agendaNowEpochMs = System::currentTimeMillis
        hojeNowEpochMs = System::currentTimeMillis
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        agendaNowEpochMs = System::currentTimeMillis
        hojeNowEpochMs = System::currentTimeMillis
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        keysDirs.forEach { it.deleteRecursively() }
        keysDirs.clear()
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun hostIdle(): ScreenHost = ScreenHost(
        busy = false,
        execute = {},
        navigate = {},
        onOpenAppointment = {},
    )

    private fun epochAt(date: LocalDate, hour: Int, minute: Int, zone: ZoneId): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun appDataBase(
        zone: ZoneId = saoPaulo,
        appointmentsLoaded: Boolean = true,
        workingHoursLoaded: Boolean = true,
        timeBlocksLoaded: Boolean = true,
        servicesLoaded: Boolean = true,
        professionalServicesLoaded: Boolean = true,
        clientsLoaded: Boolean = true,
        professionalsLoaded: Boolean = true,
    ): AppData = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        servicesLoaded = servicesLoaded,
        professionalsLoaded = professionalsLoaded,
        clientsLoaded = clientsLoaded,
        appointmentsLoaded = appointmentsLoaded,
        workingHoursLoaded = workingHoursLoaded,
        timeBlocksLoaded = timeBlocksLoaded,
        professionalServicesLoaded = professionalServicesLoaded,
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (tries++ < 200) {
            if (condition()) return
            Thread.sleep(25)
            settle()
        }
        assertTrue("$message; textos=${texts()}", condition())
    }

    private fun configureActivation(
        clock: () -> Instant,
        tokenFactory: (TestKeys, java.util.UUID) -> String,
    ) {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "zone-guard-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = clock,
        )
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(tokenFactory(keys, deviceId)))
        }
        ActivationRuntime.setForTest(controller)
    }

    @Test
    fun `agenda day hides fallback Sao Paulo slots while storeZoneLoaded is false and renders Rio Branco times after load`() {
        // 12:29 em Rio Branco (cutoff 12:30) = 14:29 em São Paulo (cutoff 14:30); agendamento 13:00-13:30 RB = 15:00-15:30 SP.
        val fakeNow = epochAt(monday, 12, 29, rioBranco)
        agendaNowEpochMs = { fakeNow }
        val openedDb = openInMemoryDb()
        val startMs = epochAt(monday, 13, 0, rioBranco)
        val appointment = AppointmentEntity("a1", andre.id, ana.id, corte.id, startMs, startMs + 1_800_000L, "CONFIRMED")
        val baseData = appDataBase(zone = saoPaulo).copy(
            services = listOf(corte),
            professionals = listOf(ana),
            professionalServices = listOf(vinculoAnaCorte),
            clients = listOf(andre),
            appointments = listOf(appointment),
            workingHours = listOf(jornadaSeg),
        )
        storeZoneLoadedState = false
        var dataState by mutableStateOf(baseData)

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                AgendaScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        mostra("Carregando…")
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        naoMostra("Nenhum agendamento neste dia.", "FEVEREIRO DE 2031")
        assertTrue(
            "não deve vazar 'André Souza' enquanto storeZoneLoaded=false; descrições=${descriptions()}",
            descriptions().none { "André Souza" in it },
        )
        assertTrue(
            "não deve vazar horários do fuso fallback enquanto storeZoneLoaded=false; textos=${texts()}",
            texts().none { "14:30" in it || "15:00" in it || "15:30" in it || "12:30" in it || "13:00" in it || "13:30" in it },
        )

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        mostra("FEVEREIRO DE 2031", "12:30", "13:00", "13:30")
        assertTrue(
            "esperava 'André Souza' em descriptions(); descrições=${descriptions()}",
            descriptions().any { "André Souza" in it },
        )
        naoMostra("Carregando…", "Nenhum agendamento neste dia.")
        assertTrue(
            "não deve vazar 14:30/15:00/15:30 após carregar America/Rio_Branco; textos=${texts()}",
            texts().none { "14:30" in it || "15:00" in it || "15:30" in it },
        )
    }

    @Test
    fun `agenda day shows carregando while servicesLoaded or professionalServicesLoaded are false even without appointments`() {
        val fakeNow = epochAt(monday, 12, 29, rioBranco)
        agendaNowEpochMs = { fakeNow }
        val openedDb = openInMemoryDb()
        storeZoneLoadedState = true
        var dataState by mutableStateOf(
            appDataBase(
                zone = rioBranco,
                appointmentsLoaded = true,
                workingHoursLoaded = true,
                timeBlocksLoaded = true,
                servicesLoaded = false,
                professionalServicesLoaded = false,
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                AgendaScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        mostra("Carregando…")
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        naoMostra("Nenhum agendamento neste dia.")

        dataState = dataState.copy(servicesLoaded = true, professionalServicesLoaded = false)
        Snapshot.sendApplyNotifications()
        settle()
        mostra("Carregando…")
        naoMostra("Nenhum agendamento neste dia.")

        dataState = dataState.copy(servicesLoaded = false, professionalServicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        mostra("Carregando…")
        naoMostra("Nenhum agendamento neste dia.")

        dataState = dataState.copy(servicesLoaded = true, professionalServicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        mostra("Nenhum agendamento neste dia.")
        naoMostra("Carregando…")
    }

    @Test
    fun `agenda preserves tomorrow selectedDate and Ir para hoje when storeZoneLoaded toggles false to true across midnight rollover`() {
        // 2031-02-04T03:30:00Z = 03/02 22:30 em Rio Branco, mas já 04/02 00:30 no fallback São Paulo.
        val fakeNow = Instant.parse("2031-02-04T03:30:00Z").toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        val openedDb = openInMemoryDb()
        val mondayStart = epochAt(monday, 10, 0, rioBranco)
        val tuesdayStart = epochAt(tuesday, 11, 0, rioBranco)
        val initialData = appDataBase(zone = rioBranco).copy(
            services = listOf(corte),
            professionals = listOf(ana),
            professionalServices = listOf(vinculoAnaCorte),
            clients = listOf(joao, maria),
            appointments = listOf(
                AppointmentEntity("a-mon", joao.id, ana.id, corte.id, mondayStart, mondayStart + 1_800_000L, "CONFIRMED"),
                AppointmentEntity("a-tue", maria.id, ana.id, corte.id, tuesdayStart, tuesdayStart + 1_800_000L, "CONFIRMED"),
            ),
        )
        storeZoneLoadedState = true
        var dataState by mutableStateOf(initialData)

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                AgendaScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        assertTrue(
            "esperava 'João' em descriptions(); descrições=${descriptions()}",
            descriptions().any { "João" in it },
        )
        naoMostra("Ir para hoje")
        assertTrue(
            "não esperava 'Maria Souza' em descriptions(); descrições=${descriptions()}",
            descriptions().none { "Maria Souza" in it },
        )

        val day4Chip = allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it == "Ter, dia 4" || it.startsWith("Ter, dia 4, ") }
        } ?: error("chip 'Ter, dia 4' não encontrado; descrições=${descriptions()}")
        tocar(day4Chip, "Ter, dia 4")

        mostra("Amanhã, 4 de fev", "Ir para hoje")
        assertTrue(
            "esperava 'Maria Souza' em descriptions(); descrições=${descriptions()}",
            descriptions().any { "Maria Souza" in it },
        )
        assertTrue(
            "não esperava 'João' em descriptions(); descrições=${descriptions()}",
            descriptions().none { "João" in it },
        )

        // Simula rotação: no primeiro quadro pós-giro o fuso ainda não chegou (fallback São Paulo, onde já é 04/02).
        storeZoneLoadedState = false
        dataState = dataState.copy(zone = saoPaulo)
        recriar()

        mostra("Carregando…")
        naoMostra("Ir para hoje", "Nenhum agendamento neste dia.")
        assertTrue(
            "não esperava 'Maria Souza' ou 'João' enquanto storeZoneLoaded=false; descrições=${descriptions()}",
            descriptions().none { "Maria Souza" in it || "João" in it },
        )

        // Fuso de Rio Branco chega: Amanhã (04/02) e "Ir para hoje" precisam continuar preservados.
        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        mostra("Amanhã, 4 de fev", "Ir para hoje")
        assertTrue(
            "esperava 'Maria Souza' em descriptions(); descrições=${descriptions()}",
            descriptions().any { "Maria Souza" in it },
        )
        naoMostra("Carregando…")
        assertTrue(
            "não esperava 'João' em descriptions(); descrições=${descriptions()}",
            descriptions().none { "João" in it },
        )
    }

    @Test
    fun `agenda week shows carregando and hides fallback week range and appointments while storeZoneLoaded is false`() {
        val fakeNow = Instant.parse("2031-02-04T03:30:00Z").toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        val openedDb = openInMemoryDb()
        val mondayNight = epochAt(monday, 22, 0, rioBranco)
        val appointment = AppointmentEntity("a1", andre.id, ana.id, corte.id, mondayNight, mondayNight + 1_800_000L, "CONFIRMED")
        storeZoneLoadedState = false
        var dataState by mutableStateOf(
            appDataBase(zone = saoPaulo).copy(
                services = listOf(corte),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                clients = listOf(andre),
                appointments = listOf(appointment),
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                AgendaScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        clicar("Semana")
        mostra("Carregando…")
        naoMostra("Nenhum agendamento nesta semana.", "Semana de 3 a 9 de fev", "HOJE, 3 DE FEV", "AMANHÃ, 4 DE FEV")
        assertTrue(
            "não deve vazar 'André Souza' enquanto storeZoneLoaded=false; descrições=${descriptions()}",
            descriptions().none { "André Souza" in it },
        )

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        mostra("Semana de 3 a 9 de fev", "HOJE, 3 DE FEV")
        assertTrue(
            "esperava 'André Souza' em descriptions(); descrições=${descriptions()}",
            descriptions().any { "André Souza" in it },
        )
        naoMostra("Carregando…", "Nenhum agendamento nesta semana.")
    }

    @Test
    fun `hoje screen hides fallback header, summary, upcoming and paid expiration date while storeZoneLoaded is false`() {
        // 2031-02-04T03:30:00Z = 03/02 22:30 (segunda, Boa noite) em RB e 04/02 00:30 (terça, Bom dia) em SP.
        // Plano vencido em 2031-02-03T03:59:59Z = 02/02 22:59 em RB ("02/02") e 03/02 00:59 em SP ("03/02").
        val fakeNowInstant = Instant.parse("2031-02-04T03:30:00Z")
        var activationClock = Instant.parse("2031-01-15T12:00:00Z")
        configureActivation(
            clock = { activationClock },
            tokenFactory = { keys, deviceId ->
                keys.paidToken(
                    device = deviceId,
                    issuedAt = Instant.parse("2031-01-01T12:00:00Z"),
                    expiresAt = Instant.parse("2031-02-03T03:59:59Z"),
                )
            },
        )
        activationClock = fakeNowInstant
        hojeNowEpochMs = { fakeNowInstant.toEpochMilli() }

        val openedDb = openInMemoryDb()
        val appointmentStart = epochAt(monday, 23, 0, rioBranco) // 04/02 01:00 em SP
        val appointment = AppointmentEntity("a1", maria.id, ana.id, corte.id, appointmentStart, appointmentStart + 1_800_000L, "CONFIRMED")
        storeZoneLoadedState = false
        var dataState by mutableStateOf(
            appDataBase(zone = saoPaulo).copy(
                services = listOf(corte),
                professionals = listOf(ana),
                clients = listOf(maria),
                appointments = listOf(appointment),
                appointmentsLoaded = true,
                servicesLoaded = true,
                clientsLoaded = true,
                professionalsLoaded = true,
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                HojeScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        val neutralExpired =
            "Seu plano terminou. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
        awaitCondition("esperava paidExpiredMessage neutro sem data") {
            texts().any { it == neutralExpired }
        }
        mostra("—", "Hoje", "Carregando…")
        naoMostra(
            "TERÇA, 4 DE FEVEREIRO",
            "SEGUNDA, 3 DE FEVEREIRO",
            "Bom dia",
            "Boa tarde",
            "Boa noite",
            "ATENDIMENTOS",
            "PREVISTO NO DIA",
            "R$ 50",
            "1",
            "1 pela frente",
            "Dia livre por enquanto",
            "Sem mais atendimentos hoje",
            "Maria Souza",
            "23:00",
            "01:00",
        )
        assertTrue(
            "não deve vazar data de vencimento do fuso fallback nem do salvo antes de storeZoneLoaded; textos=${texts()}",
            texts().none { "03/02" in it || "02/02" in it },
        )
        assertTrue(descriptions().any { it == "ATENDIMENTOS, Carregando" })
        assertTrue(descriptions().any { it == "PREVISTO NO DIA, Carregando" })

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        val rioBrancoExpired =
            "Seu plano terminou em 02/02. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
        mostra(
            "SEGUNDA, 3 DE FEVEREIRO",
            "Boa noite",
            "ATENDIMENTOS",
            "1",
            "PREVISTO NO DIA",
            "R$ 50",
            "1 pela frente",
            "Maria Souza",
            "23:00",
        )
        assertTrue(
            "texto visual do plano vencido em Rio Branco deve permanecer na árvore sem mesclar",
            allUnmergedNodes().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rioBrancoExpired }
            },
        )
        assertTrue(
            "plano vencido em Rio Branco deve verbalizar '2 de fevereiro' no contentDescription; descrições=${descriptions()}",
            descriptions().any { "Seu plano terminou em 2 de fevereiro." in it },
        )
        naoMostra("Carregando…", "TERÇA, 4 DE FEVEREIRO", "Bom dia", "01:00", "Dia livre por enquanto", "Sem mais atendimentos hoje")
        assertTrue(texts().none { "03/02" in it })
    }

    @Test
    fun `hoje screen hides trial banner while storeZoneLoaded is false and shows Rio Branco date after load`() {
        // Expira em 2031-02-04T03:59:59Z = segunda-feira, 03/02 em RB vs terça-feira, 04/02 em SP.
        val fakeNowInstant = Instant.parse("2031-02-04T03:30:00Z")
        configureActivation(
            clock = { fakeNowInstant },
            tokenFactory = { keys, deviceId ->
                keys.trialToken(
                    device = deviceId,
                    issuedAt = Instant.parse("2031-01-28T12:00:00Z"),
                    expiresAt = Instant.parse("2031-02-04T03:59:59Z"),
                )
            },
        )
        hojeNowEpochMs = { fakeNowInstant.toEpochMilli() }

        val openedDb = openInMemoryDb()
        storeZoneLoadedState = false
        var dataState by mutableStateOf(appDataBase(zone = saoPaulo))

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                HojeScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        awaitCondition("esperava status do robô carregado") {
            texts().none { it == "Verificando o robô no WhatsApp…" }
        }
        assertTrue(
            "TrialBanner não deve renderizar com data fallback enquanto storeZoneLoaded=false; descrições=${descriptions()}",
            descriptions().none { it.startsWith("Teste grátis: termina") },
        )

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(
            "texto visual do TrialBanner deve exibir data de Rio Branco na árvore sem mesclar",
            allUnmergedNodes().any { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Teste grátis: termina segunda-feira, 03/02" }
            },
        )
        assertTrue(
            "TrialBanner deve verbalizar '3 de fevereiro' no contentDescription; descrições=${descriptions()}",
            descriptions().any { it == "Teste grátis: termina segunda-feira, 3 de fevereiro, Ver" },
        )
        assertTrue(
            "TrialBanner não deve vazar data de São Paulo",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Teste grátis: termina terça-feira, 04/02" }
            },
        )
    }

    @Test
    fun `hoje screen keeps Proximos neutral until clients, professionals and services are loaded`() {
        val fakeNow = epochAt(monday, 22, 30, rioBranco)
        hojeNowEpochMs = { fakeNow }
        val openedDb = openInMemoryDb()
        val appointmentStart = epochAt(monday, 23, 0, rioBranco)
        val appointment = AppointmentEntity("a1", maria.id, ana.id, corte.id, appointmentStart, appointmentStart + 1_800_000L, "CONFIRMED")
        storeZoneLoadedState = true
        var dataState by mutableStateOf(
            appDataBase(
                zone = rioBranco,
                appointmentsLoaded = true,
                clientsLoaded = false,
                professionalsLoaded = true,
                servicesLoaded = true,
            ).copy(
                services = listOf(corte),
                professionals = listOf(ana),
                clients = listOf(maria),
                appointments = listOf(appointment),
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                HojeScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        naoMostra("Maria Souza", "Cliente", "Dia livre por enquanto", "Sem mais atendimentos hoje", "Carregando…")

        dataState = dataState.copy(clientsLoaded = true, professionalsLoaded = false, servicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Maria Souza", "Profissional", "Dia livre por enquanto", "Sem mais atendimentos hoje", "Carregando…")

        dataState = dataState.copy(clientsLoaded = true, professionalsLoaded = true, servicesLoaded = false)
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Maria Souza", "Dia livre por enquanto", "Sem mais atendimentos hoje", "Carregando…")
        assertTrue(descriptions().any { it == "PREVISTO NO DIA, Carregando" })

        dataState = dataState.copy(clientsLoaded = true, professionalsLoaded = true, servicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        mostra("Maria Souza", "23:00", "R$ 50")

        // Sem agendamentos: também não pode exibir vazio falso enquanto faltar catálogo.
        dataState = dataState.copy(appointments = emptyList(), clientsLoaded = false)
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Dia livre por enquanto", "Sem mais atendimentos hoje")

        dataState = dataState.copy(clientsLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        mostra("Dia livre por enquanto")
    }

    @Test
    fun `agenda day strip hides today and selection and disables clicks while storeZoneLoaded is false`() {
        // 2031-02-04T03:30:00Z = 03/02 22:30 em Rio Branco, mas já 04/02 00:30 no fallback São Paulo.
        val fakeNow = Instant.parse("2031-02-04T03:30:00Z").toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        val openedDb = openInMemoryDb()
        val mondayStart = epochAt(monday, 10, 0, rioBranco)
        val tuesdayStart = epochAt(tuesday, 11, 0, rioBranco)
        storeZoneLoadedState = false
        var dataState by mutableStateOf(
            appDataBase(zone = saoPaulo).copy(
                services = listOf(corte),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                clients = listOf(joao, maria),
                appointments = listOf(
                    AppointmentEntity("a-mon", joao.id, ana.id, corte.id, mondayStart, mondayStart + 1_800_000L, "CONFIRMED"),
                    AppointmentEntity("a-tue", maria.id, ana.id, corte.id, tuesdayStart, tuesdayStart + 1_800_000L, "CONFIRMED"),
                ),
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoadedState) {
                AgendaScreen(db = openedDb, data = dataState, host = hostIdle())
            }
        }

        val chipsBefore = allNodes().filter { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { ", dia " in it }
        }
        assertTrue("esperava chips na day-strip; descrições=${descriptions()}", chipsBefore.isNotEmpty())
        assertTrue(
            "nenhum chip pode anunciar ', hoje' enquanto storeZoneLoaded=false; descrições=${descriptions()}",
            chipsBefore.none { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { ", hoje" in it }
            },
        )
        assertTrue(
            "nenhum chip pode ficar selecionado enquanto storeZoneLoaded=false; descrições=${descriptions()}",
            chipsBefore.none { it.config.getOrNull(SemanticsProperties.Selected) == true },
        )
        assertTrue(
            "todos os chips devem ficar desabilitados enquanto storeZoneLoaded=false",
            chipsBefore.none { it.isEnabled() },
        )

        val day4Locked = nodeWithDescription("Ter, dia 4")
        assertEquals(false, day4Locked.config.getOrNull(SemanticsProperties.Selected))
        assertFalse("chip Ter, dia 4 deve ficar desabilitado antes do fuso chegar", day4Locked.isEnabled())
        day4Locked.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()

        storeZoneLoadedState = true
        dataState = dataState.copy(zone = rioBranco)
        Snapshot.sendApplyNotifications()
        settle()

        val segHoje = allNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it == "Seg, dia 3, hoje" || it.startsWith("Seg, dia 3, hoje, ") }
        } ?: error("esperava 'Seg, dia 3' anunciando ', hoje' após carregar Rio Branco; descrições=${descriptions()}")
        assertEquals(true, segHoje.config.getOrNull(SemanticsProperties.Selected))
        assertTrue("chip Seg, dia 3 deve estar habilitado após carregar Rio Branco", segHoje.isEnabled())
        assertTrue(
            "Ter, dia 4 não pode virar hoje nem ficar selecionado após carregar Rio Branco; descrições=${descriptions()}",
            descriptions().none { it.startsWith("Ter, dia 4, hoje") },
        )
        assertEquals(false, nodeWithDescription("Ter, dia 4, com agendamentos").config.getOrNull(SemanticsProperties.Selected))
        assertTrue("esperava 'João' em descriptions(); descrições=${descriptions()}", descriptions().any { "João" in it })
        naoMostra("Ir para hoje")
        assertTrue("não esperava 'Maria Souza' em descriptions(); descrições=${descriptions()}", descriptions().none { "Maria Souza" in it })
    }
}
