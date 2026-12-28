package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.activation.TRIAL_EXPIRED_MESSAGE
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.GuiaStepCard
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.calcularDelayProximoMinuto
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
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
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de acessibilidade, ticker e duplo-toque do lote 05102-hoje-guia-a11y
 * cobrindo exclusivamente [HojeScreen] e [GuiaStepCard] (GuiaComponents).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
class HojeGuiaA11yPolish05102Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val defaultNow: Long = epoch(day, 9, 0)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        ActivationRuntime.resetForTest()
        hojeNowEpochMs = { defaultNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
        ActivationRuntime.resetForTest()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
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

    private fun newTestKeys(): TestKeys {
        val dir = File(context.cacheDir, "hoje-guia-05102-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += dir
        return TestKeys(dir)
    }

    private fun prepareExpiredTrial() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val trialStart = Instant.parse("2031-02-01T12:00:00Z")
        val trialEnd = trialStart.plus(Duration.ofDays(7))
        var clockNow = trialStart
        val activation = ActivationController(
            MemoryActivationStore(),
            keys.verifier,
            { deviceId },
            MemoryClockStore(),
        ) { clockNow }
        runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.trialToken(deviceId, trialStart, trialEnd)))
        }
        clockNow = trialEnd.plusSeconds(5)
        ActivationRuntime.setForTest(activation)
        MessagingSettings(context).apply {
            operationalEnabled = false
            setListenerConnected(false)
            paused = true
        }
    }

    private fun prepareActiveRobot() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = newTestKeys()
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activation = ActivationController(MemoryActivationStore(), keys.verifier) { deviceId }
        runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.issuer().issue(deviceId)))
        }
        ActivationRuntime.setForTest(activation)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
            },
        )
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessagingSettings(context).apply {
            operationalEnabled = true
            setListenerConnected(true)
            paused = false
        }
    }

    private fun seedPausedConversations(database: AppDatabase, count: Int) {
        runBlocking {
            database.withTransaction {
                for (i in 1..count) {
                    val clientId = "c-$i"
                    val conversationId = "wa:" + i.toString().padStart(64, '0')
                    database.dao().saveClient(
                        ClientEntity(clientId, "Cliente $i", "", source = "whatsapp", nameConfirmed = true),
                    )
                    database.dao().saveMessagingBinding(
                        MessagingBindingEntity(
                            conversationId = conversationId,
                            displayLabel = "Cliente $i",
                            clientId = clientId,
                            paused = true,
                            lastSeenAt = defaultNow - 60_000L,
                            invalidStreak = 3,
                        ),
                    )
                }
            }
        }
    }

    private fun readyAppData(appointments: List<AppointmentEntity> = emptyList()): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael Nogueira", active = true)),
        clients = listOf(ClientEntity("c1", "Maria Clara", "34991234567")),
        appointments = appointments,
        workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

    private fun hostIdle(onNavigate: (Destination) -> Unit = {}): ScreenHost = ScreenHost(
        busy = false,
        execute = {},
        navigate = onNavigate,
        onOpenAppointment = {},
    )

    private fun awaitText(expected: String) {
        var tries = 0
        while (tries++ < 200) {
            if (texts().any { it == expected }) return
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando '$expected'; textos=${texts()}", texts().any { it == expected })
    }

    private fun scrollUntilText(expected: String) {
        var tries = 0
        while (texts().none { it == expected } && tries++ < 20) {
            val scrollable = allNodes().filter {
                it.config.contains(SemanticsActions.ScrollBy) &&
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            }.maxByOrNull { it.size.height } ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            val moved = scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(180f, remaining)) == true
            if (!moved) break
            settle()
        }
        assertTrue("esperava '$expected' após rolar; textos=${texts()}", texts().any { it == expected })
    }

    @Test(timeout = 30_000)
    fun `calcularDelayProximoMinuto aligns to exact minute boundary and guards bounds`() {
        assertEquals(60_000L, calcularDelayProximoMinuto(0L))
        assertEquals(60_000L, calcularDelayProximoMinuto(1_800_000L))
        assertEquals(45_000L, calcularDelayProximoMinuto(15_000L))
        assertEquals(59_999L, calcularDelayProximoMinuto(1L))
        assertEquals(1_000L, calcularDelayProximoMinuto(59_500L))
        assertEquals(1_000L, calcularDelayProximoMinuto(59_999L))
        assertEquals(1_000L, calcularDelayProximoMinuto(-1_000L))
        assertEquals(60_000L, calcularDelayProximoMinuto(-60_000L))
    }

    @Test(timeout = 30_000)
    fun `HojeScreen stops clock ticker after first aligned check when relogioCongelado`() {
        val database = openInMemoryDb()
        var clockReads = 0
        val frozenAt = epoch(day, 9, 0) + 45_000L
        hojeNowEpochMs = {
            clockReads++
            frozenAt
        }

        mostrar {
            HojeScreen(db = database, data = readyAppData(), host = hostIdle())
        }
        val readsAfterMount = clockReads

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(15_000L))
        settle()
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            settle()
        }
        assertEquals(
            "relógio congelado deve encerrar o loop após a 1ª checagem alinhada sem queimar ticks",
            readsAfterMount + 1,
            clockReads,
        )
    }

    @Test(timeout = 30_000)
    fun `HojeScreen updates countdown at exact minute boundary when clock advances`() {
        val database = openInMemoryDb()
        var currentNow = epoch(day, 9, 0) + 45_000L
        hojeNowEpochMs = { currentNow }
        val start0901 = epoch(day, 9, 1)
        val appointment = AppointmentEntity("a1", "c1", "p1", "s1", start0901, start0901 + 1_800_000L, "CONFIRMED", 4_500L)

        mostrar {
            HojeScreen(db = database, data = readyAppData(listOf(appointment)), host = hostIdle())
        }
        scrollUntilText("em 1 min")
        mostra("em 1 min")

        currentNow = epoch(day, 9, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(15_000L))
        settle()

        mostra("agora")
        naoMostra("em 1 min")
    }

    @Test(timeout = 30_000)
    fun `HojeScreen MISSING_ACTIVATION shareDeviceCode ignores rapid double tap within 800ms and allows after cooldown`() {
        Assume.assumeFalse("versão Play não mostra Enviar meu código", BuildConfig.PLAY_DISTRIBUTION)
        prepareExpiredTrial()
        val database = openInMemoryDb()
        val destinations = mutableListOf<Destination>()
        var shareAttempts = 0

        mostrar {
            val baseContext = LocalContext.current
            val captureContext = object : ContextWrapper(baseContext) {
                override fun startActivity(intent: Intent) {
                    if (intent.action == Intent.ACTION_CHOOSER) {
                        shareAttempts++
                        return
                    }
                    super.startActivity(intent)
                }
            }
            CompositionLocalProvider(LocalContext provides captureContext) {
                HojeScreen(
                    db = database,
                    data = readyAppData(),
                    host = hostIdle(onNavigate = { destinations += it }),
                )
            }
        }

        awaitText(TRIAL_EXPIRED_MESSAGE)
        mostra("Enviar meu código")

        clicar("Enviar meu código")
        assertEquals(1, shareAttempts)
        assertTrue(destinations.isEmpty())

        clicar("Enviar meu código")
        assertEquals("2º toque dentro de 800ms não deve reabrir o compartilhamento", 1, shareAttempts)
        assertTrue(destinations.isEmpty())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))

        clicar("Enviar meu código")
        assertEquals("toque após 800ms deve voltar a compartilhar", 2, shareAttempts)
        assertTrue(destinations.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `HojeScreen MISSING_ACTIVATION shareDeviceCode fallback to Ativacao respects tapGuard`() {
        Assume.assumeFalse("versão Play não mostra Enviar meu código", BuildConfig.PLAY_DISTRIBUTION)
        prepareExpiredTrial()
        val database = openInMemoryDb()
        val destinations = mutableListOf<Destination>()
        var shareAttempts = 0

        mostrar {
            val baseContext = LocalContext.current
            val failingShareContext = object : ContextWrapper(baseContext) {
                override fun startActivity(intent: Intent) {
                    if (intent.action == Intent.ACTION_CHOOSER) {
                        shareAttempts++
                        throw ActivityNotFoundException("sem app para enviar")
                    }
                    super.startActivity(intent)
                }
            }
            CompositionLocalProvider(LocalContext provides failingShareContext) {
                HojeScreen(
                    db = database,
                    data = readyAppData(),
                    host = hostIdle(onNavigate = { destinations += it }),
                )
            }
        }

        awaitText(TRIAL_EXPIRED_MESSAGE)

        clicar("Enviar meu código")
        assertEquals(1, shareAttempts)
        assertEquals(listOf<Destination>(Destination.InstalacaoItem(InstallItem.ATIVACAO)), destinations)

        clicar("Enviar meu código")
        assertEquals("2º toque dentro de 800ms não deve tentar enviar nem navegar de novo", 1, shareAttempts)
        assertEquals(1, destinations.size)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))

        clicar("Enviar meu código")
        assertEquals(2, shareAttempts)
        assertEquals(2, destinations.size)
    }

    @Test(timeout = 30_000)
    fun `ConversationsAttentionCard clears badge from merged semantics while keeping unmerged badge measurable`() {
        prepareActiveRobot()
        val database = openInMemoryDb()
        seedPausedConversations(database, count = 3)

        mostrar(fontScale = 2.0f) {
            HojeScreen(db = database, data = readyAppData(), host = hostIdle())
        }
        awaitText("3 conversas precisam de você")

        val card = clickableWithText("Conversas esperando você")
        val mergedTexts = card.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue("cartão deve anunciar o título", "Conversas esperando você" in mergedTexts)
        assertTrue("cartão deve anunciar o resumo completo", "3 conversas precisam de você" in mergedTexts)
        assertFalse("badge decorativo '3' não pode ser anunciado duas vezes na árvore mesclada; textos=$mergedTexts", "3" in mergedTexts)
        assertTrue(
            "nenhum nó mesclado deve expor o badge '3' avulso",
            allNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "3" }
            },
        )

        val unmergedBadge = unmergedTextInside("3", card.boundsInRoot)
        confereInteiro(unmergedBadge, "badge '3' em 320dp 2.0x")
    }

    @Test(timeout = 30_000)
    fun `GuiaStepCard merges informative cards in FEITO and FUTURO and keeps GuiaCardTitleText intact at 320dp 2_0x`() {
        val doneTitle = "Notificações autorizadas"
        val futureWithExpTitle = "Configurações pendentes"
        val futureWithExpBody = "Abra os ajustes do aparelho para continuar."
        val futureCompactTitle = "Atendimento automático"

        mostrar(fontScale = 2.0f) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GuiaStepCard(
                    number = 1,
                    title = doneTitle,
                    explanation = "Tudo liberado.",
                    state = EstadoPasso.FEITO,
                    errorMessage = null,
                    actionContent = {},
                )
                GuiaStepCard(
                    number = 2,
                    title = futureWithExpTitle,
                    explanation = futureWithExpBody,
                    state = EstadoPasso.FUTURO,
                    errorMessage = null,
                    showFutureExplanation = true,
                    actionContent = {},
                )
                GuiaStepCard(
                    number = 3,
                    title = futureCompactTitle,
                    explanation = "Último passo.",
                    state = EstadoPasso.FUTURO,
                    errorMessage = null,
                    showFutureExplanation = false,
                    actionContent = {},
                )
            }
        }

        val doneCard = nodeWithText(doneTitle)
        assertEquals("Feito", doneCard.config.getOrNull(SemanticsProperties.StateDescription))
        val doneTexts = doneCard.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue("cartão FEITO mesclado deve incluir título e 'Feito'; veio=$doneTexts", doneTitle in doneTexts && "Feito" in doneTexts)
        assertTrue("cartão FEITO informativo deve mesclar descendentes", doneCard.children.isEmpty())

        val futureWithExpCard = nodeWithText(futureWithExpTitle)
        assertEquals("Próximo passo", futureWithExpCard.config.getOrNull(SemanticsProperties.StateDescription))
        val futureExpTexts = futureWithExpCard.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "cartão FUTURO com explicação deve mesclar número, título e explicação; veio=$futureExpTexts",
            "2" in futureExpTexts && futureWithExpTitle in futureExpTexts && futureWithExpBody in futureExpTexts,
        )
        assertTrue("cartão FUTURO informativo deve mesclar descendentes", futureWithExpCard.children.isEmpty())

        val futureCompactCard = nodeWithText(futureCompactTitle)
        assertEquals("Próximo passo", futureCompactCard.config.getOrNull(SemanticsProperties.StateDescription))
        val futureCompactTexts = futureCompactCard.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "cartão FUTURO compacto deve mesclar número e título; veio=$futureCompactTexts",
            "3" in futureCompactTexts && futureCompactTitle in futureCompactTexts,
        )
        assertTrue("cartão FUTURO compacto informativo deve mesclar descendentes", futureCompactCard.children.isEmpty())

        confereInteiro(textoSolto(doneTitle), "GuiaStepCard FEITO 320dp 2.0x")
        confereInteiro(textoSolto(futureWithExpTitle), "GuiaStepCard FUTURO com explicação 320dp 2.0x")
        confereInteiro(textoSolto(futureCompactTitle), "GuiaStepCard FUTURO compacto 320dp 2.0x")
    }

    @Test(timeout = 30_000)
    fun `GuiaStepCard in ATUAL merges header without swallowing action buttons and preserves compact clicks`() {
        var atualClicks = 0
        var compactDoneClicks = 0
        var compactFutureClicks = 0

        mostrar(fontScale = 1.0f) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GuiaStepCard(
                    number = 1,
                    title = "Liberar notificações",
                    explanation = "Ligue na lista para funcionar.",
                    state = EstadoPasso.ATUAL,
                    errorMessage = null,
                    actionContent = {
                        GuiaPrimaryStepButton(
                            label = "Abrir ajustes",
                            onClick = { atualClicks++ },
                        )
                    },
                )
                GuiaStepCard(
                    number = 2,
                    title = "Passo concluído compacto",
                    explanation = "Feito.",
                    state = EstadoPasso.FEITO,
                    errorMessage = null,
                    onCompactClick = { compactDoneClicks++ },
                    actionContent = {},
                )
                GuiaStepCard(
                    number = 3,
                    title = "Passo futuro compacto",
                    explanation = "Depois.",
                    state = EstadoPasso.FUTURO,
                    errorMessage = null,
                    showFutureExplanation = false,
                    onCompactClick = { compactFutureClicks++ },
                    actionContent = {},
                )
            }
        }

        val headerNode = nodeWithText("Liberar notificações")
        val headerTexts = headerNode.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "cabeçalho de ATUAL deve mesclar número, título e explicação; veio=$headerTexts",
            "1" in headerTexts && "Liberar notificações" in headerTexts && "Ligue na lista para funcionar." in headerTexts,
        )
        assertFalse("cabeçalho mesclado de ATUAL não pode engolir o botão de ação", "Abrir ajustes" in headerTexts)
        assertTrue("cabeçalho de ATUAL deve fechar como folha na árvore mesclada", headerNode.children.isEmpty())

        val actionButton = clickableWithText("Abrir ajustes")
        assertEquals(Role.Button, actionButton.role())
        assertFalse(
            "botão de ação não pode ser mesclado com o título",
            actionButton.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Liberar notificações" },
        )
        tocar(actionButton, "Abrir ajustes")
        assertEquals(1, atualClicks)

        clicar("Passo concluído compacto")
        assertEquals(1, compactDoneClicks)

        clicar("Passo futuro compacto")
        assertEquals(1, compactFutureClicks)
    }
}
