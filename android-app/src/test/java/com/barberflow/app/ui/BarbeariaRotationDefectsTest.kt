package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.NO_ACTIVE_SERVICE_ROBOT_WARNING
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.scheduleBlockRange
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Testes de rotação durante gravação ou checagem de conflito na Barbearia.
 * Separados de [BarbeariaDefectsTest] para respeitar o teto por classe de [FreshSandboxRunner.MAX_TESTES].
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BarbeariaRotationDefectsTest : BarbeariaDefectsBase() {

    private class QueryGate(
        val match: (String) -> Boolean,
        val entered: CountDownLatch = CountDownLatch(1),
        val release: CountDownLatch = CountDownLatch(1),
    )

    private class QueryHold {
        private val activeGate = AtomicReference<QueryGate?>(null)
        private val allGates = CopyOnWriteArrayList<QueryGate>()

        private fun arm(match: (String) -> Boolean): QueryGate {
            val gate = QueryGate(match)
            allGates.add(gate)
            activeGate.getAndSet(gate)?.release?.countDown()
            return gate
        }

        fun armWrite(table: String): QueryGate {
            val tableRegex = Regex("\\b${Regex.escape(table)}\\b", RegexOption.IGNORE_CASE)
            return arm { sql ->
                val normalized = sql.trimStart()
                (normalized.startsWith("INSERT", ignoreCase = true) ||
                    normalized.startsWith("UPDATE", ignoreCase = true)) &&
                    tableRegex.containsMatchIn(normalized)
            }
        }

        fun armSelect(table: String): QueryGate {
            val tableRegex = Regex("\\b${Regex.escape(table)}\\b", RegexOption.IGNORE_CASE)
            return arm { sql ->
                val normalized = sql.trimStart()
                normalized.startsWith("SELECT", ignoreCase = true) &&
                    tableRegex.containsMatchIn(normalized)
            }
        }

        fun onQuery(sql: String) {
            if (Looper.myLooper() == Looper.getMainLooper()) return
            val gate = activeGate.get() ?: return
            if (gate.match(sql) && activeGate.compareAndSet(gate, null)) {
                gate.entered.countDown()
                gate.release.segura()
            }
        }

        fun awaitEntered(gate: QueryGate, message: String) {
            assertTrue(message, gate.entered.await(10, TimeUnit.SECONDS))
        }

        fun release(gate: QueryGate) {
            activeGate.compareAndSet(gate, null)
            gate.release.countDown()
        }

        fun releaseAll() {
            activeGate.set(null)
            allGates.forEach { it.release.countDown() }
        }
    }

    private val activeHolds = CopyOnWriteArrayList<QueryHold>()
    private val openedLocalDbs = CopyOnWriteArrayList<AppDatabase>()

    private fun openQueryControlledDb(hold: QueryHold): AppDatabase {
        activeHolds.add(hold)
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ -> hold.onQuery(sql) },
                Executor { it.run() },
            )
            .build()
            .also {
                it.openHelper.writableDatabase
                openedLocalDbs.add(it)
            }
    }

    private fun closeQueryControlledDb(dbLocal: AppDatabase, hold: QueryHold) {
        hold.releaseAll()
        activeHolds.remove(hold)
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        flowController = null
        BarbeariaDefectsFlowActivity.contentProvider = null
        if (openedLocalDbs.remove(dbLocal)) {
            dbLocal.close()
        }
    }

    @After
    fun tearDownLocalDbs() {
        activeHolds.forEach { it.releaseAll() }
        activeHolds.clear()
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        flowController = null
        BarbeariaDefectsFlowActivity.contentProvider = null
        val pending = openedLocalDbs.toList()
        openedLocalDbs.clear()
        pending.forEach { it.close() }
    }

    private fun BarbeariaDefectsFlowActivity.flowAwaitContentDescription(description: String) {
        fun present() = flowRoots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription)
                    .orEmpty()
                    .any { it == description }
        }
        awaitFlowCondition("esperava descrição '$description' na tela") { present() }
    }

    private fun BarbeariaDefectsFlowActivity.flowAwaitEditableText(
        label: String,
        expected: String,
    ): String {
        awaitFlowCondition("esperava '$expected' no campo '$label'") {
            flowEditableText(label) == expected
        }
        return flowEditableText(label)
    }

    private fun BarbeariaDefectsFlowActivity.flowIsChipSelected(description: String): Boolean =
        flowRoots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == description || desc.startsWith("$description, ") }
                }
        }

    private fun ShellTestActivity.awaitContentDescription(description: String) {
        fun present() = roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        }
        var tries = 0
        while (!present() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("esperava descrição '$description' na tela; textos: ${texts(this)}", present())
    }

    @Test(timeout = 30_000)
    fun `rotating while the professional name is being saved finishes saving and preserves text typed afterwards`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-giro", "Bruno Lima", active = true),
                )
            }
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = OperationalDataFlows.from(dbLocal),
                database = dbLocal,
            )
            activity.flowShows("Bruno Lima")
            activity.flowClick("Bruno Lima")
            activity.flowShows("Salvar nome")
            activity.flowSetText("Nome do profissional", "Bruno Reis")

            val rotated: BarbeariaDefectsFlowActivity
            val gate = hold.armWrite("professionals")
            try {
                activity.flowClick("Salvar nome")
                hold.awaitEntered(gate, "esperava a gravação do nome entrar no banco")
                activity.flowSetText("Nome do profissional", "Bruno Reis Neto")
                rotated = recreateFlowActivity()
            } finally {
                hold.release(gate)
            }

            assertEquals(
                "a gravação do nome tem de sobreviver ao giro",
                "Bruno Reis",
                awaitFlowDb({ dbLocal.dao().professional("p-giro")?.name }, { it == "Bruno Reis" }),
            )
            rotated.flowShows("Bruno Reis", "Salvar nome")
            flowSettle()
            assertEquals(
                "o que foi digitado depois de salvar não pode sumir ao girar",
                "Bruno Reis Neto",
                rotated.flowEditableText("Nome do profissional"),
            )

            // Depois que o nome salvo chegou, proNameBeingSaved foi limpo e trocas externas
            // voltam a atualizar o campo.
            runBlocking {
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-giro", "Otávio Prado", active = true),
                )
            }
            rotated.flowShows("Otávio Prado")
            assertEquals(
                "Otávio Prado",
                rotated.flowAwaitEditableText("Nome do profissional", "Otávio Prado"),
            )
            runBlocking {
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-giro", "Bruno Reis", active = true),
                )
            }
            rotated.flowShows("Bruno Reis")
            assertEquals(
                "Bruno Reis",
                rotated.flowAwaitEditableText("Nome do profissional", "Bruno Reis"),
            )
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving a new or edited service finishes saving and closes the sheet`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = OperationalDataFlows.from(dbLocal),
                database = dbLocal,
            )
            activity.flowShows("Serviços")
            activity.flowAwaitContentDescription("Adicionar serviço")

            // 1) Novo serviço: girar durante a gravação conclui no banco e fecha a folha.
            activity.flowClickByContentDescription("Adicionar serviço")
            activity.flowShows("Novo serviço", "Adicionar serviço")
            activity.flowSetText("Nome do serviço", "Corte Navalhado")
            activity.flowSetText("Duração em minutos", "40")
            activity.flowSetText("Preço em reais", "55,00")

            val rotatedAfterCreate: BarbeariaDefectsFlowActivity
            val createGate = hold.armWrite("services")
            try {
                activity.flowClick("Adicionar serviço")
                hold.awaitEntered(
                    createGate,
                    "esperava a gravação do novo serviço entrar no banco",
                )
                rotatedAfterCreate = recreateFlowActivity()
            } finally {
                hold.release(createGate)
            }

            val createdList = awaitFlowDb({ dbLocal.dao().services().first() }, { it.size == 1 })
            assertEquals(
                "a gravação do novo serviço tem de sobreviver ao giro",
                1,
                createdList.size,
            )
            val created = createdList.single()
            assertEquals("Corte Navalhado", created.name)
            assertEquals(40, created.durationMinutes)
            assertEquals(5_500L, created.priceCents)
            rotatedAfterCreate.flowShows("Corte Navalhado", "R$ 55")
            awaitFlowCondition("a folha de novo serviço deve fechar após o dado salvo chegar") {
                flowTexts(rotatedAfterCreate).none { it == "Novo serviço" }
            }

            // 2) Editar serviço: girar durante a gravação conclui o preço e fecha a folha.
            rotatedAfterCreate.flowClick("Corte Navalhado")
            rotatedAfterCreate.flowShows("Editar serviço", "Salvar serviço")
            rotatedAfterCreate.flowSetText("Preço em reais", "65,00")

            val rotatedAfterEdit: BarbeariaDefectsFlowActivity
            val editGate = hold.armWrite("services")
            try {
                rotatedAfterCreate.flowClick("Salvar serviço")
                hold.awaitEntered(
                    editGate,
                    "esperava a edição do serviço entrar no banco",
                )
                rotatedAfterEdit = recreateFlowActivity()
            } finally {
                hold.release(editGate)
            }

            assertEquals(
                "a edição do serviço tem de sobreviver ao giro",
                6_500L,
                awaitFlowDb({ dbLocal.dao().service(created.id)?.priceCents }, { it == 6_500L }),
            )
            rotatedAfterEdit.flowShows("Corte Navalhado", "R$ 65")
            awaitFlowCondition("a folha de editar serviço deve fechar após o dado salvo chegar") {
                flowTexts(rotatedAfterEdit).none { it == "Editar serviço" }
            }
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving an unchanged service closes the sheet on success and keeps it open with error on failure`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            val original = ServiceEntity(
                "s-unchanged-ok",
                "Corte clássico",
                30,
                4_000L,
                active = true,
            )
            runBlocking {
                dbLocal.dao().saveService(original)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(original)) },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Corte clássico", "R$ 40")

            // 1) Sucesso sem alterar nada: após rotação a folha fecha com "Serviço salvo.".
            activity.flowClick("Corte clássico")
            activity.flowShows("Editar serviço", "Salvar serviço")
            val rotatedSuccess: BarbeariaDefectsFlowActivity
            val okGate = hold.armWrite("services")
            try {
                activity.flowClick("Salvar serviço")
                hold.awaitEntered(
                    okGate,
                    "esperava a gravação do serviço entrar no banco",
                )
                rotatedSuccess = recreateFlowActivity()
            } finally {
                hold.release(okGate)
            }
            rotatedSuccess.flowShows("Serviço salvo.", "Corte clássico", "R$ 40")
            awaitFlowCondition(
                "a folha de editar serviço sem alterações deve fechar após rotação com sucesso",
            ) { flowTexts(rotatedSuccess).none { it == "Editar serviço" } }

            // 2) Falha por duplicidade já no banco (fora do Flow): intercepta SELECT e exibe erro.
            rotatedSuccess.flowClick("Corte clássico")
            rotatedSuccess.flowShows("Editar serviço", "Salvar serviço")
            runBlocking {
                dbLocal.dao().saveService(
                    ServiceEntity("s-unchanged-dup", "Corte clássico", 45, 5_000L, active = true),
                )
            }
            val rotatedFailure: BarbeariaDefectsFlowActivity
            val failGate = hold.armSelect("services")
            try {
                rotatedSuccess.flowClick("Salvar serviço")
                hold.awaitEntered(
                    failGate,
                    "esperava a checagem de duplicidade do serviço entrar na transação",
                )
                rotatedFailure = recreateFlowActivity()
            } finally {
                hold.release(failGate)
            }

            assertNotNull(awaitFlowDb({ dbLocal.dao().service("s-unchanged-dup") }, { it != null }))
            val expectedError = "Já existe um serviço com esse nome."
            rotatedFailure.flowAssertShownOnlyInsideOverlay(expectedError)
            rotatedFailure.flowShows("Editar serviço", "Salvar serviço")
            val errorCount = flowRoots(rotatedFailure).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == expectedError }
                }
            }
            assertEquals("o erro precisa aparecer uma vez só", 1, errorCount)
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving working hours or a time block finishes saving and clears the draft`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-jornada", "Fábio Neves", active = true),
                )
            }

            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = OperationalDataFlows.from(dbLocal),
                database = dbLocal,
            )
            activity.flowShows("Fábio Neves")
            activity.flowClick("Fábio Neves")
            activity.flowShows("Jornada semanal")

            // 1) Salvar jornada: girar no meio conclui, limpa rascunho e sair não pergunta.
            activity.flowClickByContentDescription("Quarta-feira")
            assertTrue(activity.flowIsChipSelected("Quarta-feira"))

            val rotatedHours: BarbeariaDefectsFlowActivity
            val hoursGate = hold.armWrite("working_hours")
            try {
                activity.flowClick("Salvar jornada")
                hold.awaitEntered(hoursGate, "esperava a gravação da jornada entrar no banco")
                rotatedHours = recreateFlowActivity()
            } finally {
                hold.release(hoursGate)
            }

            val savedHours = awaitFlowDb(
                { dbLocal.dao().allWorkingHours().filter { it.professionalId == "p-jornada" } },
                { it.size == 1 },
            )
            assertEquals("a gravação da jornada tem de sobreviver ao giro", 1, savedHours.size)
            assertEquals(3, savedHours.single().dayOfWeek)
            rotatedHours.flowShows("Quarta-feira", "09:00–18:00")
            awaitFlowCondition("o chip precisa desmarcar quando a jornada salva chega") {
                !rotatedHours.flowIsChipSelected("Quarta-feira")
            }
            rotatedHours.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            rotatedHours.flowShows("Serviços", "Equipe")
            rotatedHours.flowDoesNotShow("Sair sem salvar?")

            // 2) Salvar bloqueio: girar no meio conclui, limpa rascunho e sair não pergunta.
            rotatedHours.flowClick("Fábio Neves")
            rotatedHours.flowClick("Folgas e bloqueios")
            rotatedHours.flowShows("Dia inteiro", "Salvar bloqueio")
            rotatedHours.flowClick("Dia inteiro")
            rotatedHours.flowShows("Início", "Fim")

            val rotatedBlock: BarbeariaDefectsFlowActivity
            val blockGate = hold.armWrite("time_blocks")
            try {
                rotatedHours.flowClick("Salvar bloqueio")
                hold.awaitEntered(blockGate, "esperava a gravação do bloqueio entrar no banco")
                rotatedBlock = recreateFlowActivity()
            } finally {
                hold.release(blockGate)
            }

            val savedBlocks = awaitFlowDb(
                { dbLocal.dao().allTimeBlocks().filter { it.professionalId == "p-jornada" } },
                { it.size == 1 },
            )
            assertEquals("a gravação do bloqueio tem de sobreviver ao giro", 1, savedBlocks.size)
            rotatedBlock.flowShows(
                "09:00 até 03/02/2031 18:00",
                "Bloqueio salvo. Confira os agendamentos já marcados.",
            )
            awaitFlowCondition("os campos de período devem voltar para Dia inteiro após salvar") {
                flowTexts(rotatedBlock).none { it == "Início" }
            }
            rotatedBlock.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            rotatedBlock.flowShows("Serviços", "Equipe")
            rotatedBlock.flowDoesNotShow("Sair sem salvar?")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while a professional name save fails clears the pending marker so leaving warns and restoring the real name leaves directly`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            val original = ProfessionalEntity("p-giro-falha", "Mateus Vieira", active = true)
            runBlocking {
                dbLocal.dao().saveProfessional(original)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(emptyList()) },
                professionals = { MutableStateFlow(listOf(original)) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Mateus Vieira")
            activity.flowClick("Mateus Vieira")
            activity.flowShows("Salvar nome")
            activity.flowSetText("Nome do profissional", "Mateus Braga")

            // Outro profissional já tem o nome no banco (fora do Flow): falha por duplicidade.
            runBlocking {
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-duplicado", "Mateus Braga", active = true),
                )
            }
            val rotated: BarbeariaDefectsFlowActivity
            val gate = hold.armSelect("professionals")
            try {
                activity.flowClick("Salvar nome")
                hold.awaitEntered(
                    gate,
                    "esperava a checagem de nome repetido entrar na transação",
                )
                rotated = recreateFlowActivity()
            } finally {
                hold.release(gate)
            }

            assertNotNull(
                awaitFlowDb({ dbLocal.dao().professional("p-duplicado") }, { it != null }),
            )
            rotated.flowShows("Salvar nome", "Já existe um profissional com esse nome.")
            flowSettle()
            assertEquals(
                "Mateus Vieira",
                runBlocking { dbLocal.dao().professional("p-giro-falha")?.name },
            )
            assertEquals("Mateus Braga", rotated.flowEditableText("Nome do profissional"))

            // 1) Sair com o nome não salvo precisa perguntar "Sair sem salvar?".
            rotated.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            rotated.flowShows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            rotated.flowClick("Continuar editando")
            rotated.flowDoesNotShow("Sair sem salvar?")
            assertEquals("Mateus Braga", rotated.flowEditableText("Nome do profissional"))

            // 2) Digitar de volta o nome verdadeiro do banco precisa sair direto sem perguntar.
            rotated.flowSetText("Nome do profissional", "Mateus Vieira")
            rotated.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            rotated.flowShows("Serviços", "Equipe", "Mateus Vieira")
            rotated.flowDoesNotShow("Sair sem salvar?")
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while a professional name save succeeds still preserves extra typing and leaves directly when unchanged`() {
        val hold = QueryHold()
        val dbLocal = openQueryControlledDb(hold)
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-giro-ok-1", "Marcos Silva", active = true),
                )
                dbLocal.dao().saveProfessional(
                    ProfessionalEntity("p-giro-ok-2", "Renan Costa", active = true),
                )
            }
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = OperationalDataFlows.from(dbLocal),
                database = dbLocal,
            )
            activity.flowShows("Marcos Silva", "Renan Costa")

            // 1) Gira no meio da gravação com digitação extra: preserva texto e sai direto.
            activity.flowClick("Marcos Silva")
            activity.flowShows("Salvar nome")
            activity.flowSetText("Nome do profissional", "Marcos Prado")

            val rotated: BarbeariaDefectsFlowActivity
            val firstGate = hold.armWrite("professionals")
            try {
                activity.flowClick("Salvar nome")
                hold.awaitEntered(firstGate, "esperava a gravação do nome entrar no banco")
                activity.flowSetText("Nome do profissional", "Marcos Prado Jr")
                rotated = recreateFlowActivity()
            } finally {
                hold.release(firstGate)
            }

            assertEquals(
                "Marcos Prado",
                awaitFlowDb(
                    { dbLocal.dao().professional("p-giro-ok-1")?.name },
                    { it == "Marcos Prado" },
                ),
            )
            rotated.flowShows("Marcos Prado", "Salvar nome")
            flowSettle()
            assertEquals("Marcos Prado Jr", rotated.flowEditableText("Nome do profissional"))

            rotated.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            rotated.flowShows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            rotated.flowClick("Continuar editando")
            rotated.flowDoesNotShow("Sair sem salvar?")

            rotated.flowSetText("Nome do profissional", "Marcos Prado")
            rotated.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            rotated.flowShows("Serviços", "Equipe", "Marcos Prado")
            rotated.flowDoesNotShow("Sair sem salvar?")

            // 2) Sem giro, enquanto grava, digitar e voltar ao nome em gravação sai direto.
            rotated.flowClick("Renan Costa")
            rotated.flowShows("Salvar nome")
            rotated.flowSetText("Nome do profissional", "Renan Souza")

            val secondGate = hold.armWrite("professionals")
            try {
                rotated.flowClick("Salvar nome")
                hold.awaitEntered(
                    secondGate,
                    "esperava a segunda gravação do nome entrar no banco",
                )
                rotated.flowSetText("Nome do profissional", "Renan Souza Neto")
                rotated.flowSetText("Nome do profissional", "Renan Souza")
                rotated.onBackPressedDispatcher.onBackPressed()
                flowSettle()
                rotated.flowShows("Serviços", "Equipe")
                rotated.flowDoesNotShow("Sair sem salvar?")
            } finally {
                hold.release(secondGate)
            }
            assertEquals(
                "Renan Souza",
                awaitFlowDb(
                    { dbLocal.dao().professional("p-giro-ok-2")?.name },
                    { it == "Renan Souza" },
                ),
            )
        } finally {
            closeQueryControlledDb(dbLocal, hold)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving time block clears draft and shows block notice once`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 4, 7)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val expectedNotice = "Bloqueio salvo. Confira os agendamentos já marcados."
        val segurarBloqueio = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarBloqueio.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-bloq-giro", "Mário Duarte", active = true))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Mário Duarte")
            activity.click("Mário Duarte")
            activity.click("Folgas e bloqueios")
            activity.shows("Dia inteiro", "Salvar bloqueio")
            activity.click("Dia inteiro")
            activity.shows("Início", "Fim")

            val rotated: ShellTestActivity
            try {
                segurarBloqueio.set(true)
                activity.click("Salvar bloqueio")
                assertTrue("esperava a gravação do bloqueio entrar em NonCancellable", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            val savedBlocks = awaitDb({ db.dao().allTimeBlocks().filter { it.professionalId == "p-bloq-giro" } }, { it.size == 1 })
            assertEquals(1, savedBlocks.size)
            rotated.shows("09:00 até 07/04/2031 18:00", expectedNotice)
            assertTrue("os campos de período devem voltar para Dia inteiro após salvar", awaitCondition { texts(rotated).none { it == "Início" } })
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedNotice }
                }
            }
            assertEquals("a ressalva do bloqueio precisa aparecer uma vez só", 1, noticeCount)

            // Ressalva (WARNING) não fecha sozinha após 4s, e após dispensar não reaparece ao girar de novo.
            repeat(15) { settle() }
            rotated.shows(expectedNotice)
            rotated.click(expectedNotice)
            rotated.doesNotShow(expectedNotice)
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("09:00 até 07/04/2031 18:00")
            rotatedAgain.doesNotShow(expectedNotice)
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while repricing service with future appointments closes sheet and shows price notice once`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 4, 14)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val hourMs = 3_600_000L
        val halfHourMs = 1_800_000L
        val expectedNotice = "Serviço salvo. Os 2 horários já marcados continuam com o preço antigo."
        val segurarPreco = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        barbeariaNowEpochMs = {
            if (segurarPreco.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c-preco-giro", "Cláudio Lima", "34995556677"))
                db.dao().saveService(ServiceEntity("s-preco-giro", "Barba e bigode", 30, 3_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p-preco-giro", "Gerson", active = true))
                db.dao().insertAppointment(
                    AppointmentEntity("a-pg-1", "c-preco-giro", "p-preco-giro", "s-preco-giro", fakeNow + hourMs, fakeNow + hourMs + halfHourMs, "CONFIRMED", priceCents = 3_500L),
                )
                db.dao().insertAppointment(
                    AppointmentEntity("a-pg-2", "c-preco-giro", "p-preco-giro", "s-preco-giro", fakeNow + 2 * hourMs, fakeNow + 2 * hourMs + halfHourMs, "CONFIRMED", priceCents = 3_500L),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Barba e bigode")
            activity.click("Barba e bigode")
            activity.shows("Editar serviço", "Salvar serviço")
            activity.setText("Preço em reais", "50,00")

            val rotated: ShellTestActivity
            try {
                segurarPreco.set(true)
                activity.click("Salvar serviço")
                assertTrue("esperava a gravação do serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals(5_000L, awaitDb({ db.dao().service("s-preco-giro")?.priceCents }, { it == 5_000L }))
            assertEquals(3_500L, runBlocking { db.dao().appointment("a-pg-1")?.priceCents })
            assertEquals(3_500L, runBlocking { db.dao().appointment("a-pg-2")?.priceCents })
            rotated.shows("Barba e bigode", "R$ 50", expectedNotice)
            assertTrue("a folha de editar serviço precisa fechar sozinha após salvar", awaitCondition { texts(rotated).none { it == "Editar serviço" } })
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedNotice }
                }
            }
            assertEquals("a ressalva de preço antigo precisa aparecer uma vez só", 1, noticeCount)

            // Ressalva (WARNING) não fecha sozinha após 4s; ao dispensar e girar não reaparece, e abrir a folha depois não fecha sozinha.
            repeat(15) { settle() }
            rotated.shows(expectedNotice)
            rotated.click(expectedNotice)
            rotated.doesNotShow(expectedNotice)
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("Barba e bigode", "R$ 50")
            rotatedAgain.doesNotShow(expectedNotice)
            rotatedAgain.click("Barba e bigode")
            rotatedAgain.shows("Editar serviço", "Salvar serviço")
            settle()
            rotatedAgain.shows("Editar serviço", "Salvar serviço")
        } finally {
            soltar.countDown()
            barbeariaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving duplicate service name shows duplicate error once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val visivel = ServiceEntity("s-dup-giro-1", "Corte navalhado", 30, 4_000L, active = true)
            val jaNoBanco = ServiceEntity("s-dup-giro-2", "Platinado", 45, 8_000L, active = true)
            runBlocking {
                dbLocal.dao().saveService(visivel)
                dbLocal.dao().saveService(jaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(visivel)) },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Corte navalhado")
            activity.flowClickByContentDescription("Adicionar serviço")
            activity.flowShows("Novo serviço", "Adicionar serviço")
            activity.flowSetText("Nome do serviço", "Platinado")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Adicionar serviço")
                assertTrue("esperava a gravação do serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um serviço com esse nome."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Novo serviço", "Adicionar serviço")
            assertEquals(
                "serviço repetido não pode ter sido gravado",
                1,
                runBlocking { dbLocal.dao().services().first().count { it.name == "Platinado" } },
            )
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de serviço repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving duplicate professional name shows duplicate error once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("professionals", ignoreCase = true) &&
                        sql.contains("ORDER BY", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val proVisivel = ProfessionalEntity("p-nome-giro-1", "Davi Moura", active = true)
            val proJaNoBanco = ProfessionalEntity("p-nome-giro-2", "Luan Teles", active = true)
            runBlocking {
                dbLocal.dao().saveProfessional(proVisivel)
                dbLocal.dao().saveProfessional(proJaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(emptyList()) },
                professionals = { MutableStateFlow(listOf(proVisivel)) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Davi Moura")
            activity.flowClick("Davi Moura")
            activity.flowShows("Salvar nome")
            activity.flowSetText("Nome do profissional", "Luan Teles")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Salvar nome")
                assertTrue("esperava a gravação do nome entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um profissional com esse nome."
            rotated.flowShows(expectedError)
            assertEquals("Davi Moura", runBlocking { dbLocal.dao().professional("p-nome-giro-1")?.name })
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de profissional repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving refused overlapping time block shows error once`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 5, 5)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val (existingStart, existingEnd) = scheduleBlockRange(monday, zone, allDay = true, start = 0, end = 0)
        val expectedError = "Já existe um bloqueio nesse período."
        val segurarBloqueio = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarBloqueio.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-bloq-recusa", "Otávio Cunha", active = true))
                db.dao().saveTimeBlock(TimeBlockEntity("b-bloq-recusa", "p-bloq-recusa", existingStart, existingEnd, "Folga — dia inteiro"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Otávio Cunha")
            activity.click("Otávio Cunha")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 05/05/2031", "Dia inteiro", "Salvar bloqueio")

            val rotated: ShellTestActivity
            try {
                segurarBloqueio.set(true)
                activity.click("Salvar bloqueio")
                assertTrue("esperava a gravação do bloqueio entrar em NonCancellable", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            rotated.shows(expectedError)
            assertEquals(
                "bloqueio recusado não pode ter sido gravado",
                1,
                runBlocking { db.dao().allTimeBlocks().count { it.professionalId == "p-bloq-recusa" } },
            )
            val errorCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de bloqueio recusado precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while checking working hours conflict warns nothing was saved and the next tap asks again`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 5, 12)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(monday, LocalTime.of(12, 15)).atZone(zone).toInstant().toEpochMilli()
        val expectedMsg =
            "1 cliente já marcado fora da nova jornada. Os agendamentos continuam marcados; avise os clientes ou remarque."
        val segurarJornada = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarJornada.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-jorn-conf", "Henrique Bastos", active = true))
                db.dao().saveService(ServiceEntity("s-jorn-conf", "Corte clássico", 30, 4_500L, active = true))
                db.dao().saveClient(ClientEntity("c-jorn-conf", "Rômulo Dias", "34992223344"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-jorn-conf", "p-jorn-conf", 1, 9 * 60, 18 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-jorn-conf", "c-jorn-conf", "p-jorn-conf", "s-jorn-conf", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Henrique Bastos")
            activity.click("Henrique Bastos")
            activity.shows("Segunda-feira", "09:00–18:00")
            activity.awaitContentDescription("Editar horário de Segunda-feira, 09:00–18:00")
            activity.clickByContentDescription("Editar horário de Segunda-feira, 09:00–18:00")
            activity.shows("Tem intervalo?", "Salvar alteração")
            activity.click("Tem intervalo?")
            activity.shows("Início do intervalo", "Fim do intervalo")

            val rotated: ShellTestActivity
            try {
                segurarJornada.set(true)
                activity.click("Salvar alteração")
                assertTrue("esperava a verificação da jornada entrar em NonCancellable", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            rotated.shows(QUESTION_LOST_NOTICE)
            rotated.doesNotShow("Salvar jornada?")
            assertEquals(
                "jornada não pode ter sido gravada antes de confirmar",
                listOf(9 * 60 to 18 * 60),
                runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p-jorn-conf" }.map { it.startMinute to it.endMinute } },
            )

            rotated.click("Salvar alteração")
            rotated.shows("Salvar jornada?", expectedMsg, "Confirmar", "Voltar")
            rotated.click("Confirmar")
            rotated.doesNotShow("Salvar jornada?")
            val savedHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p-jorn-conf" } }, { it.size == 2 })
            assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 18 * 60), savedHours.map { it.startMinute to it.endMinute })
            rotated.shows("Jornada salva. Agendamentos existentes foram preservados.")
            assertNotNull(runBlocking { db.dao().appointment("a-jorn-conf") })
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while saving duplicate new professional shows duplicate error only inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("professionals", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val proVisivel = ProfessionalEntity("p-novo-dup-1", "Sérgio Braga", active = true)
            val proJaNoBanco = ProfessionalEntity("p-novo-dup-2", "Murilo Teles", active = true)
            runBlocking {
                dbLocal.dao().saveProfessional(proVisivel)
                dbLocal.dao().saveProfessional(proJaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(emptyList()) },
                professionals = { MutableStateFlow(listOf(proVisivel)) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Serviços", "Equipe", "Sérgio Braga")
            activity.flowClickByContentDescription("Adicionar profissional")
            activity.flowShows("Novo profissional", "Adicionar profissional")
            activity.flowSetText("Nome do profissional", "Murilo Teles")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Adicionar profissional")
                assertTrue("esperava a gravação do novo profissional entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um profissional com esse nome."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Novo profissional", "Adicionar profissional")
            assertEquals(
                "profissional repetido não pode ter sido gravado",
                1,
                runBlocking { dbLocal.dao().professionals().first().count { it.name == "Murilo Teles" } },
            )
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de profissional repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while editing service with duplicate name shows error only inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val editado = ServiceEntity("s-edit-dup-1", "Corte social", 30, 4_000L, active = true)
            val jaNoBanco = ServiceEntity("s-edit-dup-2", "Hidratação", 40, 6_000L, active = true)
            runBlocking {
                dbLocal.dao().saveService(editado)
                dbLocal.dao().saveService(jaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(editado)) },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Corte social")
            activity.flowClick("Corte social")
            activity.flowShows("Editar serviço", "Salvar serviço")
            activity.flowSetText("Nome do serviço", "Hidratação")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Salvar serviço")
                assertTrue("esperava a edição do serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um serviço com esse nome."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Editar serviço", "Salvar serviço")
            assertEquals("Corte social", runBlocking { dbLocal.dao().service("s-edit-dup-1")?.name })
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de serviço repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while deactivating last active service and reactivating with pending edit keeps notices inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarGravacao = AtomicBoolean(false)
        val gravando = AtomicReference(CountDownLatch(1))
        val soltar = AtomicReference(CountDownLatch(1))
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurarGravacao.compareAndSet(true, false)
                    ) {
                        gravando.get().countDown()
                        soltar.get().segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val unico = ServiceEntity("s-ult-giro", "Barba desenhada", 25, 3_500L, active = true)
            runBlocking { dbLocal.dao().saveService(unico) }
            val flows = OperationalDataFlows(
                services = { dbLocal.dao().services() },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Barba desenhada")
            activity.flowClick("Barba desenhada")
            activity.flowShows("Editar serviço", "Serviço ativo")

            // 1) Desligar o último serviço ativo durante o giro: grava e mostra o alerta do robô dentro da folha.
            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarGravacao.set(true)
                activity.flowClick("Serviço ativo")
                assertTrue("esperava a desativação do serviço entrar no banco", gravando.get().await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.get().countDown()
            }

            assertEquals(false, awaitFlowDb({ dbLocal.dao().service("s-ult-giro")?.active }, { it == false }))
            val expectedDeactivate =
                "Serviço atualizado. Agendamentos existentes foram preservados. $NO_ACTIVE_SERVICE_ROBOT_WARNING"
            rotated.flowAssertShownOnlyInsideOverlay(expectedDeactivate)
            val deactivateCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedDeactivate }
                }
            }
            assertEquals("o aviso de desligar o último serviço precisa aparecer uma vez só", 1, deactivateCount)

            // 2) Com edição pendente, religar durante outro giro: grava active=true e avisa dentro da folha.
            rotated.flowAwaitEnabled("Serviço ativo")
            rotated.flowSetText("Nome do serviço", "Barba desenhada VIP")
            gravando.set(CountDownLatch(1))
            soltar.set(CountDownLatch(1))
            val rotatedAgain: BarbeariaDefectsFlowActivity
            try {
                segurarGravacao.set(true)
                rotated.flowClick("Serviço ativo")
                assertTrue("esperava a reativação do serviço entrar no banco", gravando.get().await(10, TimeUnit.SECONDS))
                rotatedAgain = recreateFlowActivity()
            } finally {
                soltar.get().countDown()
            }

            assertEquals(true, awaitFlowDb({ dbLocal.dao().service("s-ult-giro")?.active }, { it == true }))
            assertEquals("Barba desenhada", runBlocking { dbLocal.dao().service("s-ult-giro")?.name })
            val expectedReactivate = "Serviço ativado. Falta salvar as outras mudanças."
            rotatedAgain.flowAssertShownOnlyInsideOverlay(expectedReactivate)
            val reactivateCount = flowRoots(rotatedAgain).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedReactivate }
                }
            }
            assertEquals("o aviso de reativar serviço precisa aparecer uma vez só", 1, reactivateCount)
        } finally {
            soltar.get().countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while checking deactivate service conflict does not deactivate and warns inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val zone = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2031, 5, 15)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        val segurarConsulta = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("appointments", ignoreCase = true) &&
                        segurarConsulta.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        barbeariaNowEpochMs = { fakeNow }
        try {
            val servico = ServiceEntity("s-conf-giro", "Degradê navalhado", 30, 4_500L, active = true)
            runBlocking {
                dbLocal.dao().saveService(servico)
                dbLocal.dao().saveProfessional(ProfessionalEntity("p-conf-giro", "Renan Costa", active = true))
                dbLocal.dao().saveClient(ClientEntity("c-conf-giro", "Tiago Prado", "34993334455"))
                dbLocal.dao().insertAppointment(
                    AppointmentEntity("a-conf-giro", "c-conf-giro", "p-conf-giro", "s-conf-giro", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }
            val flows = OperationalDataFlows(
                services = { dbLocal.dao().services() },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Degradê navalhado")
            activity.flowClick("Degradê navalhado")
            activity.flowShows("Editar serviço", "Serviço ativo")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarConsulta.set(true)
                activity.flowClick("Serviço ativo")
                assertTrue("esperava a consulta de horários futuros entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals(
                "serviço com horário futuro não pode desativar sem confirmação",
                true,
                runBlocking { dbLocal.dao().service("s-conf-giro")?.active },
            )
            rotated.flowAssertShownOnlyInsideOverlay(QUESTION_LOST_NOTICE)
            rotated.flowDoesNotShow("Desativar serviço?")

            rotated.flowAwaitEnabled("Serviço ativo")
            rotated.flowClick("Serviço ativo")
            rotated.flowShows("Desativar serviço?", "Desativar")
        } finally {
            soltar.countDown()
            barbeariaNowEpochMs = System::currentTimeMillis
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while checking working hours removal conflict warns nothing was saved and the next tap asks again`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 5, 19)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val expectedMsg =
            "1 cliente já marcado nesse expediente. Os agendamentos continuam marcados; avise os clientes ou remarque."
        val segurarContagem = AtomicBoolean(false)
        val contando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarContagem.compareAndSet(true, false)) {
                contando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-rem-exp", "Cláudio Rezende", active = true))
                db.dao().saveService(ServiceEntity("s-rem-exp", "Corte navalhado", 30, 4_500L, active = true))
                db.dao().saveClient(ClientEntity("c-rem-exp", "Fábio Nogueira", "34994445566"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-rem-seg", "p-rem-exp", 1, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-rem-ter", "p-rem-exp", 2, 9 * 60, 18 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-rem-exp", "c-rem-exp", "p-rem-exp", "s-rem-exp", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Cláudio Rezende")
            activity.click("Cláudio Rezende")
            activity.shows("Segunda-feira", "09:00–18:00")
            activity.awaitEnabledByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")

            val rotated: ShellTestActivity
            try {
                segurarContagem.set(true)
                activity.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
                assertTrue("esperava a contagem da remoção entrar na transação", contando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            rotated.shows(QUESTION_LOST_NOTICE)
            rotated.doesNotShow("Remover horário?", "Confirmar remoção")
            assertEquals(
                "expediente não pode ter sido removido antes de confirmar",
                listOf("w-rem-seg", "w-rem-ter"),
                runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p-rem-exp" }.map { it.id }.sorted() },
            )

            rotated.awaitEnabledByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
            rotated.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
            rotated.shows("Remover horário?", expectedMsg, "Confirmar", "Voltar")
            rotated.click("Confirmar")
            rotated.doesNotShow("Remover horário?")
            val remaining = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p-rem-exp" } }, { it.size == 1 })
            assertEquals(listOf("w-rem-ter"), remaining.map { it.id })
            rotated.shows("Horário removido.")
            assertNotNull(runBlocking { db.dao().appointment("a-rem-exp") })
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
