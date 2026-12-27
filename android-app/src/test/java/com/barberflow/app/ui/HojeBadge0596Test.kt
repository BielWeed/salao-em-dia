package com.barberflow.app.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Mede o badge numérico e os textos do cartão "Conversas esperando você" em [HojeScreen] com gráficos NATIVOS
 * em tela estreita (`w320dp-h800dp`) e fonte `2.0f` (além de `1.0f`) para contagens de 1, 2, 3 e 4 dígitos.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
class HojeBadge0596Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val diaReferencia: LocalDate = LocalDate.of(2031, 2, 12)
    private val agoraHoje: Long = LocalDateTime.of(diaReferencia, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaAmbiente() {
        ActivationRuntime.resetForTest()
        hojeNowEpochMs = { agoraHoje }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        escopo?.cancel()
        escopo = null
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

    private fun abreBancoComPendencias(quantidade: Int): AppDatabase {
        val aberto = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        aberto.openHelper.writableDatabase
        db = aberto
        escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        runBlocking {
            aberto.withTransaction {
                for (i in 1..quantidade) {
                    val clientId = "c-$i"
                    val conversationId = "wa:" + i.toString().padStart(64, '0')
                    aberto.dao().saveClient(
                        ClientEntity(clientId, "Cliente $i", "", source = "whatsapp", nameConfirmed = true),
                    )
                    aberto.dao().saveMessagingBinding(
                        MessagingBindingEntity(
                            conversationId = conversationId,
                            displayLabel = "Cliente $i",
                            clientId = clientId,
                            paused = true,
                            lastSeenAt = agoraHoje - 60_000L,
                            invalidStreak = 3,
                        ),
                    )
                }
            }
        }
        return aberto
    }

    private fun preparaRoboAtivo() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "hoje-badge-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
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

    private fun dadosProntos(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte social", 30, 4_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael Nogueira", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", diaReferencia.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

    private fun hostAgora(): ScreenHost = ScreenHost(
        busy = false,
        execute = { bloco -> checkNotNull(escopo).launch { bloco() } },
        navigate = {},
        onOpenAppointment = {},
    )

    private fun esperarCartao(resumoEsperado: String) {
        var tentativas = 0
        while (tentativas++ < 200) {
            val atuais = texts()
            if (atuais.any { it == "Conversas esperando você" } && atuais.any { it == resumoEsperado }) {
                return
            }
            val verificando = atuais.any { it == "Verificando o robô no WhatsApp…" }
            if (!verificando && tentativas % 10 == 0) {
                val rolavel = allNodes().filter {
                    it.config.contains(SemanticsActions.ScrollBy) &&
                        it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                }.maxByOrNull { it.size.height }
                if (rolavel != null) {
                    val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
                    if (eixo.maxValue() - eixo.value() > 1f) {
                        rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, 180f)
                    }
                }
            }
            Thread.sleep(25)
            settle()
        }
        val atuais = texts()
        assertTrue(
            "tempo esgotado esperando cartão '$resumoEsperado'; textos: $atuais",
            atuais.any { it == "Conversas esperando você" } && atuais.any { it == resumoEsperado },
        )
    }

    private fun confereDentroDoCartao(no: SemanticsNode, cartao: SemanticsNode, nome: String) {
        val b = no.boundsInRoot
        val c = cartao.boundsInRoot
        assertTrue(
            "$nome deve ficar inteiro dentro do cartão (no=$b, cartao=$c)",
            b.width > 0f &&
                b.height > 0f &&
                b.left >= c.left - 1f &&
                b.right <= c.right + 1f &&
                b.top >= c.top - 1f &&
                b.bottom <= c.bottom + 1f,
        )
    }

    private fun confereBadgeInteiro(quantidade: Int, fontScale: Float) {
        preparaRoboAtivo()
        val database = abreBancoComPendencias(quantidade)
        val countTexto = quantidade.toString()
        val resumoEsperado = if (quantidade == 1) {
            "1 conversa precisa de você"
        } else {
            "$quantidade conversas precisam de você"
        }

        mostrar(fontScale = fontScale) {
            HojeScreen(db = database, data = dadosProntos(), host = hostAgora())
        }
        esperarCartao(resumoEsperado)

        val cartao: SemanticsNode = clickableWithText("Conversas esperando você")
        val badgeTexto: SemanticsNode = unmergedTextInside(countTexto, cartao.boundsInRoot)
        val layout = layoutMedido(badgeTexto)
        val larguraDesenhada = layout.getLineRight(0) - layout.getLineLeft(0)
        val larguraCaixa = minOf(layout.size.width, badgeTexto.size.width)

        assertEquals(
            "badge '$countTexto' em ${fontScale}x deve ficar em 1 linha",
            1,
            layout.lineCount,
        )
        assertFalse(
            "badge '$countTexto' em ${fontScale}x não pode ter reticências",
            layout.isLineEllipsized(0),
        )
        assertEquals(
            "badge '$countTexto' em ${fontScale}x deve manter todos os dígitos na linha 0",
            countTexto.length,
            layout.getLineEnd(0),
        )
        assertFalse(
            "badge '$countTexto' em ${fontScale}x não pode transbordar na altura",
            layout.didOverflowHeight,
        )
        assertTrue(
            "badge '$countTexto' em ${fontScale}x não pode cortar na largura: desenhada=$larguraDesenhada, caixa=$larguraCaixa",
            larguraDesenhada <= larguraCaixa + 1f,
        )
        assertTrue(
            "nó do badge '$countTexto' em ${fontScale}x deve comportar largura medida: node=${badgeTexto.size.width}, texto=$larguraDesenhada",
            badgeTexto.size.width >= larguraDesenhada - 1f,
        )
        assertTrue(
            "nó do badge '$countTexto' em ${fontScale}x deve comportar altura medida: node=${badgeTexto.size.height}, layout=${layout.size.height}",
            badgeTexto.size.height >= layout.size.height - 1,
        )
        confereDentroDoCartao(badgeTexto, cartao, "badge '$countTexto' em ${fontScale}x")

        val tituloTexto = unmergedTextInside("Conversas esperando você", cartao.boundsInRoot)
        confereInteiro(tituloTexto, "título do cartão ($countTexto em ${fontScale}x)")
        confereDentroDoCartao(tituloTexto, cartao, "título ($countTexto em ${fontScale}x)")

        val resumoTexto = unmergedTextInside(resumoEsperado, cartao.boundsInRoot)
        confereInteiro(resumoTexto, "resumo do cartão ($countTexto em ${fontScale}x)")
        confereDentroDoCartao(resumoTexto, cartao, "resumo ($countTexto em ${fontScale}x)")
    }

    @Test
    fun `badge com 1 conversa em 320dp com letra 2_0x fica em uma linha sem corte`() {
        confereBadgeInteiro(quantidade = 1, fontScale = 2.0f)
    }

    @Test
    fun `badge com 24 conversas em 320dp com letra 2_0x fica em uma linha sem corte`() {
        confereBadgeInteiro(quantidade = 24, fontScale = 2.0f)
    }

    @Test
    fun `badge com 100 conversas em 320dp com letra 2_0x fica em uma linha sem corte`() {
        confereBadgeInteiro(quantidade = 100, fontScale = 2.0f)
    }

    @Test
    fun `badge com 1000 conversas em 320dp com letra 2_0x fica em uma linha sem corte`() {
        confereBadgeInteiro(quantidade = 1000, fontScale = 2.0f)
    }

    @Test
    fun `badge com 1 conversa em 320dp com letra 1_0x fica em uma linha sem corte`() {
        confereBadgeInteiro(quantidade = 1, fontScale = 1.0f)
    }

    @Test
    fun `badge com 100 conversas em 320dp com letra 1_0x fica em uma linha sem corte`() {
        confereBadgeInteiro(quantidade = 100, fontScale = 1.0f)
    }
}
