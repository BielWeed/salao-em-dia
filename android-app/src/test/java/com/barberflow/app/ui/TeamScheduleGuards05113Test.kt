package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.ScheduleConflictKind
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.scheduleConflictMessage
import com.barberflow.app.scheduleConflictTitle
import com.barberflow.app.ui.shell.ScreenColumn
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regressões de guardas de carregamento em TeamSchedulePanel (e58eee7d Bug 2 / lote 05113):
 * - "Salvar bloqueio" e PendingScheduleAction.SaveBlock exigem storeZoneLoaded && blocksLoaded.
 * - "Salvar jornada" / "Salvar alteração", PendingScheduleAction.RemoveWorkingHours e
 *   PendingScheduleAction.SaveDraft exigem storeZoneLoaded && hoursLoaded.
 * - "Remover" da linha de jornada exige storeZoneLoaded antes de calcular afetados e abrir RemoveWorkingHours.
 * - Cliques forçados via SemanticsActions.OnClick com qualquer uma dessas flags em false são recusados
 *   sem chamar execute nem descartar o diálogo restaurado pós-rotação.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class TeamScheduleGuards05113Test : ClientesHarness() {
    private class QueryGate(
        val entered: CountDownLatch = CountDownLatch(1),
        val release: CountDownLatch = CountDownLatch(1),
    )

    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val monday: LocalDate = LocalDate.of(2031, 3, 24)
    private val fakeNow: Long = epoch(monday, 8, 0)
    private val professional = ProfessionalEntity("p1", "Lucas", active = true)
    private val client = ClientEntity("c1", "Maria", "34991234567")
    private val service = ServiceEntity("s1", "Corte", 30, 4_500L, active = true)
    private val mondayHours = WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60)
    private val editMonDesc = "Editar horário de Segunda-feira, 09:00–18:00"
    private val removeMonDesc = "Remover horário de Segunda-feira, 09:00–18:00"

    private val hoursGate = AtomicReference<QueryGate?>(null)
    private val blocksGate = AtomicReference<QueryGate?>(null)
    private val allReleaseLatches = CopyOnWriteArrayList<CountDownLatch>()
    private val executeCalls = AtomicInteger(0)
    private var storeZoneLoaded by mutableStateOf(true)
    private var busy by mutableStateOf(false)
    private var openedDb: AppDatabase? = null
    private var queryExecutor: ExecutorService? = null

    @Before
    fun preparaAmbiente() {
        agendaNowEpochMs = { fakeNow }
        executeCalls.set(0)
        storeZoneLoaded = true
        busy = false
        hoursGate.set(null)
        blocksGate.set(null)
        allReleaseLatches.clear()
    }

    @After
    fun limpaAmbiente() {
        hoursGate.set(null)
        blocksGate.set(null)
        allReleaseLatches.forEach { it.countDown() }
        allReleaseLatches.clear()
        fechaHarness()
        openedDb?.close()
        openedDb = null
        queryExecutor?.let { executor ->
            executor.shutdown()
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow()
                executor.awaitTermination(2, TimeUnit.SECONDS)
            }
        }
        queryExecutor = null
        agendaNowEpochMs = System::currentTimeMillis
    }

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun openQueryControlledDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val executor = Executors.newCachedThreadPool().also { queryExecutor = it }
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(executor)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() == Looper.getMainLooper()) return@QueryCallback
                    val normalized = sql.trimStart()
                    if (!normalized.startsWith("SELECT", ignoreCase = true)) return@QueryCallback
                    val gate = when {
                        normalized.contains("working_hours", ignoreCase = true) -> hoursGate.get()
                        normalized.contains("time_blocks", ignoreCase = true) -> blocksGate.get()
                        else -> null
                    }
                    if (gate != null) {
                        gate.entered.countDown()
                        gate.release.await(15, TimeUnit.SECONDS)
                    }
                },
                Executor { it.run() },
            )
            .build()
            .also {
                it.openHelper.writableDatabase
                openedDb = it
            }
    }

    private fun armHoursGate(): QueryGate = QueryGate().also {
        allReleaseLatches.add(it.release)
        hoursGate.set(it)
    }

    private fun releaseHoursGate(gate: QueryGate) {
        hoursGate.compareAndSet(gate, null)
        gate.release.countDown()
    }

    private fun armBlocksGate(): QueryGate = QueryGate().also {
        allReleaseLatches.add(it.release)
        blocksGate.set(it)
    }

    private fun releaseBlocksGate(gate: QueryGate) {
        blocksGate.compareAndSet(gate, null)
        gate.release.countDown()
    }

    private fun showPanel(db: AppDatabase) {
        mostrar {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                ScreenColumn {
                    TeamSchedulePanel(
                        db = db,
                        professionals = listOf(professional),
                        zone = zone,
                        busy = busy,
                        execute = { block ->
                            executeCalls.incrementAndGet()
                            runExecute(block)
                        },
                        initialProfessionalId = professional.id,
                    )
                }
            }
        }
    }

    private fun mainRoot(): SemanticsNode = roots().first()

    private fun dialogRoot(): SemanticsNode {
        val currentRoots = roots()
        check(currentRoots.size >= 2) { "esperava diálogo aberto; janelas=${currentRoots.size}; textos=${texts()}" }
        return currentRoots.last()
    }

    private fun textsIn(root: SemanticsNode): List<String> =
        root.walk().toList().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun findButtonInOrNull(root: SemanticsNode, label: String): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    private fun findButtonIn(root: SemanticsNode, label: String): SemanticsNode =
        findButtonInOrNull(root, label)
            ?: error("nenhum botão '$label' encontrado; textos=${textsIn(root)}")

    private fun findButtonByDescInOrNull(root: SemanticsNode, description: String): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        }

    private fun findVerticalScrollableOrNull(root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun scrollMainToNode(find: (SemanticsNode) -> SemanticsNode?): SemanticsNode {
        for (i in 0 until 25) {
            val root = mainRoot()
            val maxBottom = root.boundsInRoot.bottom
            val found = find(root) ?: break
            val bounds = found.boundsInRoot
            if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                return found
            }
            val scrollable = findVerticalScrollableOrNull(root) ?: return found
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val delta = if (bounds.top < 0f) {
                -minOf(240f, axis.value())
            } else {
                minOf(240f, axis.maxValue() - axis.value())
            }
            if (delta == 0f) return found
            if (scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, delta) != true) return found
            repeat(3) { settle() }
        }
        return find(mainRoot())
            ?: error("botão não encontrado na janela principal; textos=${textsIn(mainRoot())}; descrições=${descriptions()}")
    }

    private fun scrollMainToButton(label: String): SemanticsNode =
        scrollMainToNode { findButtonInOrNull(it, label) }

    private fun scrollMainToButtonByDesc(description: String): SemanticsNode =
        scrollMainToNode { findButtonByDescInOrNull(it, description) }

    private fun forceClick(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun esperar(oQue: String, condicao: () -> Boolean) {
        var tries = 0
        while (!condicao() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando: $oQue; textos=${texts()}; descrições=${descriptions()}", condicao())
    }

    private fun awaitGateEntered(gate: QueryGate, label: String) {
        var tries = 0
        while (gate.entered.count > 0L && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertEquals("esperava a leitura de $label ficar retida", 0L, gate.entered.count)
    }

    private fun awaitDialogWithTitle(title: String) {
        esperar("diálogo '$title'") {
            roots().size >= 2 && textsIn(roots().last()).any { it == title }
        }
    }

    private fun assertDialogButtonBlockedThenEnabledAndConfirm(
        dialogTitle: String,
        confirmLabel: String,
        waitLoadedCondition: () -> Boolean,
        waitLoadedDescription: String,
        armGate: () -> QueryGate,
        releaseGate: (QueryGate) -> Unit,
        gateLabel: String,
    ) {
        val gate = armGate()
        storeZoneLoaded = true
        recriar()
        awaitGateEntered(gate, gateLabel)

        awaitDialogWithTitle(dialogTitle)
        val blockedByCatalog = findButtonIn(dialogRoot(), confirmLabel)
        assertFalse(
            "$confirmLabel em '$dialogTitle' deve ficar desabilitado enquanto $gateLabel não carregou",
            blockedByCatalog.isEnabled(),
        )
        forceClick(blockedByCatalog)
        assertEquals("clique forçado sem $gateLabel não pode chamar execute", 1, executeCalls.get())
        assertTrue("diálogo '$dialogTitle' deve permanecer aberto", roots().size >= 2 && textsIn(dialogRoot()).any { it == dialogTitle })

        storeZoneLoaded = false
        settle()
        releaseGate(gate)
        esperar(waitLoadedDescription, waitLoadedCondition)

        val blockedByZone = findButtonIn(dialogRoot(), confirmLabel)
        assertFalse(
            "$confirmLabel em '$dialogTitle' deve ficar desabilitado enquanto storeZoneLoaded = false",
            blockedByZone.isEnabled(),
        )
        forceClick(blockedByZone)
        assertEquals("clique forçado sem fuso carregado não pode chamar execute", 1, executeCalls.get())
        assertTrue("diálogo '$dialogTitle' deve permanecer aberto", roots().size >= 2 && textsIn(dialogRoot()).any { it == dialogTitle })

        storeZoneLoaded = true
        settle()
        val enabledButton = findButtonIn(dialogRoot(), confirmLabel)
        assertTrue(
            "$confirmLabel em '$dialogTitle' deve habilitar quando fuso e $gateLabel estiverem carregados",
            enabledButton.isEnabled(),
        )
        tocar(enabledButton, confirmLabel)
        esperar("diálogo '$dialogTitle' fechou") { roots().size == 1 && !busy }
        assertEquals(2, executeCalls.get())
    }

    @Test(timeout = 30_000)
    fun `Salvar bloqueio waits for storeZoneLoaded and blocksLoaded and ignores forced clicks`() {
        val db = openQueryControlledDb()
        runBlocking {
            db.dao().saveProfessional(professional)
        }
        val gate = armBlocksGate()
        storeZoneLoaded = false
        showPanel(db)
        awaitGateEntered(gate, "time_blocks")
        esperar("working_hours carregou") {
            textsIn(mainRoot()).contains("Nenhum expediente cadastrado para este profissional.")
        }

        tocar(scrollMainToButton("Folgas e bloqueios"), "Folgas e bloqueios")
        val bothFalse = scrollMainToButton("Salvar bloqueio")
        assertFalse("Salvar bloqueio deve ficar desabilitado com fuso e bloqueios não carregados", bothFalse.isEnabled())
        forceClick(bothFalse)
        assertEquals(0, executeCalls.get())

        // Com fuso carregado mas sem bloqueios carregados, Salvar bloqueio segue desabilitado;
        // Salvar jornada (que depende de hoursLoaded) já habilita quando um dia é marcado.
        storeZoneLoaded = true
        settle()
        val blocksStillLoading = scrollMainToButton("Salvar bloqueio")
        assertFalse("Salvar bloqueio deve ficar desabilitado enquanto blocksLoaded = false", blocksStillLoading.isEnabled())
        forceClick(blocksStillLoading)
        assertEquals(0, executeCalls.get())
        tocar(scrollMainToButtonByDesc("Segunda-feira"), "Segunda-feira")
        assertTrue(
            "Salvar jornada depende de hoursLoaded e não de blocksLoaded",
            scrollMainToButton("Salvar jornada").isEnabled(),
        )

        // Com bloqueios carregados mas sem fuso carregado, Salvar bloqueio continua desabilitado.
        storeZoneLoaded = false
        settle()
        releaseBlocksGate(gate)
        esperar("time_blocks carregou") {
            textsIn(mainRoot()).contains("Nenhuma folga ou bloqueio cadastrado.")
        }
        val zoneStillLoading = scrollMainToButton("Salvar bloqueio")
        assertFalse("Salvar bloqueio deve ficar desabilitado enquanto storeZoneLoaded = false", zoneStillLoading.isEnabled())
        forceClick(zoneStillLoading)
        assertEquals(0, executeCalls.get())

        // Quando ambos viram true, Salvar bloqueio habilita e grava.
        storeZoneLoaded = true
        settle()
        val enabledSave = scrollMainToButton("Salvar bloqueio")
        assertTrue("Salvar bloqueio deve habilitar com storeZoneLoaded e blocksLoaded", enabledSave.isEnabled())
        tocar(enabledSave, "Salvar bloqueio")
        esperar("bloqueio gravado no banco") {
            !busy && runBlocking { db.dao().allTimeBlocks().size == 1 }
        }
        assertEquals(1, executeCalls.get())
    }

    @Test(timeout = 30_000)
    fun `Salvar jornada waits for storeZoneLoaded and hoursLoaded and ignores forced clicks`() {
        val db = openQueryControlledDb()
        runBlocking {
            db.dao().saveProfessional(professional)
        }
        val gate = armHoursGate()
        storeZoneLoaded = true
        showPanel(db)
        awaitGateEntered(gate, "working_hours")

        tocar(scrollMainToButtonByDesc("Segunda-feira"), "Segunda-feira")
        val hoursStillLoading = scrollMainToButton("Salvar jornada")
        assertFalse("Salvar jornada deve ficar desabilitado enquanto hoursLoaded = false", hoursStillLoading.isEnabled())
        forceClick(hoursStillLoading)
        assertEquals(0, executeCalls.get())

        // Controle discriminativo: Salvar bloqueio depende de blocksLoaded (já carregado), não de hoursLoaded.
        tocar(scrollMainToButton("Folgas e bloqueios"), "Folgas e bloqueios")
        esperar("time_blocks carregou") {
            textsIn(mainRoot()).contains("Nenhuma folga ou bloqueio cadastrado.")
        }
        assertTrue(
            "Salvar bloqueio depende de blocksLoaded e não de hoursLoaded",
            scrollMainToButton("Salvar bloqueio").isEnabled(),
        )

        storeZoneLoaded = false
        settle()
        val bothFalse = scrollMainToButton("Salvar jornada")
        assertFalse("Salvar jornada deve ficar desabilitado com fuso e jornadas não carregados", bothFalse.isEnabled())
        forceClick(bothFalse)
        assertEquals(0, executeCalls.get())

        releaseHoursGate(gate)
        esperar("working_hours carregou") {
            textsIn(mainRoot()).contains("Nenhum expediente cadastrado para este profissional.")
        }
        val zoneStillLoading = scrollMainToButton("Salvar jornada")
        assertFalse("Salvar jornada deve ficar desabilitado enquanto storeZoneLoaded = false", zoneStillLoading.isEnabled())
        forceClick(zoneStillLoading)
        assertEquals(0, executeCalls.get())

        storeZoneLoaded = true
        settle()
        val enabledSave = scrollMainToButton("Salvar jornada")
        assertTrue("Salvar jornada deve habilitar com storeZoneLoaded e hoursLoaded", enabledSave.isEnabled())
        tocar(enabledSave, "Salvar jornada")
        esperar("jornada gravada no banco") {
            !busy && runBlocking { db.dao().allWorkingHours().size == 1 }
        }
        assertEquals(1, executeCalls.get())
    }

    @Test(timeout = 30_000)
    fun `Salvar alteracao waits for storeZoneLoaded and hoursLoaded across rotation`() {
        val db = openQueryControlledDb()
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
        }
        showPanel(db)
        esperar("botão de editar horário carregou") {
            findButtonByDescInOrNull(mainRoot(), editMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(editMonDesc), editMonDesc)
        assertTrue("Salvar alteração começa habilitado com fuso e jornadas carregados", scrollMainToButton("Salvar alteração").isEnabled())

        storeZoneLoaded = false
        settle()
        val blockedByZone = scrollMainToButton("Salvar alteração")
        assertFalse("Salvar alteração deve ficar desabilitado enquanto storeZoneLoaded = false", blockedByZone.isEnabled())
        forceClick(blockedByZone)
        assertEquals(0, executeCalls.get())

        val gate = armHoursGate()
        storeZoneLoaded = true
        recriar()
        awaitGateEntered(gate, "working_hours")

        val blockedByHours = scrollMainToButton("Salvar alteração")
        assertFalse("Salvar alteração deve ficar desabilitado enquanto hoursLoaded = false", blockedByHours.isEnabled())
        forceClick(blockedByHours)
        assertEquals(0, executeCalls.get())

        releaseHoursGate(gate)
        esperar("working_hours recarregou") {
            textsIn(mainRoot()).none { it == "Carregando…" }
        }
        val enabledSave = scrollMainToButton("Salvar alteração")
        assertTrue("Salvar alteração deve habilitar quando storeZoneLoaded e hoursLoaded forem true", enabledSave.isEnabled())
        tocar(enabledSave, "Salvar alteração")
        esperar("alteração concluída") { !busy && executeCalls.get() == 1 }
        assertEquals(1, runBlocking { db.dao().allWorkingHours().size })
    }

    @Test(timeout = 30_000)
    fun `restored RemoveWorkingHours dialog without conflict waits for storeZoneLoaded and hoursLoaded`() {
        val db = openQueryControlledDb()
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
        }
        showPanel(db)
        esperar("botão de remover horário carregou") {
            findButtonByDescInOrNull(mainRoot(), removeMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(removeMonDesc), removeMonDesc)
        awaitDialogWithTitle("Confirmar remoção")
        esperar("consulta de conflito terminou") { !busy }
        assertEquals(1, executeCalls.get())

        assertDialogButtonBlockedThenEnabledAndConfirm(
            dialogTitle = "Confirmar remoção",
            confirmLabel = "Remover",
            waitLoadedCondition = { textsIn(mainRoot()).none { it == "Carregando…" } },
            waitLoadedDescription = "working_hours recarregou atrás do diálogo",
            armGate = ::armHoursGate,
            releaseGate = ::releaseHoursGate,
            gateLabel = "working_hours",
        )
        assertTrue("horário deve ter sido removido após confirmar", runBlocking { db.dao().allWorkingHours() }.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `restored RemoveWorkingHours conflict dialog waits for storeZoneLoaded and hoursLoaded`() {
        val db = openQueryControlledDb()
        val appointment = AppointmentEntity(
            "a1",
            client.id,
            professional.id,
            service.id,
            epoch(monday, 10, 0),
            epoch(monday, 10, 30),
            "CONFIRMED",
        )
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
            db.dao().insertAppointment(appointment)
        }
        showPanel(db)
        esperar("botão de remover horário carregou") {
            findButtonByDescInOrNull(mainRoot(), removeMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(removeMonDesc), removeMonDesc)
        val title = scheduleConflictTitle(ScheduleConflictKind.REMOVE_HOURS)
        awaitDialogWithTitle(title)
        assertTrue(textsIn(dialogRoot()).contains(scheduleConflictMessage(ScheduleConflictKind.REMOVE_HOURS, 1)))
        esperar("consulta de conflito terminou") { !busy }
        assertEquals(1, executeCalls.get())

        assertDialogButtonBlockedThenEnabledAndConfirm(
            dialogTitle = title,
            confirmLabel = "Confirmar",
            waitLoadedCondition = { textsIn(mainRoot()).none { it == "Carregando…" } },
            waitLoadedDescription = "working_hours recarregou atrás do diálogo",
            armGate = ::armHoursGate,
            releaseGate = ::releaseHoursGate,
            gateLabel = "working_hours",
        )
        assertTrue("horário deve ter sido removido após confirmar", runBlocking { db.dao().allWorkingHours() }.isEmpty())
        assertNotNull("agendamento existente deve ser preservado", runBlocking { db.dao().appointment("a1") })
    }

    @Test(timeout = 30_000)
    fun `restored SaveDraft dialog waits for storeZoneLoaded and hoursLoaded`() {
        val db = openQueryControlledDb()
        val appointment = AppointmentEntity(
            "a1",
            client.id,
            professional.id,
            service.id,
            epoch(monday, 12, 0),
            epoch(monday, 12, 30),
            "CONFIRMED",
        )
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
            db.dao().insertAppointment(appointment)
        }
        showPanel(db)
        esperar("botão de editar horário carregou") {
            findButtonByDescInOrNull(mainRoot(), editMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(editMonDesc), editMonDesc)
        tocar(scrollMainToButton("Tem intervalo?"), "Tem intervalo?")
        tocar(scrollMainToButton("Salvar alteração"), "Salvar alteração")
        val title = scheduleConflictTitle(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS)
        awaitDialogWithTitle(title)
        assertTrue(textsIn(dialogRoot()).contains(scheduleConflictMessage(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS, 1)))
        esperar("consulta de conflito terminou") { !busy }
        assertEquals(1, executeCalls.get())

        assertDialogButtonBlockedThenEnabledAndConfirm(
            dialogTitle = title,
            confirmLabel = "Confirmar",
            waitLoadedCondition = { textsIn(mainRoot()).none { it == "Carregando…" } },
            waitLoadedDescription = "working_hours recarregou atrás do diálogo",
            armGate = ::armHoursGate,
            releaseGate = ::releaseHoursGate,
            gateLabel = "working_hours",
        )
        val savedHours = runBlocking { db.dao().allWorkingHours() }
        assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 18 * 60), savedHours.map { it.startMinute to it.endMinute })
        assertNotNull("agendamento existente deve ser preservado", runBlocking { db.dao().appointment("a1") })
    }

    @Test(timeout = 30_000)
    fun `restored SaveBlock dialog waits for storeZoneLoaded and blocksLoaded`() {
        val db = openQueryControlledDb()
        val appointment = AppointmentEntity(
            "a1",
            client.id,
            professional.id,
            service.id,
            epoch(monday, 10, 0),
            epoch(monday, 10, 30),
            "CONFIRMED",
        )
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().insertAppointment(appointment)
        }
        showPanel(db)
        tocar(scrollMainToButton("Folgas e bloqueios"), "Folgas e bloqueios")
        esperar("time_blocks carregou") {
            textsIn(mainRoot()).contains("Nenhuma folga ou bloqueio cadastrado.")
        }
        tocar(scrollMainToButton("Salvar bloqueio"), "Salvar bloqueio")
        val title = scheduleConflictTitle(ScheduleConflictKind.BLOCK)
        awaitDialogWithTitle(title)
        assertTrue(textsIn(dialogRoot()).contains(scheduleConflictMessage(ScheduleConflictKind.BLOCK, 1)))
        esperar("consulta de conflito terminou") { !busy }
        assertEquals(1, executeCalls.get())

        assertDialogButtonBlockedThenEnabledAndConfirm(
            dialogTitle = title,
            confirmLabel = "Confirmar",
            waitLoadedCondition = { textsIn(mainRoot()).contains("Nenhuma folga ou bloqueio cadastrado.") },
            waitLoadedDescription = "time_blocks recarregou atrás do diálogo",
            armGate = ::armBlocksGate,
            releaseGate = ::releaseBlocksGate,
            gateLabel = "time_blocks",
        )
        assertEquals(1, runBlocking { db.dao().allTimeBlocks().size })
        assertNotNull("agendamento existente deve ser preservado", runBlocking { db.dao().appointment("a1") })
    }

    @Test(timeout = 30_000)
    fun `Remover horario row button waits for storeZoneLoaded even after hoursLoaded and ignores forced clicks`() {
        val db = openQueryControlledDb()
        val appointment = AppointmentEntity(
            "a1",
            client.id,
            professional.id,
            service.id,
            epoch(monday, 10, 0),
            epoch(monday, 10, 30),
            "CONFIRMED",
        )
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
            db.dao().insertAppointment(appointment)
        }
        storeZoneLoaded = false
        showPanel(db)
        esperar("working_hours carregou") {
            findButtonByDescInOrNull(mainRoot(), removeMonDesc) != null &&
                textsIn(mainRoot()).none { it == "Carregando…" }
        }

        val blockedRemove = scrollMainToButtonByDesc(removeMonDesc)
        assertFalse(
            "Remover da linha de jornada deve ficar desabilitado enquanto storeZoneLoaded = false",
            blockedRemove.isEnabled(),
        )
        forceClick(blockedRemove)
        assertEquals("clique forçado sem storeZoneLoaded não pode chamar execute", 0, executeCalls.get())
        assertEquals("clique forçado sem storeZoneLoaded não pode abrir diálogo", 1, roots().size)
        assertTrue(
            "Editar horário não depende do fuso salvo",
            scrollMainToButtonByDesc(editMonDesc).isEnabled(),
        )

        storeZoneLoaded = true
        settle()
        val enabledRemove = scrollMainToButtonByDesc(removeMonDesc)
        assertTrue(
            "Remover da linha de jornada deve habilitar quando storeZoneLoaded = true",
            enabledRemove.isEnabled(),
        )
        tocar(enabledRemove, removeMonDesc)
        val title = scheduleConflictTitle(ScheduleConflictKind.REMOVE_HOURS)
        awaitDialogWithTitle(title)
        assertTrue(textsIn(dialogRoot()).contains(scheduleConflictMessage(ScheduleConflictKind.REMOVE_HOURS, 1)))
        esperar("consulta de conflito terminou") { !busy }
        assertEquals(1, executeCalls.get())
        assertEquals(1, runBlocking { db.dao().allWorkingHours().size })
    }
}
