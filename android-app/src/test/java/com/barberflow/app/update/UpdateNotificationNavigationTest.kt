package com.barberflow.app.update

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.AppStartup
import com.barberflow.app.BuildConfig
import com.barberflow.app.MainActivity
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64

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
        val started = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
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
            MainActivity.openUpdatesIntent(context),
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

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun settle(activity: MainActivity) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val decor = activity.window.decorView
            if (decor.isAttachedToWindow) {
                findRoot(decor)?.measureAndLayoutForTest()
            }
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

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun texts(activity: MainActivity): List<String> {
        val root = findRoot(activity.window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return emptyList()
        return root.walk().toList().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }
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
