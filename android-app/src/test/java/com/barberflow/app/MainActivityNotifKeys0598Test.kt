package com.barberflow.app

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateRuntime
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class MainActivityNotifKeys0598Test {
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
            .edit().clear().putBoolean("completed", true).commit()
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
    fun `cold launch u1 then onNewIntent u2 then save and recreate with original u1 does not reopen Updates`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        val u2 = MainActivity.openActivationIntent(context, source = "trial")
        assertEquals(0, u1.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()

        shows(activity, "Atualizações", "Versão do app")
        assertFalse(MainActivity.wantsOpenUpdates(activity.intent))

        started.newIntent(Intent(u2))
        settle(activity)
        shows(activity, "Ativação", "Código deste aparelho")
        assertFalse(MainActivity.wantsOpenActivation(activity.intent))

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null

        val recreatedController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(u1),
        ).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()

        shows(recreated, "Para o robô funcionar")
        assertTrue(
            "u1 já consumida na abertura fria não pode reabrir Atualizações após onNewIntent(u2)",
            texts(recreated).none { it.contains("Versão do app") },
        )
        assertFalse("extra reapresentado em u1 deve ser limpo", MainActivity.wantsOpenUpdates(recreated.intent))
        assertNull(
            "token reapresentado em u1 deve ser limpo",
            recreated.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN),
        )
    }

    @Test(timeout = 60_000)
    fun `cold launch u1 then 20 onNewIntents then save and recreate with original u1 never evicts launch key`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        assertEquals(0, u1.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()

        shows(activity, "Atualizações", "Versão do app")
        assertFalse(MainActivity.wantsOpenUpdates(activity.intent))

        for (index in 2..20) {
            started.newIntent(MainActivity.openActivationIntent(context, source = "trial-$index"))
            settle(activity)
        }
        started.newIntent(MainActivity.openRoboGuiaIntent(context, source = "guia-21"))
        settle(activity)
        shows(activity, "Ligar o robô do WhatsApp", "3 passos rápidos. Leva 1 minuto.")
        assertFalse(MainActivity.wantsOpenRoboGuia(activity.intent))

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null

        val recreatedController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(u1),
        ).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()

        shows(recreated, "Para o robô funcionar")
        assertTrue(
            "u1 nunca pode ser expulsa mesmo após 20 onNewIntents",
            texts(recreated).none { it.contains("Versão do app") },
        )
        assertFalse("extra reapresentado em u1 deve ser limpo", MainActivity.wantsOpenUpdates(recreated.intent))
        assertNull(recreated.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
    }

    @Test(timeout = 30_000)
    fun `recreation after process death with unseen notification u99 opens destination normally`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        val u2 = MainActivity.openActivationIntent(context, source = "trial")
        val u99 = MainActivity.openRoboGuiaIntent(context, source = "guia-99")

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()
        shows(activity, "Atualizações", "Versão do app")

        started.newIntent(Intent(u2))
        settle(activity)
        shows(activity, "Ativação", "Código deste aparelho")

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null

        val recreatedController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(u99),
        ).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()

        shows(recreated, "Ligar o robô do WhatsApp", "3 passos rápidos. Leva 1 minuto.")
        assertFalse("extra de u99 deve ser consumido após abrir o destino", MainActivity.wantsOpenRoboGuia(recreated.intent))
        assertNull(recreated.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
    }

    @Test(timeout = 30_000)
    fun `recreation with FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY still ignores unseen notification`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        val u2 = MainActivity.openActivationIntent(context, source = "trial")
        val unseenFromHistory = MainActivity.openRoboGuiaIntent(context, source = "guia-history")
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()
        shows(activity, "Atualizações", "Versão do app")

        started.newIntent(Intent(u2))
        settle(activity)
        shows(activity, "Ativação", "Código deste aparelho")

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null

        val recreatedController = Robolectric.buildActivity(
            MainActivity::class.java,
            unseenFromHistory,
        ).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()

        shows(recreated, "Para o robô funcionar")
        assertTrue(
            "FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY deve continuar ignorando até notificação não vista",
            texts(recreated).none { it.contains("Ligar o robô do WhatsApp") },
        )
    }

    @Test(timeout = 60_000)
    fun `eviction drops oldest non-launch key while keeping launch key and newest keys`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        val u2 = MainActivity.openActivationIntent(context, source = "trial-2")
        val u17 = MainActivity.openRoboGuiaIntent(context, source = "guia-17")

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()
        shows(activity, "Atualizações", "Versão do app")

        started.newIntent(Intent(u2))
        settle(activity)
        for (index in 3..16) {
            started.newIntent(MainActivity.openActivationIntent(context, source = "trial-$index"))
            settle(activity)
        }
        started.newIntent(Intent(u17))
        settle(activity)
        shows(activity, "Ligar o robô do WhatsApp", "3 passos rápidos. Leva 1 minuto.")

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        val savedState1 = Bundle()
        started.pause().stop().saveInstanceState(savedState1).destroy()
        controller = null

        val u1Controller = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup(savedState1)
        controller = u1Controller
        val u1Recreated = u1Controller.get()
        shows(u1Recreated, "Para o robô funcionar")
        assertTrue(
            "u1 (chave de abertura) deve continuar bloqueada após 16 onNewIntents",
            texts(u1Recreated).none { it.contains("Versão do app") },
        )
        assertFalse(MainActivity.wantsOpenUpdates(u1Recreated.intent))

        val savedState2 = Bundle()
        u1Controller.pause().stop().saveInstanceState(savedState2).destroy()
        controller = null

        val u17Controller = Robolectric.buildActivity(MainActivity::class.java, Intent(u17)).setup(savedState2)
        controller = u17Controller
        val u17Recreated = u17Controller.get()
        shows(u17Recreated, "Para o robô funcionar")
        assertTrue(
            "u17 (mais recente) deve continuar bloqueada",
            texts(u17Recreated).none { it.contains("Ligar o robô do WhatsApp") },
        )
        assertFalse(MainActivity.wantsOpenRoboGuia(u17Recreated.intent))

        val savedState3 = Bundle()
        u17Controller.pause().stop().saveInstanceState(savedState3).destroy()
        controller = null

        val u2Controller = Robolectric.buildActivity(MainActivity::class.java, Intent(u2)).setup(savedState3)
        controller = u2Controller
        val u2Recreated = u2Controller.get()
        shows(u2Recreated, "Ativação", "Código deste aparelho")
        assertFalse(MainActivity.wantsOpenActivation(u2Recreated.intent))
    }

    @Test(timeout = 30_000)
    fun `legacy single consumed_notification_key bundle entry is respected after in-flight upgrade`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        val token = requireNotNull(u1.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
        val legacyKey = "u=true|a=false|r=false|b=false|t=|d=${u1.dataString.orEmpty()}|k=$token"
        val legacyState = Bundle().apply {
            putString("consumed_notification_key", legacyKey)
        }

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup(legacyState)
        controller = started
        val activity = started.get()

        shows(activity, "PREVISTO NO DIA")
        assertTrue(
            "chave legada salva antes do upgrade deve impedir replay de u1",
            texts(activity).none { it.contains("Versão do app") },
        )
        assertFalse(MainActivity.wantsOpenUpdates(activity.intent))

        val afterLegacy = Bundle()
        started.pause().stop().saveInstanceState(afterLegacy).destroy()
        controller = null

        val u99 = MainActivity.openActivationIntent(context, source = "trial-99")
        val nextController = Robolectric.buildActivity(MainActivity::class.java, Intent(u99)).setup(afterLegacy)
        controller = nextController
        val next = nextController.get()

        shows(next, "Ativação", "Código deste aparelho")
        assertFalse(MainActivity.wantsOpenActivation(next.intent))
    }

    @Test(timeout = 60_000)
    fun `16 oversized onNewIntents store only fixed SHA-256 hashes under 4 KB and still block u1 replay`() {
        val u1 = MainActivity.openUpdatesIntent(context)
            .setData(Uri.parse("salao://notif/u1-" + "u".repeat(32 * 1024)))
            .putExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN, "u1-" + "v".repeat(32 * 1024))
        assertEquals(0, u1.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()
        shows(activity, "Atualizações", "Versão do app")
        assertFalse(MainActivity.wantsOpenUpdates(activity.intent))

        for (index in 2..17) {
            val oversized = MainActivity.openActivationIntent(
                context,
                source = "$index-" + "a".repeat(32 * 1024),
            ).putExtra(
                MainActivity.EXTRA_NOTIFICATION_TOKEN,
                "$index-" + "b".repeat(32 * 1024),
            )
            started.newIntent(oversized)
            settle(activity)
        }
        shows(activity, "Ativação", "Código deste aparelho")

        activity.onBackPressedDispatcher.onBackPressed()
        settle(activity)
        shows(activity, "Para o robô funcionar")

        val savedState = Bundle()
        started.pause().stop().saveInstanceState(savedState).destroy()
        controller = null

        val savedLaunch = requireNotNull(savedState.getString("launch_notification_key"))
        val savedKeys = requireNotNull(savedState.getStringArrayList("consumed_notification_keys"))
        assertEquals(64, savedLaunch.length)
        assertTrue(savedLaunch.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(16, savedKeys.size)
        assertTrue(savedKeys.all { key -> key.length == 64 && key.all { c -> c in '0'..'9' || c in 'a'..'f' } })
        assertTrue(savedLaunch in savedKeys)

        val notifOnlyBundle = Bundle().apply {
            putString("launch_notification_key", savedLaunch)
            putStringArrayList("consumed_notification_keys", savedKeys)
        }
        val notifOnlyBytes = parcelSize(notifOnlyBundle)
        assertTrue(
            "chaves de notificação salvas após 16 intents de 64 KB devem ficar < 4096 bytes, mas tiveram $notifOnlyBytes bytes",
            notifOnlyBytes < 4_096,
        )
        val totalSavedBytes = parcelSize(savedState)
        assertTrue(
            "Bundle total salvo após 16 intents de 64 KB deve ficar < 16384 bytes, mas teve $totalSavedBytes bytes",
            totalSavedBytes < 16_384,
        )

        val recreatedController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(u1),
        ).setup(savedState)
        controller = recreatedController
        val recreated = recreatedController.get()

        shows(recreated, "Para o robô funcionar")
        assertTrue(
            "u1 gigante já consumida não pode reabrir Atualizações",
            texts(recreated).none { it.contains("Versão do app") },
        )
        assertFalse("extra reapresentado em u1 deve ser limpo", MainActivity.wantsOpenUpdates(recreated.intent))
        assertNull(recreated.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
    }

    @Test(timeout = 60_000)
    fun `recreate with unseen u2 updates pinned launch key so u2 survives 16 onNewIntents`() {
        val u1 = MainActivity.openUpdatesIntent(context)
        val u2 = MainActivity.openActivationIntent(context, source = "recreate-u2")
        assertEquals(0, u1.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertEquals(0, u2.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        val started = Robolectric.buildActivity(MainActivity::class.java, Intent(u1)).setup()
        controller = started
        val activity = started.get()
        shows(activity, "Atualizações", "Versão do app")
        assertFalse(MainActivity.wantsOpenUpdates(activity.intent))

        val savedState1 = Bundle()
        started.pause().stop().saveInstanceState(savedState1).destroy()
        controller = null
        val savedLaunch1 = requireNotNull(savedState1.getString("launch_notification_key"))

        val recreatedController1 = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(u2),
        ).setup(savedState1)
        controller = recreatedController1
        val recreated1 = recreatedController1.get()
        shows(recreated1, "Ativação", "Código deste aparelho")
        assertFalse(MainActivity.wantsOpenActivation(recreated1.intent))
        assertNull(recreated1.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))

        recreated1.onBackPressedDispatcher.onBackPressed()
        settle(recreated1)
        shows(recreated1, "Para o robô funcionar")

        for (index in 3..18) {
            recreatedController1.newIntent(MainActivity.openRoboGuiaIntent(context, source = "guia-$index"))
            settle(recreated1)
        }
        shows(recreated1, "Ligar o robô do WhatsApp", "3 passos rápidos. Leva 1 minuto.")

        recreated1.onBackPressedDispatcher.onBackPressed()
        settle(recreated1)
        shows(recreated1, "Para o robô funcionar")

        val savedState2 = Bundle()
        recreatedController1.pause().stop().saveInstanceState(savedState2).destroy()
        controller = null

        val savedLaunch2 = requireNotNull(savedState2.getString("launch_notification_key"))
        val savedKeys2 = requireNotNull(savedState2.getStringArrayList("consumed_notification_keys"))
        assertTrue("launch_notification_key deve mudar de u1 para u2 na recriação", savedLaunch1 != savedLaunch2)
        assertEquals(16, savedKeys2.size)
        assertTrue("u2 deve permanecer fixada após 16 onNewIntents", savedLaunch2 in savedKeys2)

        val recreatedController2 = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(u2),
        ).setup(savedState2)
        controller = recreatedController2
        val recreated2 = recreatedController2.get()

        shows(recreated2, "Para o robô funcionar")
        assertTrue(
            "u2 aceita na recriação não pode reabrir Ativação após 16 onNewIntents",
            texts(recreated2).none { it.contains("Código deste aparelho") },
        )
        assertFalse("extra reapresentado em u2 deve ser limpo", MainActivity.wantsOpenActivation(recreated2.intent))
        assertNull(
            "token reapresentado em u2 deve ser limpo",
            recreated2.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN),
        )
    }

    private fun parcelSize(bundle: Bundle): Int {
        val parcel = Parcel.obtain()
        return try {
            bundle.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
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
