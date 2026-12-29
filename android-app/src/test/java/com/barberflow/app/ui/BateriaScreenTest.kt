package com.barberflow.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HEALTH_FEEDBACK_ERROR_TAG
import com.barberflow.app.HealthPanelFeedback
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.instalacao.ERRO_ABRIR_AJUSTE_BATERIA
import com.barberflow.app.instalacao.KEY_PASSO2_FEITO
import com.barberflow.app.instalacao.PREFS_BATERIA
import com.barberflow.app.instalacao.bateriaManufacturerProvider
import com.barberflow.app.instalacao.directBatteryExemptionEnabled
import com.barberflow.app.instalacao.intentsLiberacaoBateria
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.BatteryReminder
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.theme.BarberColorScheme
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BateriaScreenTest : ShellHarness() {

    @Test(timeout = 30_000)
    fun `step 2 shortcut failure shows manual guidance and Ja fiz across resume and unlocks step 3`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        try {
            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows("Passo 2 de 3", "Abrir ajuste")
            activity.doesNotShow("Já fiz")

            activity.click("Abrir ajuste")
            assertFalse(activity.isFinishing)
            activity.shows(ERRO_ABRIR_AJUSTE_BATERIA, "Já fiz", "Abrir de novo")

            // Ao sair e voltar das Configurações manualmente, o ON_RESUME preserva a orientação e o botão "Já fiz".
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            activity.shows(ERRO_ABRIR_AJUSTE_BATERIA, "Já fiz")

            activity.click("Já fiz")
            assertTrue(
                context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE)
                    .getBoolean(KEY_PASSO2_FEITO, false),
            )
            activity.shows("Passo 3 de 3", "Travar na tela de recentes", "Já fiz")
            activity.doesNotShow(ERRO_ABRIR_AJUSTE_BATERIA)
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `xiaomi fallback from autostart to app details updates step 2 instruction on BateriaScreen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val previousManufacturer = bateriaManufacturerProvider
        val tried = mutableListOf<Intent>()
        try {
            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            bateriaManufacturerProvider = { "Xiaomi" }
            settingsActivityLauncher = { _, intent ->
                tried += intent
                if (intent.component?.packageName == "com.miui.securitycenter") {
                    throw SecurityException("MIUI bloqueou Início automático")
                }
            }

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows(
                "Seu celular: Xiaomi",
                "Deixar iniciar sozinho",
                "Ligue o Salão em Dia nesta tela. Depois, em Informações do app > Economia de bateria, escolha Sem restrições.",
                "Abrir ajuste",
            )

            activity.click("Abrir ajuste")
            assertFalse(activity.isFinishing)
            assertEquals(2, tried.size)
            assertEquals("com.miui.securitycenter", tried[0].component?.packageName)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, tried[1].action)
            activity.shows("Ligue Início automático e, em Economia de bateria, escolha Sem restrições para o Salão em Dia.")
            activity.doesNotShow("Ligue o Salão em Dia nesta tela. Depois, em Informações do app > Economia de bateria, escolha Sem restrições.")

            controller!!.pause(); settle()
            controller!!.resume(); settle()
            activity.shows(
                "Ligue Início automático e, em Economia de bateria, escolha Sem restrições para o Salão em Dia.",
                "Já fiz",
                "Abrir de novo",
            )
        } finally {
            settingsActivityLauncher = previousLauncher
            bateriaManufacturerProvider = previousManufacturer
        }
    }

    @Test(timeout = 30_000)
    fun `health panel battery button falls back to app details and survives SecurityException`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val tried = mutableListOf<Intent>()
        try {
            // 1) Primeiro intent lança SecurityException; plano B (ACTION_APPLICATION_DETAILS_SETTINGS) abre.
            settingsActivityLauncher = { _, intent ->
                tried += intent
                if (intent.action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) {
                    throw SecurityException("ROM bloqueou tela geral de bateria")
                }
            }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.click("Ferramentas de suporte")
            activity.shows("Saúde do sistema", "Estado atualizado localmente.", "Conferir configurações de bateria")

            activity.click("Conferir configurações de bateria")
            assertFalse(activity.isFinishing)
            assertEquals(2, tried.size)
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, tried[0].action)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, tried[1].action)
            assertEquals("package:${context.packageName}", tried[1].dataString)
            activity.doesNotShow("Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia.")

            // 2) Ambos os intents lançam SecurityException: app segue de pé e mostra a orientação manual.
            tried.clear()
            settingsActivityLauncher = { _, intent ->
                tried += intent
                throw SecurityException("ROM bloqueou todas as telas de configuração")
            }

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            activity.click("Conferir configurações de bateria")
            assertFalse(activity.isFinishing)
            assertEquals(2, tried.size)
            activity.shows("Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia.")
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `health panel Ja conferi refuses without clearing alerts and reports assertive error while maintenance lock is busy`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val warning =
            "A resposta para Carlos já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        fun ShellTestActivity.jaConferiButtons(): List<SemanticsNode> =
            roots(this).asReversed().flatMap { it.walk().toList() }.filter { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Já conferi" }
                    }
            }
        try {
            settings.clearLocalData()
            runBlocking {
                db.dao().enqueue(
                    OutboxEntity(
                        id = "unc-health-lock-1",
                        conversationId = "chat-health-lock-1",
                        body = "Horário confirmado para Carlos",
                        deduplicationKey = "confirm:unc-health-lock-1",
                        state = "UNCERTAIN",
                        attempts = 1,
                    ),
                )
            }
            settings.recordDismissedConfirmationWarning(warning, System.currentTimeMillis() - 60_000L)

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.shows("Ferramentas de suporte", "Já conferi")
            activity.click("Ferramentas de suporte")
            activity.shows(
                "Saúde do sistema",
                "Estado atualizado localmente.",
                "Confira as conversas com resultado incerto. Elas não serão repetidas automaticamente.",
                warning,
            )

            // O primeiro "Já conferi" é do cartão de Funcionamento; o último é o do HealthPanel.
            val buttonsBefore = activity.jaConferiButtons()
            assertEquals("esperava os botões Já conferi de Funcionamento e HealthPanel", 2, buttonsBefore.size)

            val enteredMaintenance = CompletableDeferred<Unit>()
            val releaseMaintenance = CompletableDeferred<Unit>()
            val maintenanceJob = CoroutineScope(Dispatchers.IO).launch {
                DataMaintenanceLock.withMaintenance {
                    enteredMaintenance.complete(Unit)
                    releaseMaintenance.await()
                }
            }
            try {
                runBlocking { enteredMaintenance.await() }
                assertTrue(DataMaintenanceLock.isMaintenanceActive)

                check(buttonsBefore.last().config[SemanticsActions.OnClick].action!!.invoke()) {
                    "o botão Já conferi do HealthPanel recusou o toque"
                }
                settle()

                val expectedError = "Não foi possível marcar como conferido agora. Tente novamente."
                activity.shows(expectedError)
                val assertiveError = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive &&
                        node.walk().any { child ->
                            child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                        }
                }
                assertNotNull("erro do HealthPanel precisa anunciar com liveRegion Assertive (feedbackIsError = true)", assertiveError)
                assertTrue(
                    "com a trava ocupada não pode apagar nem dizer que nada está pendente; textos: ${texts(activity)}",
                    texts(activity).none {
                        it.contains("Nenhuma resposta incerta pendente") ||
                            it.contains("marcados como conferidos") ||
                            it.contains("marcadas como conferidas")
                    },
                )
                assertEquals("UNCERTAIN", runBlocking { db.dao().outboxMessage("unc-health-lock-1")?.state })
                assertEquals(1, settings.dismissedConfirmationWarnings.size)
                assertEquals(2, activity.jaConferiButtons().size)
                activity.shows(
                    "Confira as conversas com resultado incerto. Elas não serão repetidas automaticamente.",
                    warning,
                )
            } finally {
                releaseMaintenance.complete(Unit)
                runBlocking { maintenanceJob.join() }
            }
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            val buttonsAfter = activity.jaConferiButtons()
            assertEquals(2, buttonsAfter.size)
            check(buttonsAfter.last().config[SemanticsActions.OnClick].action!!.invoke()) {
                "o botão Já conferi do HealthPanel recusou o toque após liberar a trava"
            }
            settle()

            activity.shows("Respostas incertas e avisos de confirmação marcados como conferidos. Nada foi reenviado.")
            assertEquals("FAILED", runBlocking { db.dao().outboxMessage("unc-health-lock-1")?.state })
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            var tries = 0
            while (texts(activity).any { it == "Já conferi" } && tries++ < 40) {
                Thread.sleep(25)
                settle()
            }
            activity.doesNotShow("Já conferi", warning)
        } finally {
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    @SuppressLint("BatteryLife")
    fun `step 1 opens general battery settings instead of direct exemption when DIRECT_BATTERY_EXEMPTION is false`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val previousDirect = directBatteryExemptionEnabled
        val launched = mutableListOf<Intent>()
        try {
            val apkIntents = intentsLiberacaoBateria(context.packageName, directExemption = true)
            assertEquals(
                listOf(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                ),
                apkIntents.map { it.action },
            )
            val playIntents = intentsLiberacaoBateria(context.packageName, directExemption = false)
            assertEquals(
                listOf(
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                ),
                playIntents.map { it.action },
            )

            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
            directBatteryExemptionEnabled = { false }
            settingsActivityLauncher = { _, intent -> launched += intent }

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows("Passo 1 de 3", "Liberar a bateria", "Na lista, escolha Salão em Dia e marque Não otimizar.", "Liberar")

            activity.click("Liberar")
            assertFalse(activity.isFinishing)
            assertEquals(1, launched.size)
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, launched[0].action)
            assertTrue(launched.none { it.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS })
        } finally {
            settingsActivityLauncher = previousLauncher
            directBatteryExemptionEnabled = previousDirect
        }
    }

    @Test(timeout = 30_000)
    fun `returning to BateriaScreen with battery unrestricted removes the battery reminder from the tray`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notifications = context.getSystemService(NotificationManager::class.java)
        val powerManager = context.getSystemService(PowerManager::class.java)
        try {
            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)

            BatteryReminder(context).check(false)
            assertNotNull(
                "o lembrete de bateria precisa estar na bandeja antes de abrir a tela",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows("Passo 1 de 3", "Liberar a bateria")
            assertNotNull(
                "enquanto a bateria continua restrita o lembrete segue na bandeja",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )

            controller!!.pause(); settle()
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            controller!!.resume(); settle()

            activity.shows("Passo 2 de 3")
            assertNull(
                "ao voltar para BateriaScreen com a bateria liberada, o lembrete deve sair da bandeja",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )
        } finally {
            BatteryReminder.cancel(context)
            context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test(timeout = 30_000)
    fun `health panel uses plain language, 48dp buttons and highlights error feedback visually`() {
        val previousLauncher = settingsActivityLauncher
        try {
            ActivationRuntime.resetForTest()
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
            activity.click("Ferramentas de suporte")
            activity.shows(
                "Saúde do sistema",
                "Estado atualizado localmente.",
                "Consulta local, sem enviar informações para fora deste aparelho.",
                "Licença: automação não liberada pelos dados salvos no aparelho",
                "Não contém nomes, telefones, mensagens, identificadores ou chaves de acesso.",
                "O Android aceitar o envio não garante entrega ao cliente. Após reiniciar o aparelho, pode ser preciso receber uma nova mensagem para responder.",
            )

            val currentTexts = texts(activity)
            assertTrue("não deve renderizar Text vazio; textos=$currentTexts", currentTexts.none { it.isEmpty() })
            for (jargon in listOf("servidor", "cache local", "tokens", "validação física")) {
                assertTrue(
                    "jargão '$jargon' não deve aparecer no HealthPanel; textos=$currentTexts",
                    currentTexts.none { it.contains(jargon, ignoreCase = true) },
                )
            }

            val density = activity.resources.displayMetrics.density
            for (label in listOf(
                "Atualizar diagnóstico",
                "Conferir configurações de bateria",
                "Salvar diagnóstico sem dados pessoais",
            )) {
                val button = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child ->
                            child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                        }
                }
                assertNotNull("botão '$label' não encontrado", button)
                val heightDp = button!!.size.height / density
                assertTrue("botão '$label' precisa ter altura >= 48dp; veio ${heightDp}dp", heightDp >= 47.5f)
            }

            assertTrue(
                "sem erro não deve exibir contêiner visual de erro",
                roots(activity).flatMap { it.walk().toList() }
                    .none { it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG },
            )

            activity.click("Conferir configurações de bateria")
            val expectedError =
                "Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia."
            activity.shows(expectedError)

            val errorContainer = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
            }
            assertNotNull("erro do HealthPanel precisa de contêiner visual de destaque", errorContainer)
            assertNull(
                "liveRegion não deve ser duplicado no contêiner Surface",
                errorContainer!!.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            val errorTextNode = errorContainer.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError } &&
                    node.config.contains(SemanticsActions.GetTextLayoutResult)
            }
            assertNotNull("texto de erro precisa estar dentro do contêiner", errorTextNode)
            assertEquals(
                LiveRegionMode.Assertive,
                errorTextNode!!.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            val layoutResults = mutableListOf<TextLayoutResult>()
            val gotLayout = errorTextNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layoutResults) == true
            assertTrue("esperava TextLayoutResult do erro", gotLayout && layoutResults.isNotEmpty())
            assertEquals(BarberColorScheme.onErrorContainer, layoutResults.first().layoutInput.style.color)
            assertTrue(
                "contêiner de erro precisa envolver o texto com respiro visual",
                errorContainer.size.height > errorTextNode.size.height,
            )

            activity.click("Atualizar diagnóstico")
            activity.shows("Estado atualizado localmente.")
            assertTrue(
                "após atualizar sem erro, contêiner visual de erro deve sumir",
                roots(activity).flatMap { it.walk().toList() }
                    .none { it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG },
            )
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    @Test(timeout = 30_000)
    fun `health panel feedback hides empty text when blank and highlights only non-blank error`() {
        val localController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val hostActivity = localController.get()
            val feedbackState = mutableStateOf("")
            val isErrorState = mutableStateOf(false)
            hostActivity.setContent {
                BarberTheme {
                    HealthPanelFeedback(
                        feedback = feedbackState.value,
                        feedbackIsError = isErrorState.value,
                    )
                }
            }
            fun settleHost() {
                repeat(3) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                    findRoot(hostActivity.window.decorView)?.measureAndLayoutForTest()
                }
            }
            fun allNodes(): List<SemanticsNode> =
                findRoot(hostActivity.window.decorView)?.semanticsOwner?.rootSemanticsNode?.walk()?.toList().orEmpty()

            settleHost()
            assertTrue(
                "feedback vazio não pode gerar nó de texto nem liveRegion",
                allNodes().none {
                    it.config.contains(SemanticsProperties.Text) ||
                        it.config.contains(SemanticsProperties.LiveRegion) ||
                        it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
                },
            )

            feedbackState.value = "   "
            isErrorState.value = true
            settleHost()
            assertTrue(
                "feedback em branco não pode gerar nó de texto nem destaque de erro",
                allNodes().none {
                    it.config.contains(SemanticsProperties.Text) ||
                        it.config.contains(SemanticsProperties.LiveRegion) ||
                        it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
                },
            )

            feedbackState.value = "Falha de diagnóstico"
            isErrorState.value = true
            settleHost()
            val errorNode = allNodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
            }
            assertNotNull("erro não vazio precisa do contêiner visual de erro", errorNode)
            assertNull(
                "liveRegion não deve ser duplicado no contêiner Surface",
                errorNode!!.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            val errorTextNode = errorNode.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Falha de diagnóstico" }
            }
            assertNotNull("texto de erro precisa estar renderizado dentro do contêiner", errorTextNode)
            assertEquals(
                LiveRegionMode.Assertive,
                errorTextNode!!.config.getOrNull(SemanticsProperties.LiveRegion),
            )

            feedbackState.value = ""
            isErrorState.value = false
            settleHost()
            assertTrue(
                "limpar feedback deve remover o texto e o contêiner de erro",
                allNodes().none {
                    it.config.contains(SemanticsProperties.Text) ||
                        it.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
                },
            )
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test(timeout = 30_000)
    fun `step 1 Liberar blocks rapid double tap within 800ms and unlocks after DOUBLE_TAP_GUARD_MS`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val previousDirect = directBatteryExemptionEnabled
        var launched = 0
        try {
            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
            directBatteryExemptionEnabled = { false }
            settingsActivityLauncher = { _, _ -> launched++ }

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows("Passo 1 de 3", "Liberar")

            activity.click("Liberar")
            assertEquals("primeiro toque em Liberar deve abrir os ajustes", 1, launched)

            activity.click("Liberar")
            assertEquals("segundo toque rápido em Liberar dentro de 800ms deve ser bloqueado", 1, launched)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            activity.click("Liberar")
            assertEquals("toque em Liberar após DOUBLE_TAP_GUARD_MS deve liberar", 2, launched)
        } finally {
            settingsActivityLauncher = previousLauncher
            directBatteryExemptionEnabled = previousDirect
        }
    }

    @Test(timeout = 30_000)
    fun `step 2 Abrir ajuste blocks rapid double tap within 800ms and unlocks after DOUBLE_TAP_GUARD_MS`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val previousManufacturer = bateriaManufacturerProvider
        var launched = 0
        try {
            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            bateriaManufacturerProvider = { "Google" }
            settingsActivityLauncher = { _, _ -> launched++ }

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows("Passo 2 de 3", "Abrir ajuste")

            activity.click("Abrir ajuste")
            assertEquals("primeiro toque em Abrir ajuste deve tentar abrir", 1, launched)

            activity.click("Abrir ajuste")
            assertEquals("segundo toque rápido em Abrir ajuste dentro de 800ms deve ser bloqueado", 1, launched)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            activity.click("Abrir ajuste")
            assertEquals("toque em Abrir ajuste após DOUBLE_TAP_GUARD_MS deve liberar", 2, launched)
        } finally {
            settingsActivityLauncher = previousLauncher
            bateriaManufacturerProvider = previousManufacturer
        }
    }

    @Test(timeout = 30_000)
    fun `step 2 Abrir de novo has independent guard from Abrir ajuste and blocks rapid double tap within 800ms`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val previousManufacturer = bateriaManufacturerProvider
        var launched = 0
        try {
            context.getSharedPreferences(PREFS_BATERIA, Context.MODE_PRIVATE).edit().clear().commit()
            val powerManager = context.getSystemService(PowerManager::class.java)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            bateriaManufacturerProvider = { "Google" }
            settingsActivityLauncher = { _, _ ->
                launched++
                throw SecurityException("bloqueado pela ROM")
            }

            val activity = launch(AppNavigationState().navigate(Destination.Bateria))
            activity.shows("Passo 2 de 3", "Abrir ajuste")

            activity.click("Abrir ajuste")
            assertEquals("toque em Abrir ajuste deve disparar uma tentativa", 1, launched)
            activity.shows(ERRO_ABRIR_AJUSTE_BATERIA, "Já fiz", "Abrir de novo")

            // Apenas 300ms se passaram desde Abrir ajuste; o guarda de Abrir de novo deve ser independente.
            activity.click("Abrir de novo")
            assertEquals("Abrir de novo não pode ficar bloqueado pelo guarda de Abrir ajuste", 2, launched)

            activity.click("Abrir de novo")
            assertEquals("segundo toque rápido em Abrir de novo dentro de 800ms deve ser bloqueado", 2, launched)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            activity.click("Abrir de novo")
            assertEquals("toque em Abrir de novo após DOUBLE_TAP_GUARD_MS deve liberar", 3, launched)
        } finally {
            settingsActivityLauncher = previousLauncher
            bateriaManufacturerProvider = previousManufacturer
        }
    }

}
