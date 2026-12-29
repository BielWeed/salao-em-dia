package com.barberflow.app.update

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.AppStartup
import com.barberflow.app.BuildConfig
import com.barberflow.app.MainActivity
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.notificationSettingsOpener
import com.barberflow.app.messaging.robotLicenseProvider
import com.barberflow.app.ui.DOUBLE_TAP_GUARD_MS
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * Testes integrados de UI (Robolectric + Compose) para os consertos r7:
 * - L1: AppEntry arma o alarme inexato próprio de atualização mesmo com robô desligado e sem ativação;
 * - L2: reabrir o app (ON_RESUME) e abrir a tela Atualizações (UpdatePanel) checam respeitando 1 h;
 * - L4: UpdatePanel mostra aviso discreto e "Ligar avisos" quando falta permissão ou o canal está bloqueado;
 * - M2: toque no aviso de perda de ativação abre MainActivity direto na tela Ativação (frio e quente).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class UpdateAndActivationR7UiTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalNotificationSettingsOpener = notificationSettingsOpener

    private var controller: ActivityController<MainActivity>? = null
    private lateinit var testConfig: UpdateConfiguration
    private var clock: Long = 1_800_000_000_000L

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateBackgroundCheck.resetForTest()
        ActivationRuntime.resetForTest()
        KeepAlive.resetPendingForTest()

        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
            .edit().clear().commit()

        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        shadowOf(alarmManager).scheduledAlarms.clear()

        AppStartup.listenerRebinder = { }
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { false }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)

        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        clock = 1_800_000_000_000L
    }

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateRuntime.resetForTest()
        ActivationRuntime.resetForTest()
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)

        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        RobotWatchdog.background = originalWatchdogBackground
        notificationSettingsOpener = originalNotificationSettingsOpener

        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        notifications.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun sampleUpdate(versionName: String = "0.9.5") = VerifiedUpdate(
        versionCode = BuildConfig.VERSION_CODE + 1,
        versionName = versionName,
        downloadUrl = "https://updates.example.test/vnext.apk",
        sha256 = "a".repeat(64),
        expiresAt = clock + 30L * 86_400_000L,
    )

    @Test(timeout = 30_000)
    fun `L1 and L2 opening MainActivity arms independent update alarm with robot off and ON_RESUME re-checks after one hour`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        MessagingSettings(context).clearLocalData()
        robotLicenseProvider = { false }

        val fetches = AtomicInteger(0)
        var nextUpdate: VerifiedUpdate? = null
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.manifestFetcher = {
            fetches.incrementAndGet()
            nextUpdate
        }

        val started = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = started
        val activity = started.get()
        shows(activity, "PREVISTO NO DIA")

        awaitCondition(activity) {
            fetches.get() == 1 && shadowOf(alarmManager).scheduledAlarms.any { alarm ->
                shadowOf(alarm.operation).savedIntent.component?.className == UpdateCheckReceiver::class.java.name
            }
        }
        val updateAlarm = shadowOf(alarmManager).scheduledAlarms.single { alarm ->
            shadowOf(alarm.operation).savedIntent.component?.className == UpdateCheckReceiver::class.java.name
        }
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, updateAlarm.type)
        assertTrue(
            "intervalo deve ficar entre 3 h e 6 h; veio ${updateAlarm.interval}",
            updateAlarm.interval in (3L * 3_600_000L)..(6L * 3_600_000L),
        )
        assertEquals(UpdateBackgroundCheck.ACTION_CHECK, shadowOf(updateAlarm.operation).savedIntent.action)
        assertTrue(shadowOf(updateAlarm.operation).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        doesNotShow(activity, UPDATE_BANNER_TITLE)

        // Voltar ao app 10 min depois respeita a janela de 1 h e não consulta de novo.
        val newer = sampleUpdate()
        nextUpdate = newer
        clock += 10L * 60_000L
        started.pause()
        settle(activity)
        started.resume()
        settle(activity)
        Thread.sleep(200)
        settle(activity)
        assertEquals("dentro de 1 h o ON_RESUME não repete a consulta", 1, fetches.get())
        doesNotShow(activity, UPDATE_BANNER_TITLE)

        // Voltar ao app depois de 1 h no mesmo processo checa novamente e exibe o aviso na tela Hoje.
        clock += UpdateAutoChecker.INTERVAL_MS
        started.pause()
        settle(activity)
        started.resume()
        settle(activity)

        awaitCondition(activity) { fetches.get() == 2 }
        shows(activity, UPDATE_BANNER_TITLE)
    }

    @Test(timeout = 30_000)
    fun `L2 opening UpdatePanel checks for updates and respects the one hour limit`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val fetches = AtomicInteger(0)
        val newer = sampleUpdate(versionName = "0.9.5")
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { clock }
        UpdateRuntime.manifestFetcher = {
            fetches.incrementAndGet()
            newer
        }

        // Abre direto na tela Atualizações sem passar por HojeScreen.
        val first = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
        controller = first
        val firstActivity = first.get()

        awaitCondition(firstActivity) { fetches.get() == 1 }
        shows(firstActivity, "Atualizações", "Versão nova disponível: 0.9.5", "Atualizar agora")

        // Reabrir a tela Atualizações dentro de 1 h não refaz a chamada de rede.
        first.pause().stop().destroy()
        controller = null
        clock += 10L * 60_000L
        UpdateRuntime.manifestFetcher = {
            fetches.incrementAndGet()
            null
        }
        val second = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
        controller = second
        val secondActivity = second.get()
        shows(secondActivity, "Atualizações", "Atualizar agora")
        Thread.sleep(200)
        settle(secondActivity)
        assertEquals("abrir UpdatePanel dentro de 1 h não pode repetir rede", 1, fetches.get())
    }

    @Test(timeout = 30_000)
    fun `L4 UpdatePanel shows discreet alerts-off line and Ligar avisos for missing permission and blocked channel`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()

        // 1) Sem permissão POST_NOTIFICATIONS (Android 13+): mostra aviso discreto e pede permissão ao tocar.
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(false)

        val first = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
        controller = first
        val firstActivity = first.get()
        shows(firstActivity, "Versão do app", UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)

        click(firstActivity, UPDATE_ALERTS_ACTION_LABEL)
        val permissionRequest = shadowOf(firstActivity).lastRequestedPermission
        assertNotNull("Ligar avisos deve pedir POST_NOTIFICATIONS quando Android ainda pode perguntar", permissionRequest)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), permissionRequest.requestedPermissions.toList())
        assertEquals(1, RobotWatchState(context).permissionRequests)

        // Ao conceder a permissão, a linha discreta some.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        firstActivity.onRequestPermissionsResult(
            permissionRequest.requestCode,
            permissionRequest.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        awaitCondition(firstActivity) { texts(firstActivity).none { it.contains(UPDATE_ALERTS_OFF_TEXT) } }
        doesNotShow(firstActivity, UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)

        first.pause().stop().destroy()
        controller = null

        // 2) Com permissão concedida mas canal versao_nova bloqueado: mostra aviso e abre ajustes do app.
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        notifications.createNotificationChannel(
            NotificationChannel(
                UpdateNotification.CHANNEL_ID,
                UpdateNotification.CHANNEL_NAME,
                NotificationManager.IMPORTANCE_NONE,
            ),
        )
        val second = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
        controller = second
        val secondActivity = second.get()
        shows(secondActivity, "Versão do app", UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)

        click(secondActivity, UPDATE_ALERTS_ACTION_LABEL)
        assertNull("com permissão já concedida não abre diálogo de permissão", shadowOf(secondActivity).lastRequestedPermission)
        val settingsIntent = shadowOf(secondActivity).nextStartedActivity
        assertNotNull("com canal bloqueado Ligar avisos abre configurações de notificação do app", settingsIntent)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, settingsIntent.action)
        assertEquals(context.packageName, settingsIntent.getStringExtra(Settings.EXTRA_APP_PACKAGE))

        // Ao reativar o canal nos Ajustes e voltar (ON_RESUME), a linha discreta desaparece.
        second.pause()
        settle(secondActivity)
        // Recriar um canal apagado devolve o antigo (importância só baixa); apagar já deixa de contar como bloqueado.
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        second.resume()
        awaitCondition(secondActivity) { texts(secondActivity).none { it.contains(UPDATE_ALERTS_OFF_TEXT) } }
        doesNotShow(secondActivity, UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)
    }

    @Test(timeout = 30_000)
    fun `L4 UpdatePanel shows assertive error when opening notification settings fails and clears it when alerts return`() {
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        notifications.createNotificationChannel(
            NotificationChannel(
                UpdateNotification.CHANNEL_ID,
                UpdateNotification.CHANNEL_NAME,
                NotificationManager.IMPORTANCE_NONE,
            ),
        )
        notificationSettingsOpener = { false }
        try {
            val started = Robolectric.buildActivity(MainActivity::class.java, MainActivity.openUpdatesIntent(context)).setup()
            controller = started
            val activity = started.get()
            shows(activity, "Versão do app", UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)
            doesNotShow(activity, UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

            click(activity, UPDATE_ALERTS_ACTION_LABEL)
            shows(activity, UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
            assertNull("opener com falha não deve iniciar tela externa", shadowOf(activity).nextStartedActivity)
            val errorNode = roots(activity)
                .flatMap { it.walk().toList() }
                .firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                        it.text == UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT
                    }
                }
            assertNotNull("erro ao abrir ajustes deve estar na árvore semântica", errorNode)
            assertEquals(
                LiveRegionMode.Assertive,
                errorNode!!.config.getOrNull(SemanticsProperties.LiveRegion),
            )

            // Se o 2o toque conseguir abrir os Ajustes, limpa o erro mesmo voltando sem ativar os alertas.
            var openedSecondTap = false
            notificationSettingsOpener = {
                openedSecondTap = true
                true
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            click(activity, UPDATE_ALERTS_ACTION_LABEL)
            assertTrue("2o toque deve invocar notificationSettingsOpener", openedSecondTap)
            started.pause()
            settle(activity)
            started.resume()
            shows(activity, UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)
            doesNotShow(activity, UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)

            // Nova falha exibe o erro novamente; ao reativar os alertas e voltar (ON_RESUME), aviso e erro desaparecem.
            notificationSettingsOpener = { false }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            click(activity, UPDATE_ALERTS_ACTION_LABEL)
            shows(activity, UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
            started.pause()
            settle(activity)
            notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
            started.resume()
            awaitCondition(activity) { texts(activity).none { it.contains(UPDATE_ALERTS_OFF_TEXT) } }
            doesNotShow(
                activity,
                UPDATE_ALERTS_OFF_TEXT,
                UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT,
                UPDATE_ALERTS_ACTION_LABEL,
            )

            // Se os alertas voltarem a ficar desligados, o erro antigo não reaparece (foi resetado).
            started.pause()
            settle(activity)
            shadowOf(notifications).setNotificationsEnabled(false)
            started.resume()
            shows(activity, UPDATE_ALERTS_OFF_TEXT, UPDATE_ALERTS_ACTION_LABEL)
            doesNotShow(activity, UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT)
        } finally {
            notificationSettingsOpener = originalNotificationSettingsOpener
        }
    }

    @Test(timeout = 30_000)
    fun `M2 tapping the activation alert opens MainActivity straight on ActivationPanel in cold start and warm start`() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        robotLicenseProvider = { false }

        RobotWatchdog.run(context)
        val posted = requireNotNull(shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID))
        val tapIntent = Intent(shadowOf(requireNotNull(posted.contentIntent)).savedIntent)

        // Abertura fria (mesmo com onboarding incompleto): abre direto em Ativação e consome o extra.
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", false).commit()
        val cold = Robolectric.buildActivity(MainActivity::class.java, tapIntent).setup()
        controller = cold
        val coldActivity = cold.get()
        shows(coldActivity, "Ativação", "Código deste aparelho")
        assertFalse("extra de ativação deve ser consumido", MainActivity.wantsOpenActivation(coldActivity.intent))

        // Voltando para Instalação e recriando (rotação), não pula de volta para Ativação.
        coldActivity.onBackPressedDispatcher.onBackPressed()
        settle(coldActivity)
        shows(coldActivity, "Para o robô funcionar")

        cold.recreate()
        val recreated = cold.get()
        settle(recreated)
        shows(recreated, "Para o robô funcionar")

        cold.pause().stop().destroy()
        controller = null

        // Abertura quente via onNewIntent quando MainActivity já está aberta em Hoje.
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val warm = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = warm
        val warmActivity = warm.get()
        shows(warmActivity, "PREVISTO NO DIA")

        warm.newIntent(MainActivity.openActivationIntent(context))
        settle(warmActivity)
        shows(warmActivity, "Ativação", "Código deste aparelho")
        assertFalse("extra via onNewIntent deve ser consumido", MainActivity.wantsOpenActivation(warmActivity.intent))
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

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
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

    private fun texts(activity: MainActivity): List<String> =
        unmergedRoots(activity).flatMap { it.walk().toList() }
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    private fun shows(activity: MainActivity, vararg expected: String) {
        settle(activity)
        var on = texts(activity)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 60) {
            Thread.sleep(25)
            settle(activity)
            on = texts(activity)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun doesNotShow(activity: MainActivity, vararg unexpected: String) {
        settle(activity)
        val on = texts(activity)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun click(activity: MainActivity, label: String) {
        val node = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(activity)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "botão '$label' recusou o toque" }
        settle(activity)
    }

    private fun awaitCondition(activity: MainActivity, timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
            settle(activity)
        }
        assertTrue("condição esperada não foi atingida dentro de ${timeoutMs}ms", predicate())
    }
}
