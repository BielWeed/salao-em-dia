package com.barberflow.app.update

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.AppStartup
import com.barberflow.app.BuildConfig
import com.barberflow.app.MainActivity
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.PaidReminder
import com.barberflow.app.messaging.RobotAlertKind
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.TrialReminder
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID

/**
 * Prova de ponta a ponta que o toque na notificação de nova versão abre a [MainActivity] direto
 * na tela de Atualizações (`UpdatePanel`), tanto em abertura fria quanto com o app já aberto.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class UpdateNotificationNavigationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private var controller: ActivityController<MainActivity>? = null

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().clear().commit()
        notifications.cancelAll()
        AppStartup.listenerRebinder = { }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        UpdateRuntime.resetForTest()
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().clear().commit()
        AppStartup.listenerRebinder = originalRebinder
    }

    @Test(timeout = 30_000)
    fun `tapping the update notification cold-starts MainActivity straight on UpdatePanel and does not re-trigger on rotation`() {
        val nowMs = 1_800_000_000_000L
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        val config = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        val update = VerifiedUpdate(
            versionCode = BuildConfig.VERSION_CODE + 1,
            versionName = "0.6.0",
            downloadUrl = "https://updates.example.test/vnext.apk",
            sha256 = "a".repeat(64),
            expiresAt = nowMs + 30L * 86_400_000L,
        )
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.manifestFetcher = { null }
        val store = SharedPrefsUpdateCheckStore(context)
        store.writeCachedUpdate(update)
        store.writeLastBackgroundSuccessMs(nowMs)
        assertTrue(UpdateNotification(context).notifyIfNew(update, BuildConfig.VERSION_CODE))

        val posted = requireNotNull(shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID))
        val tapIntent = Intent(shadowOf(requireNotNull(posted.contentIntent)).savedIntent)

        // Mesmo sem orientação inicial concluída, o toque na notificação abre direto na tela Atualizações.
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", false).commit()
        val started = Robolectric.buildActivity(MainActivity::class.java, tapIntent).setup()
        controller = started
        val activity = started.get()

        shows(activity, "Atualizações", "Versão do app", "Atualizar agora")
        assertFalse("extra deve ser consumido após abrir a tela", MainActivity.wantsOpenUpdates(activity.intent))

        // Voltando para Instalação e girando a tela, não pode pular de volta para Atualizações.
        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        started.recreate()
        val recreated = started.get()
        settle(recreated)
        shows(recreated, "Para o robô funcionar")
    }

    @Test(timeout = 30_000)
    fun `tapping the update notification while MainActivity is already open navigates straight to UpdatePanel`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val activity = started.get()

        shows(activity, "PREVISTO NO DIA")

        started.newIntent(MainActivity.openUpdatesIntent(context))
        settle(activity)

        shows(activity, "Atualizações", "Versão do app")
        assertFalse("extra entregue via onNewIntent deve ser consumido", MainActivity.wantsOpenUpdates(activity.intent))
    }

    @Test(timeout = 30_000)
    fun `onNewIntent without destination keeps the current screen untouched`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val activity = started.get()

        shows(activity, "PREVISTO NO DIA")
        started.newIntent(MainActivity.openUpdatesIntent(context))
        settle(activity)
        shows(activity, "Atualizações", "Versão do app")

        // Toque no ícone do app (launcher, sem extra de destino): mantém a tela atual sem voltar para Hoje.
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        started.newIntent(launcherIntent)
        settle(activity)
        shows(activity, "Atualizações", "Versão do app")
        assertTrue("não voltou para a aba Hoje", texts(activity).none { it.contains("PREVISTO NO DIA") })

        // Toque em notificação sem destino (ex.: RoboLigadoService / FALHAS / PAUSA_HORA): também mantém a tela atual.
        started.newIntent(Intent(context, MainActivity::class.java))
        settle(activity)
        shows(activity, "Atualizações", "Versão do app")
        assertTrue("continua na tela atual sem voltar para Hoje", texts(activity).none { it.contains("PREVISTO NO DIA") })
    }

    @Test(timeout = 30_000)
    fun `recreating with a copy of the same already-consumed notification intent does not re-open the destination`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", false).commit()
        val originalUpdatesIntent = MainActivity.openUpdatesIntent(context)
        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(originalUpdatesIntent)).setup()
        controller = started
        val activity = started.get()

        shows(activity, "Atualizações", "Versão do app")
        assertFalse("extra deve ser consumido após abrir a tela", MainActivity.wantsOpenUpdates(activity.intent))

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        // Simula recriação em que o sistema devolveu uma cópia do mesmo intent ainda com o extra original.
        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null
        val recreatedController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(originalUpdatesIntent),
        ).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()

        shows(recreated, "Para o robô funcionar")
        assertTrue("mesmo intent já consumido não pode reabrir Atualizações", texts(recreated).none { it.contains("Versão do app") })
        assertFalse("extra reapresentado deve ser limpo", MainActivity.wantsOpenUpdates(recreated.intent))
    }

    @Test(timeout = 30_000)
    fun `process death recreation with a new notification intent opens the destination and ignores history relaunch`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val initial = started.get()
        shows(initial, "PREVISTO NO DIA")

        // 1) Processo morto após abertura normal (LAUNCHER) -> toque em notificação de Atualizações abre Atualizações.
        val afterLauncher = Bundle()
        started.pause().stop().saveInstanceState(afterLauncher).destroy()
        controller = null
        val updatesController = Robolectric.buildActivity(
            MainActivity::class.java,
            MainActivity.openUpdatesIntent(context),
        ).setup(afterLauncher)
        controller = updatesController
        val updatesActivity = updatesController.get()

        shows(updatesActivity, "Atualizações", "Versão do app")
        assertFalse("extra deve ser consumido após morte de processo", MainActivity.wantsOpenUpdates(updatesActivity.intent))

        // 2) Voltar para Instalação, matar o processo e tocar numa notificação diferente (Ativação) -> abre Ativação.
        updatesActivity.onBackPressedDispatcher.onBackPressed()
        settle(updatesActivity)
        shows(updatesActivity, "Para o robô funcionar")
        val afterUpdates = Bundle()
        updatesController.pause().stop().saveInstanceState(afterUpdates).destroy()
        controller = null

        val activationController = Robolectric.buildActivity(
            MainActivity::class.java,
            MainActivity.openActivationIntent(context),
        ).setup(afterUpdates)
        controller = activationController
        val activationActivity = activationController.get()

        shows(activationActivity, "Ativação", "Código deste aparelho")
        assertFalse("extra de ativação deve ser consumido", MainActivity.wantsOpenActivation(activationActivity.intent))

        // 3) Reabertura pelos Recentes (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) nunca reabre destino mesmo com extra não consumido.
        activationActivity.onBackPressedDispatcher.onBackPressed()
        settle(activationActivity)
        shows(activationActivity, "Para o robô funcionar")
        val afterActivation = Bundle()
        activationController.pause().stop().saveInstanceState(afterActivation).destroy()
        controller = null

        val historyIntent = MainActivity.openUpdatesIntent(context).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val historyController = Robolectric.buildActivity(MainActivity::class.java, historyIntent).setup(afterActivation)
        controller = historyController
        val historyActivity = historyController.get()

        shows(historyActivity, "Para o robô funcionar")
        assertTrue("reabertura pelos Recentes não pode abrir Atualizações", texts(historyActivity).none { it.contains("Versão do app") })
    }

    @Test(timeout = 30_000)
    fun `distinct notification URIs prevent consumedNotificationKey collision across TrialReminder PaidReminder ATIVACAO and DESCONECTADO`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        var clock = 1_700_000_000_000L
        try {
            MessagingSettings(context).apply {
                operationalEnabled = true
                paused = false
            }

            // 1) TrialReminder -> Salao URI própria
            val trialEndsAt = Instant.parse("2026-12-27T02:59:59Z")
            val trialView = ActivationView(
                initialized = true,
                deviceCode = "ABCD-EFGH",
                activated = true,
                problem = null,
                plan = ActivationPlan.TRIAL,
                trialExpiresAt = trialEndsAt,
                trialLicenseId = UUID.fromString("11111111-1111-4111-8111-111111111111"),
                clockJumpPending = false,
            )
            assertTrue(TrialReminder(context, zone = { saoPaulo }).notifyIfDue(trialView, trialEndsAt.minus(Duration.ofHours(30))))
            val trialNotice = requireNotNull(shadowOf(notifications).getNotification(TrialReminder.NOTIFICATION_ID))
            val tapTrial = Intent(shadowOf(requireNotNull(trialNotice.contentIntent)).savedIntent)

            // 2) PaidReminder -> Salao URI própria (não colide com TrialReminder)
            val paidEndsAt = Instant.parse("2026-04-19T02:59:59Z")
            val paidView = ActivationView(
                initialized = true,
                deviceCode = "ABCD-EFGH",
                activated = true,
                problem = null,
                plan = ActivationPlan.PAID,
                expiresAt = paidEndsAt,
                licenseId = UUID.fromString("33333333-3333-4333-8333-333333333333"),
                clockJumpPending = false,
            )
            assertTrue(PaidReminder(context, zone = { saoPaulo }).notifyIfDue(paidView, Instant.parse("2026-04-14T15:00:00Z")))
            val paidNotice = requireNotNull(shadowOf(notifications).getNotification(PaidReminder.NOTIFICATION_ID))
            val tapPaid = Intent(shadowOf(requireNotNull(paidNotice.contentIntent)).savedIntent)

            // 3) RobotAlerts ATIVACAO vs TESTE_VENCIDO vs DESCONECTADO -> URIs distintas por kind
            val alerts = RobotAlerts(context, now = { clock }, zone = { saoPaulo })
            assertTrue(alerts.raise(RobotAlertKind.ATIVACAO))
            val ativacaoNotice = requireNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID))
            val tapAtivacao = Intent(shadowOf(requireNotNull(ativacaoNotice.contentIntent)).savedIntent)
            alerts.clear()

            clock += 40L * 60_000L
            assertTrue(alerts.raise(RobotAlertKind.TESTE_VENCIDO))
            val testeVencidoNotice = requireNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID))
            val tapTesteVencido = Intent(shadowOf(requireNotNull(testeVencidoNotice.contentIntent)).savedIntent)
            alerts.clear()

            clock += 40L * 60_000L
            assertTrue(alerts.raise(RobotAlertKind.DESCONECTADO))
            val desconectadoNotice = requireNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID))
            val tapDesconectado = Intent(shadowOf(requireNotNull(desconectadoNotice.contentIntent)).savedIntent)

            assertEquals("salao://notif/trial", tapTrial.dataString)
            assertEquals("salao://notif/paid", tapPaid.dataString)
            assertEquals("salao://notif/robot/ativacao", tapAtivacao.dataString)
            assertEquals("salao://notif/robot/teste_vencido", tapTesteVencido.dataString)
            assertEquals("salao://notif/robot/desconectado", tapDesconectado.dataString)
            assertNotEquals(tapTrial.dataString, tapPaid.dataString)
            assertNotEquals(tapAtivacao.dataString, tapTesteVencido.dataString)
            assertNotEquals(tapAtivacao.dataString, tapDesconectado.dataString)
            assertFalse("TrialReminder e PaidReminder não podem colidir em filterEquals", tapTrial.filterEquals(tapPaid))
            assertFalse("ATIVACAO e TESTE_VENCIDO não podem colidir em filterEquals", tapAtivacao.filterEquals(tapTesteVencido))
            assertFalse("ATIVACAO e DESCONECTADO não podem colidir em filterEquals", tapAtivacao.filterEquals(tapDesconectado))
            assertTrue(
                "reenvio do mesmo tipo mantém URI determinística para FLAG_UPDATE_CURRENT",
                tapTrial.filterEquals(MainActivity.openActivationIntent(context, source = "trial")),
            )
            assertTrue(
                "reenvio do mesmo tipo mantém URI determinística para FLAG_UPDATE_CURRENT",
                tapPaid.filterEquals(MainActivity.openActivationIntent(context, source = "paid")),
            )
            assertTrue(
                "reenvio do mesmo kind mantém URI determinística para FLAG_UPDATE_CURRENT",
                tapTesteVencido.filterEquals(MainActivity.openActivationIntent(context, source = "robot/teste_vencido")),
            )

            // 4) TrialReminder -> Voltar -> morte de processo -> PaidReminder abre Ativação (não colide).
            context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
            val trialController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapTrial)).setup()
            controller = trialController
            val trialActivity = trialController.get()
            shows(trialActivity, "Ativação", "Código deste aparelho")
            assertFalse(MainActivity.wantsOpenActivation(trialActivity.intent))

            trialActivity.onBackPressedDispatcher.onBackPressed()
            settle(trialActivity)
            shows(trialActivity, "Para o robô funcionar")
            val afterTrial = Bundle()
            trialController.pause().stop().saveInstanceState(afterTrial).destroy()
            controller = null

            val paidController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapPaid)).setup(afterTrial)
            controller = paidController
            val paidActivity = paidController.get()
            shows(paidActivity, "Ativação", "Código deste aparelho")
            assertFalse(MainActivity.wantsOpenActivation(paidActivity.intent))

            paidActivity.onBackPressedDispatcher.onBackPressed()
            settle(paidActivity)
            shows(paidActivity, "Para o robô funcionar")
            val afterPaid = Bundle()
            paidController.pause().stop().saveInstanceState(afterPaid).destroy()
            controller = null

            // Cópia do mesmo PaidReminder já consumido continua ignorada.
            val paidAgainController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapPaid)).setup(afterPaid)
            controller = paidAgainController
            val paidAgainActivity = paidAgainController.get()
            shows(paidAgainActivity, "Para o robô funcionar")
            assertTrue(
                "mesmo PaidReminder já consumido não pode reabrir Ativação",
                texts(paidAgainActivity).none { it.contains("Código deste aparelho") },
            )
            val afterPaidAgain = Bundle()
            paidAgainController.pause().stop().saveInstanceState(afterPaidAgain).destroy()
            controller = null

            // 5) ATIVACAO -> Voltar -> morte de processo -> TESTE_VENCIDO -> Voltar -> morte de processo -> DESCONECTADO (sem colisão).
            val ativacaoController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapAtivacao)).setup(afterPaidAgain)
            controller = ativacaoController
            val ativacaoActivity = ativacaoController.get()
            shows(ativacaoActivity, "Ativação", "Código deste aparelho")
            assertFalse(MainActivity.wantsOpenActivation(ativacaoActivity.intent))

            ativacaoActivity.onBackPressedDispatcher.onBackPressed()
            settle(ativacaoActivity)
            shows(ativacaoActivity, "Para o robô funcionar")
            val afterAtivacao = Bundle()
            ativacaoController.pause().stop().saveInstanceState(afterAtivacao).destroy()
            controller = null

            val testeVencidoController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapTesteVencido)).setup(afterAtivacao)
            controller = testeVencidoController
            val testeVencidoActivity = testeVencidoController.get()
            shows(testeVencidoActivity, "Ativação", "Código deste aparelho")
            assertFalse(MainActivity.wantsOpenActivation(testeVencidoActivity.intent))

            testeVencidoActivity.onBackPressedDispatcher.onBackPressed()
            settle(testeVencidoActivity)
            shows(testeVencidoActivity, "Para o robô funcionar")
            val afterTesteVencido = Bundle()
            testeVencidoController.pause().stop().saveInstanceState(afterTesteVencido).destroy()
            controller = null

            val desconectadoController = Robolectric.buildActivity(MainActivity::class.java, Intent(tapDesconectado)).setup(afterTesteVencido)
            controller = desconectadoController
            val desconectadoActivity = desconectadoController.get()
            shows(desconectadoActivity, "Ligar o robô do WhatsApp", "3 passos rápidos. Leva 1 minuto.")
            assertFalse(MainActivity.wantsOpenRoboGuia(desconectadoActivity.intent))
        } finally {
            notifications.cancelAll()
            notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
            notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
            context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test(timeout = 30_000)
    fun `opening a notification clears pending restoreUriText so the restore dialog does not reappear on return`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val started = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
        controller = started
        val activity = started.get()

        shows(activity, "Atualizações", "Versão do app")
        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar", "Cópia de segurança")

        click(activity, "Cópia de segurança")
        shows(activity, "Fazer cópia agora", "Restaurar cópia")
        click(activity, "Restaurar cópia")
        val request = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("Tocar em Restaurar cópia deve abrir o seletor de documentos", request)
        shadowOf(activity).receiveResult(
            request.intent,
            Activity.RESULT_OK,
            Intent().setData(Uri.parse("content://teste/copia.json")),
        )
        settle(activity)
        shows(activity, "Restaurar substitui a agenda atual. Continuar?")

        // Abrir uma notificação deve limpar o diálogo pendente de restauração.
        started.newIntent(MainActivity.openUpdatesIntent(context))
        settle(activity)
        shows(activity, "Atualizações", "Versão do app")
        assertFalse(
            "diálogo de restauração não pode permanecer aberto após navegar pela notificação",
            texts(activity).any { it.contains("Restaurar substitui a agenda atual. Continuar?") },
        )

        // Ao voltar para Cópia de segurança, o diálogo não pode reaparecer sozinho.
        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar", "Cópia de segurança")
        click(activity, "Cópia de segurança")
        shows(activity, "Fazer cópia agora", "Restaurar cópia")
        assertFalse(
            "diálogo de restauração não pode reaparecer ao voltar para Cópia de segurança",
            texts(activity).any { it.contains("Restaurar substitui a agenda atual. Continuar?") },
        )
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun settle(activity: MainActivity) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val windows = listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: MainActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: MainActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun texts(activity: MainActivity): List<String> =
        unmergedRoots(activity).flatMap { it.walk().toList() }.flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun click(activity: MainActivity, label: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' encontrado; tem: ${texts(activity)}")
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle(activity)
    }

    private fun shows(activity: MainActivity, vararg expected: String) {
        settle(activity)
        var on = texts(activity)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle(activity)
            on = texts(activity)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }
}
