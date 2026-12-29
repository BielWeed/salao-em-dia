package com.barberflow.app.messaging

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.barberflow.app.BuildConfig
import com.barberflow.app.data.AppDatabase
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Contador "parou sem avisar" (spec D): o processo morreu com o robô ligado e conectado, sem passar por
 * onListenerDisconnected/onDestroy. Atualizar o app e reiniciar o celular NÃO são "parou sem avisar".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StoppedWithoutWarningTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val watch get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val originalBoot = StoppedWithoutWarning.bootCountProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalListenerBackground = WhatsAppNotificationService.background
    private var boot = 7
    private val version = 12
    private val at = 1_700_000_000_000L

    @Before fun configured() {
        WhatsAppNotificationService.background = { it.run() }
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        watch.edit().clear().commit()
        MessagingSettings(context).apply { setListenerConnected(false); operationalEnabled = true; paused = false }
        StoppedWithoutWarning.bootCountProvider = { boot }
        KeepAlive.enabled = { true }
        // Primeira abertura desta versão neste celular: só registra versão e boot, nunca conta.
        StoppedWithoutWarning.onAppCreate(context, version, at)
        assertEquals(0, StoppedWithoutWarning.read(context).total)
    }

    @After fun restore() {
        WhatsAppNotificationService.background = originalListenerBackground
        StoppedWithoutWarning.bootCountProvider = originalBoot
        KeepAlive.enabled = originalEnabled
        MessagingSettings(context).setListenerConnected(false)
        AppDatabase.resetForTest()
    }

    /** O processo morre sem avisar: a marca "estava conectado" fica no disco e o processo seguinte começa do zero. */
    private fun processDiesWhileConnected() {
        MessagingSettings(context).setListenerConnected(true)
        assertTrue(watch.getBoolean("listener_last_known_connected", false))
    }

    @Test fun `the flag follows the listener connection`() {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        assertTrue(watch.getBoolean("listener_last_known_connected", false))
        settings.setListenerConnected(false)
        assertFalse(watch.getBoolean("listener_last_known_connected", true))
    }

    @Test fun `the service writes the flag on connect, on disconnect and on destroy`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        service.activeNotificationsProvider = { emptyArray() }
        service.onListenerConnected()
        assertTrue(watch.getBoolean("listener_last_known_connected", false))
        service.onListenerDisconnected()
        assertFalse(watch.getBoolean("listener_last_known_connected", true))
        service.onListenerConnected()
        controller.destroy()
        assertFalse("destruir o serviço é parada COM aviso", watch.getBoolean("listener_last_known_connected", true))
    }

    @Test fun `process killed while connected and the robot on counts one stop without warning`() {
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 5_000L)
        val counts = StoppedWithoutWarning.read(context)
        assertEquals(1, counts.total)
        assertEquals(at + 5_000L, counts.lastAt)
        assertFalse("a marca é limpa depois de contar", watch.getBoolean("listener_last_known_connected", true))
    }

    @Test fun `counting happens once per death, not once per app creation`() {
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        StoppedWithoutWarning.onAppCreate(context, version, at + 2_000L)
        StoppedWithoutWarning.onAppCreate(context, version, at + 3_000L)
        assertEquals(1, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `a listener that was already disconnected is not a stop without warning`() {
        MessagingSettings(context).setListenerConnected(true)
        MessagingSettings(context).setListenerConnected(false)
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        assertEquals(0, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `robot paused or never configured is not counted and the flag is still cleared`() {
        processDiesWhileConnected()
        MessagingSettings(context).paused = true
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        assertEquals("a dona pausou: parar é o esperado", 0, StoppedWithoutWarning.read(context).total)
        assertFalse(watch.getBoolean("listener_last_known_connected", true))

        processDiesWhileConnected()
        MessagingSettings(context).clearLocalData()
        StoppedWithoutWarning.onAppCreate(context, version, at + 2_000L)
        assertEquals(0, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `an app update is not counted - the system kills the old process on purpose`() {
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version + 1, at + 1_000L)
        assertEquals(0, StoppedWithoutWarning.read(context).total)
        assertFalse(watch.getBoolean("listener_last_known_connected", true))

        // A versão nova ficou registrada: a próxima morte já conta.
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version + 1, at + 2_000L)
        assertEquals(1, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `a phone restart is not counted either`() {
        processDiesWhileConnected()
        boot += 1
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        assertEquals(0, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `the first run of this feature on an existing install is not counted`() {
        watch.edit().clear().commit()
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        assertEquals(0, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `it records whether the always-on mode was on so the two channels can be compared later`() {
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L, keepAliveOn = true)
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 2_000L, keepAliveOn = false)
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 3_000L, keepAliveOn = false)
        val counts = StoppedWithoutWarning.read(context)
        assertEquals(3, counts.total)
        assertEquals(1, counts.withKeepAlive)
        assertEquals(2, counts.withoutKeepAlive)
        assertEquals(at + 3_000L, counts.lastAt)
    }

    @Test fun `by default the mode that was running is the build flag seen through KeepAlive`() {
        KeepAlive.enabled = { false }
        processDiesWhileConnected()
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        assertEquals(1, StoppedWithoutWarning.read(context).withoutKeepAlive)
    }

    @Test fun `Application onCreate runs the counter and survives a broken store`() {
        processDiesWhileConnected()
        watch.edit().putInt("last_version_code", BuildConfig.VERSION_CODE).putInt("last_boot_count", boot).commit()
        (context as Application).onCreate()
        assertEquals("o Application chama o contador", 1, StoppedWithoutWarning.read(context).total)
    }

    @Test fun `an app update clears keepAlivePermanentFailure even when disconnected, while reboot or same version keeps it`() {
        val state = RobotWatchState(context)

        // Mesma versão e mesmo boot: mantém a trava.
        state.keepAlivePermanentFailure = true
        StoppedWithoutWarning.onAppCreate(context, version, at + 1_000L)
        assertTrue("mesma versão e mesmo boot mantêm keepAlivePermanentFailure", state.keepAlivePermanentFailure)

        // Simples reinício (sem troca de versão): NUNCA limpa a trava.
        boot += 1
        StoppedWithoutWarning.onAppCreate(context, version, at + 2_000L)
        assertTrue("reinício sem troca de versão nunca limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)

        // Troca de versão (mesmo com ouvinte desconectado / OEM suprimindo MY_PACKAGE_REPLACED): limpa a trava.
        MessagingSettings(context).setListenerConnected(false)
        assertFalse(watch.getBoolean("listener_last_known_connected", false))
        StoppedWithoutWarning.onAppCreate(context, version + 1, at + 3_000L)
        assertFalse("atualização de versão limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)
    }

    @Test fun `expired hourly pause on app create is not released and does not count as stop without warning`() {
        processDiesWhileConnected()
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("operational", true)
            .putBoolean("paused", true)
            .putBoolean("op_hourly_limit_paused", true)
            .putLong("op_hourly_limit_resume_at", at - 60_000L)
            .commit()
        RobotWatchState(context).recordAlive(at - 120_000L, force = true)

        val commitCalls = AtomicInteger(0)
        val spyContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun apply() {
                                editor.apply()
                            }
                            override fun commit(): Boolean {
                                commitCalls.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }

        StoppedWithoutWarning.onAppCreate(spyContext, version, at + 1_000L)

        assertEquals("onAppCreate não pode liberar pausa horária com commit()", 0, commitCalls.get())
        assertEquals("morte durante pausa da hora não conta como parada sem aviso", 0, StoppedWithoutWarning.read(context).total)
        assertFalse(watch.getBoolean("listener_last_known_connected", true))
        assertTrue(prefs.getBoolean("paused", false))
        assertTrue(prefs.getBoolean("op_hourly_limit_paused", false))
    }
}
