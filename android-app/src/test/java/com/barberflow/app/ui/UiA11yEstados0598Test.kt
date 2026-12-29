package com.barberflow.app.ui

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.database.sqlite.SQLiteException
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HealthPanel
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.GuiaAllDoneBannerCard
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotDiary
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Acessibilidade e estados de carregamento/erro (0.5.98-ui-a11y-estados).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class UiA11yEstados0598Test : ClientesSheetHarness() {
    private fun appDataVazio() = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun awaitNode(description: String, find: () -> SemanticsNode?): SemanticsNode {
        var found = find()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error("esperava '$description'; textos=${texts()} descricoes=${descriptions()}")
    }

    private fun botoesAdicionar() = roots().asReversed().flatMap { it.walk().toList() }.filter { node ->
        node.config.contains(SemanticsActions.OnClick) &&
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any {
                it == "Adicionar serviço" || it == "Adicionar profissional"
            }
    }

    private fun botoesCorrigir() = roots().asReversed().flatMap { it.walk().toList() }.filter { node ->
        node.config.contains(SemanticsActions.OnClick) &&
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith("Corrigir conversa ") }
    }

    private fun seedCadastrosProntos() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ana", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("wh1", "p1", 1, 540, 1080))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveClient(ClientEntity(id = "c1", name = "Bruno Lima", phone = "34997023344"))
        }
    }

    // ---- 1. OnboardingPanel ----

    @Test(timeout = 30_000)
    fun `onboarding while loading shows Carregando and carregando step descriptions without click`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val release = CountDownLatch(1)
        val blockingContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver {
                release.await(5, TimeUnit.SECONDS)
                return super.getContentResolver()
            }
        }
        try {
            mostrar {
                CompositionLocalProvider(LocalContext provides blockingContext) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        OnboardingPanel(
                            db = db,
                            onNavigate = {},
                            onOpenBarbearia = {},
                            onFinish = {},
                        )
                    }
                }
            }

            mostra("Carregando…")
            naoMostra("0 de 5 prontos", "Consultando seus cadastros locais…")
            assertTrue(
                "nenhum passo pode virar Passo atual enquanto carrega",
                allNodes().none { it.config.getOrNull(SemanticsProperties.StateDescription) == "Passo atual" },
            )
            for (title in listOf(
                "Serviços",
                "Equipe e horários",
                "Primeiro cliente",
                "Ativar o aparelho",
                "Ligar o robô no WhatsApp",
            )) {
                val expected = "$title, carregando"
                val card = nodeWithDescription(expected)
                assertFalse("'$expected' não deve ser clicável", card.config.contains(SemanticsActions.OnClick))
                assertNull("'$expected' não deve ter Role.Button", card.role())
                assertTrue(
                    "'$expected' não deve duplicar texto na semântica mesclada",
                    card.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
                )
                assertTrue("'$expected' deve mesclar descendentes", card.children.isEmpty())
            }

            release.countDown()
            awaitNode("0 de 5 prontos") { nodeWithTextOrNull("0 de 5 prontos") }
            val ativar = awaitNode("Ativar o aparelho, pendente") { nodeWithDescriptionOrNull("Ativar o aparelho, pendente") }
            assertEquals(Role.Button, ativar.role())
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `onboarding when statusError occurs keeps steps 4 and 5 FUTURO indisponivel and recovers on retry`() {
        seedCadastrosProntos()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shouldFail = AtomicBoolean(true)
        val failingContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver {
                if (shouldFail.get()) throw SecurityException("falha simulada")
                return super.getContentResolver()
            }
        }
        mostrar {
            CompositionLocalProvider(LocalContext provides failingContext) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OnboardingPanel(
                        db = db,
                        onNavigate = {},
                        onOpenBarbearia = {},
                        onFinish = {},
                    )
                }
            }
        }

        awaitNode("Não foi possível conferir") { nodeWithTextOrNull("Não foi possível conferir") }
        mostra("Não foi possível verificar a ativação e o estado do robô.")
        naoMostra("0 de 5 prontos", "3 de 5 prontos")
        assertTrue(
            "nenhum passo pode virar Passo atual quando statusError afeta 4 e 5",
            allNodes().none { it.config.getOrNull(SemanticsProperties.StateDescription) == "Passo atual" },
        )
        assertTrue(
            "passos afetados por statusError não podem aparecer como pendentes",
            descriptions().none { it.endsWith(", pendente") },
        )
        for (title in listOf("Ativar o aparelho", "Ligar o robô no WhatsApp")) {
            val card = nodeWithDescription("$title, indisponível")
            assertFalse("'$title, indisponível' não deve ser clicável", card.config.contains(SemanticsActions.OnClick))
            assertNull("'$title, indisponível' não deve ter Role.Button", card.role())
        }

        shouldFail.set(false)
        clicar("Tentar de novo")
        awaitNode("3 de 5 prontos") { nodeWithTextOrNull("3 de 5 prontos") }
        naoMostra("Não foi possível conferir")
    }

    @Test(timeout = 30_000)
    fun `onboarding when catalogError occurs keeps steps 1 to 3 FUTURO indisponivel and shows header error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val failingFactory = SupportSQLiteOpenHelper.Factory { config ->
            val delegate = FrameworkSQLiteOpenHelperFactory().create(config)
            object : SupportSQLiteOpenHelper by delegate {
                override val writableDatabase: SupportSQLiteDatabase
                    get() = throw SQLiteException("falha simulada")

                override val readableDatabase: SupportSQLiteDatabase
                    get() = throw SQLiteException("falha simulada")
            }
        }
        val brokenDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(failingFactory)
            .build()
        try {
            mostrar {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OnboardingPanel(
                        db = brokenDb,
                        onNavigate = {},
                        onOpenBarbearia = {},
                        onFinish = {},
                    )
                }
            }

            awaitNode("Não foi possível conferir") { nodeWithTextOrNull("Não foi possível conferir") }
            mostra("Não foi possível ler seus cadastros.")
            for (title in listOf("Serviços", "Equipe e horários", "Primeiro cliente")) {
                val card = nodeWithDescription("$title, indisponível")
                assertFalse("'$title, indisponível' não deve ser clicável", card.config.contains(SemanticsActions.OnClick))
                assertNull("'$title, indisponível' não deve ter Role.Button", card.role())
                assertFalse(
                    "'$title, indisponível' não pode ser Passo atual",
                    card.config.getOrNull(SemanticsProperties.StateDescription) == "Passo atual",
                )
                assertTrue(
                    "'$title' não pode aparecer como pendente",
                    descriptions().none { it == "$title, pendente" },
                )
            }
        } finally {
            brokenDb.close()
        }
    }

    // ---- 2. BarbeariaScreen ----

    @Test
    fun `barbearia section headers preserve plus Adicionar text alongside distinct content descriptions`() {
        mostrar {
            BarbeariaScreen(
                db = db,
                data = appDataVazio().copy(servicesLoaded = true, professionalsLoaded = true, workingHoursLoaded = true),
                host = hostAgora(),
            )
        }

        val botoes = botoesAdicionar()
        assertEquals(2, botoes.size)
        assertEquals(Role.Button, botoes[0].role())
        assertTrue(botoes[0].config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
        assertTrue(botoes[0].children.isEmpty())
        assertEquals(listOf("Adicionar serviço"), botoes[0].config.getOrNull(SemanticsProperties.ContentDescription))
        assertEquals(Role.Button, botoes[1].role())
        assertTrue(botoes[1].config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
        assertTrue(botoes[1].children.isEmpty())
        assertEquals(listOf("Adicionar profissional"), botoes[1].config.getOrNull(SemanticsProperties.ContentDescription))
        assertEquals(
            0,
            allNodes().count { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "+ Adicionar" } },
        )
        for (botao in botoes) {
            val unmergedTexts = allUnmergedNodes().first { it.id == botao.id }
                .walk()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                .toList()
            assertEquals(listOf("+ Adicionar"), unmergedTexts)
        }
    }

    @Test
    fun `barbearia shows Carregando instead of Sem expediente configurado while workingHoursLoaded is false`() {
        val ana = ProfessionalEntity("p1", "Ana", active = true)
        var state by mutableStateOf(
            appDataVazio().copy(
                servicesLoaded = true,
                professionalsLoaded = true,
                professionals = listOf(ana),
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )
        mostrar {
            BarbeariaScreen(db = db, data = state, host = hostAgora())
        }

        mostra("Carregando…")
        naoMostra("Sem expediente configurado")

        state = state.copy(workingHoursLoaded = true)
        settle()
        mostra("Sem expediente configurado")
        naoMostra("Carregando…")
    }

    // ---- 3. ClienteDetalheSheet Corrigir ----

    @Test
    fun `cliente detalhe sheet preserves both Corrigir texts with distinct conversation content descriptions`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        semear(
            listOf(marcos),
            listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)),
        )
        val detalhe = detalheDe("Marcos Silva")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = candidatos,
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        val botoes = botoesCorrigir()
        assertEquals(2, botoes.size)
        assertEquals(
            0,
            allNodes().count { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Corrigir" } },
        )
        val descs = botoes.flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        assertEquals(listOf("Corrigir conversa Marcos", "Corrigir conversa Marcos Silva"), descs)
    }

    // ---- 4. RoboGuiaScreen licencaErro ----

    @Test(timeout = 30_000)
    fun `robo guia shows polite error card with retry when license read throws and recovers on retry`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val shouldFail = AtomicBoolean(true)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(
                app = context,
                verifier = keys.verifier,
                clock = {
                    if (shouldFail.get()) throw RuntimeException("falha simulada na licença")
                    Instant.now()
                },
            )
            shouldFail.set(false)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
            }
            shouldFail.set(true)
            ActivationRuntime.setForTest(activationController)

            val waInfo = PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply {
                    packageName = WHATSAPP_BUSINESS_PACKAGE
                    enabled = true
                }
            }
            shadowOf(context.packageManager).installPackage(waInfo)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.operationalEnabled = true
            settings.paused = true
            settings.setListenerConnected(true)

            mostrar { RoboGuiaScreen(onBack = {}) }

            val expectedError = "Não foi possível conferir a ativação do aparelho."
            val errorNode = awaitNode(expectedError) { nodeWithTextOrNull(expectedError) }
            assertEquals(LiveRegionMode.Polite, errorNode.config.getOrNull(SemanticsProperties.LiveRegion))
            naoMostra("Conferindo a ativação do aparelho…")
            val retryButton = clickableWithText("Tentar de novo")
            assertTrue("Tentar de novo precisa de altura >= 48dp; veio ${retryButton.heightDp()}", retryButton.heightDp() >= 48f)

            girar()
            mostra(expectedError, "Tentar de novo")
            naoMostra("Conferindo a ativação do aparelho…")

            shouldFail.set(false)
            clicar("Tentar de novo")
            awaitNode("Falta só ligar o robô.") { nodeWithTextOrNull("Falta só ligar o robô.") }
            naoMostra(expectedError)
        } finally {
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir?.deleteRecursively()
        }
    }

    // ---- 5. GuiaAllDoneBannerCard ----

    @Test
    fun `guia all done banner card exposes polite liveRegion`() {
        mostrar {
            GuiaAllDoneBannerCard(
                title = "Tudo pronto!",
                body = "Robô ligado e respondendo.",
            )
        }

        mostra("Tudo pronto!", "Robô ligado e respondendo.")
        val politeNode = allNodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
        }
        assertNotNull("esperava LiveRegionMode.Polite em GuiaAllDoneBannerCard", politeNode)
        val politeTexts = politeNode!!.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertTrue(
            "nó LiveRegionMode.Polite precisa conter o título 'Tudo pronto!' e o corpo; textos=$politeTexts",
            politeTexts.contains("Tudo pronto!") && politeTexts.contains("Robô ligado e respondendo."),
        )
    }

    // ---- 6. Headings nos 4 títulos de seção ----

    @Test
    fun `cliente detalhe sheet marks robo and whatsapp section titles as headings`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        semear(listOf(marcos), listOf(conversa("m1", "Marcos", marcos, paused = true)))
        val detalhe = detalheDe("Marcos Silva")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = candidatos,
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        assertTrue(nodeWithText(ClientesTextos.SECAO_ROBO).config.contains(SemanticsProperties.Heading))
        assertTrue(nodeWithText(ClientesTextos.SECAO_WHATSAPP).config.contains(SemanticsProperties.Heading))
    }

    @Test(timeout = 30_000)
    fun `health panel marks diario do robo section title as heading`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        RobotDiary(context).recordDisconnected()
        mostrar {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                HealthPanel(db = db)
            }
        }

        val diaryHeading = awaitNode("Diário do robô") { nodeWithTextOrNull("Diário do robô") }
        assertTrue(diaryHeading.config.contains(SemanticsProperties.Heading))
        assertTrue(nodeWithText("Saúde do sistema").config.contains(SemanticsProperties.Heading))
    }

    @Test(timeout = 30_000)
    fun `activation panel marks codigo deste aparelho section title as heading`() {
        mostrar {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ActivationPanel()
            }
        }

        val deviceHeading = awaitNode("Código deste aparelho") { nodeWithTextOrNull("Código deste aparelho") }
        assertTrue(deviceHeading.config.contains(SemanticsProperties.Heading))
    }
}
