package com.barberflow.app.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.AgendaAppointmentItem
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.AppointmentCard
import com.barberflow.app.agenda.BookingDaySelectorRow
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.agenda.buildBookingDayStrip
import com.barberflow.app.data.AppDatabase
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de deduplicação TalkBack e `AoLadoOuEmbaixo` (0.5.113) em AgendaComponents, AgendaScreen e HojeScreen:
 * - AppointmentCard ativo remove `Text` duplicado da árvore mesclada mantendo cancelado legível e texto sem mesclar.
 * - BookingDaySelectorRow / SelectableChip limpa `Text` na árvore mesclada apenas quando há `contentDescription`.
 * - CompactDatePickerDialog em w320dp @ 1.3x limpa o número da árvore mesclada preservando semântica no Box externo.
 * - AgendaDayChipCard remove `dayOfMonth` da árvore mesclada mantendo `Text` na árvore sem mesclar.
 * - TrialBanner em w320dp @ 2.0x limpa texto e ação na árvore mesclada e empilha "Ver" embaixo sem partir palavra.
 * - MISSING_ACTIVATION com `paidExpiredMessage` remove texto com dd/MM e ação na árvore mesclada preservando texto visual.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AgendaHojeA11yDedup05113Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val monday: LocalDate = LocalDate.of(2031, 3, 24)
    private val fakeNow: Long = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        ActivationRuntime.resetForTest()
        agendaNowEpochMs = { fakeNow }
        hojeNowEpochMs = { fakeNow }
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

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun readyAppData(): AppData = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        appointmentsLoaded = true,
        servicesLoaded = true,
        clientsLoaded = true,
        professionalsLoaded = true,
        workingHoursLoaded = true,
        professionalServicesLoaded = true,
    )

    private fun hostIdle(): ScreenHost = ScreenHost(
        busy = false,
        execute = {},
        navigate = {},
        onOpenAppointment = {},
    )

    private fun awaitDescription(predicate: (String) -> Boolean, message: String) {
        var tries = 0
        while (tries++ < 200) {
            if (descriptions().any(predicate)) return
            Thread.sleep(25)
            settle()
        }
        assertTrue("$message; descrições=${descriptions()}", descriptions().any(predicate))
    }

    private fun rolarFaixaHorizontal(
        direcao: Float,
        matcher: (SemanticsNode) -> Boolean,
        rotuloErro: String,
    ): SemanticsNode {
        repeat(12) {
            allNodes().firstOrNull(matcher)?.let { return it }
            val faixa = allNodes().firstOrNull {
                it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    it.config.contains(SemanticsActions.ScrollBy)
            } ?: return@repeat
            val ok = faixa.config[SemanticsActions.ScrollBy].action?.invoke(direcao * 240f, 0f) == true
            if (!ok) return@repeat
            settle()
        }
        return allNodes().firstOrNull(matcher)
            ?: error("não encontrou '$rotuloErro'; textos=${texts()} descrições=${descriptions()}")
    }

    @Test
    fun `AppointmentCard ativo limpa Text da arvore mesclada e cancelado permanece legivel`() {
        val activeItem = AgendaAppointmentItem(
            id = "a-active",
            date = monday,
            startsAt = LocalTime.of(10, 0),
            endsAt = LocalTime.of(10, 30),
            startsAtEpochMs = epoch(monday, 10),
            endsAtEpochMs = epoch(monday, 10, 30),
            durationMinutes = 30,
            clientName = "Maria Clara",
            serviceName = "Corte",
            professionalName = "Lucas",
            priceCents = 5_000L,
            isCancelled = false,
            isPast = false,
            isNextUp = true,
            professionalId = "p1",
        )
        val cancelledItem = AgendaAppointmentItem(
            id = "a-cancelled",
            date = monday,
            startsAt = LocalTime.of(11, 0),
            endsAt = LocalTime.of(11, 30),
            startsAtEpochMs = epoch(monday, 11),
            endsAtEpochMs = epoch(monday, 11, 30),
            durationMinutes = 30,
            clientName = "Bruno Costa",
            serviceName = "Barba",
            professionalName = "Lucas",
            priceCents = 3_500L,
            isCancelled = true,
            isPast = true,
            isNextUp = false,
            professionalId = "p1",
        )

        mostrar {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AppointmentCard(item = activeItem, enabled = true, onClick = {})
                AppointmentCard(item = cancelledItem, enabled = true, onClick = {})
            }
        }

        val activeCard = allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { "Maria Clara" in it }
        } ?: error("AppointmentCard ativo não encontrado; descrições=${descriptions()}")
        assertEquals(Role.Button, activeCard.role())
        val activeDesc = activeCard.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().single()
        assertTrue("descrição deve conter horário, nome, subtítulo e duração; veio='$activeDesc'", "10:00" in activeDesc && "Corte · Lucas" in activeDesc && "30 min" in activeDesc)
        assertTrue(
            "AppointmentCard ativo não deve duplicar Text na árvore mesclada",
            activeCard.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "árvore mesclada não deve expor texto do cartão ativo",
            allNodes().none { node ->
                val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                "Maria Clara" in list || "Corte · Lucas" in list || "30 min" in list
            },
        )
        // Texto visual permanece acessível na árvore sem mesclar.
        confereInteiro(textoSolto("Maria Clara"), "AppointmentCard ativo cliente unmerged")
        confereInteiro(textoSolto("Corte · Lucas"), "AppointmentCard ativo subtítulo unmerged")
        confereInteiro(textoSolto("30 min"), "AppointmentCard ativo duração unmerged")

        // Cartão cancelado continua legível na árvore mesclada.
        mostra("10:00", "11:00", "Bruno Costa", "Barba · Lucas · já passou", "Cancelado")
    }

    @Test
    fun `BookingDaySelectorRow limpa Text apenas nos chips com contentDescription`() {
        val today = LocalDate.of(2026, 10, 16)
        val distant = LocalDate.of(2031, 2, 3)
        val days = buildBookingDayStrip(selectedDate = distant, today = today, daysCount = 3)

        mostrar {
            BookingDaySelectorRow(
                days = days,
                onSelectDate = {},
                onOpenDatePicker = {},
            )
        }

        val chipDistant = rolarFaixaHorizontal(
            direcao = 1f,
            matcher = { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { it == "segunda-feira, 3 de fevereiro de 2031" }
            },
            rotuloErro = "segunda-feira, 3 de fevereiro de 2031",
        )
        assertTrue(
            "chip distante não deve duplicar Text na árvore mesclada",
            chipDistant.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        confereInteiro(textoSolto("03/02/2031"), "BookingDaySelectorRow chip distante")

        val chipSameYear = rolarFaixaHorizontal(
            direcao = -1f,
            matcher = { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { it == "domingo, 18 de outubro" }
            },
            rotuloErro = "domingo, 18 de outubro",
        )
        assertTrue(
            "chip do mesmo ano não deve duplicar Text na árvore mesclada",
            chipSameYear.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        confereInteiro(textoSolto("Dom, 18"), "BookingDaySelectorRow chip mesmo ano")

        val chipHoje = rolarFaixaHorizontal(
            direcao = -1f,
            matcher = { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Hoje" }
            },
            rotuloErro = "Hoje",
        )
        assertTrue(chipHoje.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().isEmpty())

        val chipAmanha = rolarFaixaHorizontal(
            direcao = 1f,
            matcher = { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Amanhã" }
            },
            rotuloErro = "Amanhã",
        )
        assertTrue(chipAmanha.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().isEmpty())
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `CompactDatePickerDialog em w320dp 1_3x remove numero duplicado da arvore mesclada preservando Box externo`() {
        mostrar(fontScale = 1.3f) {
            AgendaDatePickerDialog(
                initialDate = monday,
                minDate = monday,
                zone = zone,
                onDismiss = {},
                onSelect = {},
            )
        }

        val todayCell = allNodes().firstOrNull { node ->
            node.config.contains(SemanticsProperties.Selected) &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it.startsWith("Hoje, ") && "24 de março de 2031" in it }
        } ?: error("célula de hoje (24) não encontrada no CompactDatePickerDialog; descrições=${descriptions()}")
        assertEquals(true, todayCell.config.getOrNull(SemanticsProperties.Selected))
        assertEquals(Role.Button, todayCell.role())
        assertTrue(todayCell.isEnabled())
        assertTrue(
            "célula de hoje não deve duplicar '24' em Text mesclado",
            todayCell.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        confereInteiro(unmergedTextInside("24", todayCell.boundsInRoot), "CompactDatePickerDialog dia 24")

        val pastCell = allNodes().firstOrNull { node ->
            node.config.contains(SemanticsProperties.Selected) &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { "23 de março de 2031" in it }
        } ?: error("célula passada (23) não encontrada no CompactDatePickerDialog")
        assertEquals(false, pastCell.config.getOrNull(SemanticsProperties.Selected))
        assertEquals(Role.Button, pastCell.role())
        assertFalse("dia 23 antes de minDate deve permanecer desabilitado", pastCell.isEnabled())
        assertTrue(
            "célula passada não deve duplicar '23' em Text mesclado",
            pastCell.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        confereInteiro(unmergedTextInside("23", pastCell.boundsInRoot), "CompactDatePickerDialog dia 23")
    }

    @Test
    fun `AgendaDayChipCard remove numero duplicado da arvore mesclada e preserva texto visual sem mesclar`() {
        val openedDb = openInMemoryDb()
        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                AgendaScreen(db = openedDb, data = readyAppData(), host = hostIdle())
            }
        }

        awaitDescription(
            predicate = { it.startsWith("Seg, dia 24") },
            message = "esperava chip 'Seg, dia 24' na AgendaScreen",
        )
        val chip24 = allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it.startsWith("Seg, dia 24") }
        } ?: error("chip 'Seg, dia 24' não encontrado")
        assertEquals(Role.Tab, chip24.role())
        assertEquals(true, chip24.config.getOrNull(SemanticsProperties.Selected))
        val mergedTexts = chip24.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue("chip 'Seg, dia 24' não deve duplicar 'S' nem '24' no Text mesclado; veio=$mergedTexts", mergedTexts.isEmpty())

        confereInteiro(unmergedTextInside("24", chip24.boundsInRoot), "AgendaDayChipCard dia 24")
        val unmergedChip24 = allUnmergedNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it.startsWith("Seg, dia 24") }
        } ?: error("chip 'Seg, dia 24' sem mesclar não encontrado")
        val unmergedInitial = unmergedChip24.walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "S"
        }
        assertNull("inicial 'S' deve continuar oculta mesmo na árvore sem mesclar", unmergedInitial)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `TrialBanner em w320dp 2_0x dedup texto mesclado e empilha Ver abaixo sem partir palavra`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "trial-dedup-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        // 2031-02-03 é segunda-feira em America/Sao_Paulo: palavra "segunda-feira," força empilhamento em 320dp @ 2.0x.
        val now = Instant.parse("2031-02-03T15:00:00Z")
        val expiresAt = Instant.parse("2031-02-04T02:59:59Z")
        hojeNowEpochMs = { now.toEpochMilli() }
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { now },
        )
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.trialToken(deviceId, now.minusSeconds(3600), expiresAt)))
        }
        ActivationRuntime.setForTest(controller)
        val openedDb = openInMemoryDb()

        mostrar(fontScale = 2.0f) {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                HojeScreen(db = openedDb, data = readyAppData(), host = hostIdle())
            }
        }

        val expectedVisual = "Teste grátis: termina segunda-feira, 03/02"
        val expectedDescription = "Teste grátis: termina segunda-feira, 3 de fevereiro, Ver"
        awaitDescription(
            predicate = { it == expectedDescription },
            message = "esperava TrialBanner '$expectedDescription'",
        )

        val banner = nodeWithDescription(expectedDescription)
        assertTrue(
            "TrialBanner não deve duplicar Text na árvore mesclada",
            banner.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "árvore mesclada não deve expor '$expectedVisual' nem 'Ver'",
            allNodes().none { node ->
                val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                expectedVisual in list || "Ver" in list
            },
        )

        val visualTextNode = textoSolto(expectedVisual)
        val verNode = textoSolto("Ver")
        confereInteiro(visualTextNode, "TrialBanner texto w320dp 2.0x")
        confereInteiro(verNode, "TrialBanner Ver w320dp 2.0x")
        assertTrue(
            "em w320dp @ 2.0x 'Ver' deve empilhar abaixo do texto (texto=${visualTextNode.boundsInRoot}, ver=${verNode.boundsInRoot})",
            verNode.boundsInRoot.top >= visualTextNode.boundsInRoot.bottom - 1f,
        )
    }

    @Test
    fun `MISSING_ACTIVATION com paidExpiredMessage remove data abreviada e acao da arvore mesclada`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "paid-dedup-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        var currentClock = Instant.parse("2026-04-18T12:00:00Z")
        val paidIssued = Instant.parse("2026-03-19T12:00:00Z")
        val paidExpires = Instant.parse("2026-04-19T02:59:59Z")
        hojeNowEpochMs = { currentClock.toEpochMilli() }
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = { currentClock },
        )
        runBlocking {
            controller.initialize()
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.paidToken(deviceId, paidIssued, paidExpires)))
        }
        currentClock = Instant.parse("2026-04-20T12:00:00Z")
        ActivationRuntime.setForTest(controller)
        val openedDb = openInMemoryDb()

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                HojeScreen(db = openedDb, data = readyAppData(), host = hostIdle())
            }
        }

        val expectedVisual =
            "Seu plano terminou em 18/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."
        val expectedAction = if (BuildConfig.PLAY_DISTRIBUTION) "Ativar" else "Enviar meu código"
        val expectedDescription =
            "Seu plano terminou em 18 de abril. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente., $expectedAction"
        awaitDescription(
            predicate = { it == expectedDescription },
            message = "esperava MISSING_ACTIVATION '$expectedDescription'",
        )

        val banner = nodeWithDescription(expectedDescription)
        assertTrue(
            "MISSING_ACTIVATION com talkBackBanner não deve duplicar Text na árvore mesclada",
            banner.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue(
            "árvore mesclada não deve expor '18/04' nem '$expectedAction'",
            allNodes().none { node ->
                val list = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                list.any { "18/04" in it || it == expectedAction }
            },
        )
        confereInteiro(textoSolto(expectedVisual), "MISSING_ACTIVATION paidExpiredMessage unmerged")
        confereInteiro(textoSolto(expectedAction), "MISSING_ACTIVATION actionLabel unmerged")
    }
}
