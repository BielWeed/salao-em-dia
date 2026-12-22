package com.barberflow.app.messaging

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Falha só na leitura da contagem de conversas não pode anular o [RobotStatus] nem travar a chave do robô. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotStatusFailureTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val keys = TestKeys(temporary.newFolder("vault"))
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
        }
        shadowOf(context.packageManager).installPackage(info)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        ActivationRuntime.resetForTest()
        MessagingSettings(context).setListenerConnected(false)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        db.close()
    }

    @Test
    fun `readRobotStatus survives dropped conversation_sessions and preserves paused state`() = runBlocking {
        db.openHelper.writableDatabase.execSQL("DROP TABLE conversation_sessions")

        val active = readRobotStatus(context, db)
        assertTrue(active.licensed)
        assertTrue(active.notificationPermission)
        assertTrue(active.listenerConnected)
        assertTrue(active.operationalConsent)
        assertFalse(active.paused)
        assertTrue(active.isActive)
        assertEquals(0, active.pausedConversations)
        assertEquals(0, active.blockedConversations)
        assertFalse(active.needsAttention)
        assertFalse(active.contagemConferida)

        MessagingSettings(context).paused = true
        val paused = readRobotStatus(context, db)
        assertTrue(paused.licensed)
        assertTrue(paused.notificationPermission)
        assertTrue(paused.listenerConnected)
        assertTrue(paused.operationalConsent)
        assertTrue(paused.paused)
        assertFalse(paused.isActive)
        assertEquals(0, paused.pausedConversations)
        assertEquals(0, paused.blockedConversations)
        assertFalse(paused.contagemConferida)
    }

    @Test
    fun `readRobotStatus survives dropped messaging_bindings and preserves paused state`() = runBlocking {
        db.openHelper.writableDatabase.execSQL("DROP TABLE messaging_bindings")

        val active = readRobotStatus(context, db)
        assertTrue(active.licensed)
        assertTrue(active.notificationPermission)
        assertTrue(active.operationalConsent)
        assertFalse(active.paused)
        assertTrue(active.isActive)
        assertEquals(0, active.pausedConversations)
        assertEquals(0, active.blockedConversations)
        assertFalse(active.contagemConferida)

        MessagingSettings(context).paused = true
        val paused = readRobotStatus(context, db)
        assertTrue(paused.paused)
        assertFalse(paused.isActive)
        assertFalse(paused.contagemConferida)
    }

    @Test
    fun `readRobotStatus marks contagemConferida true when database tables are healthy`() = runBlocking {
        val healthy = readRobotStatus(context, db)
        assertTrue(healthy.isActive)
        assertEquals(0, healthy.pausedConversations)
        assertTrue(healthy.contagemConferida)
    }

    @Test
    fun `readRobotStatus treats disabled WhatsApp Business package as not installed`() = runBlocking {
        val disabled = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = false
            }
        }
        shadowOf(context.packageManager).installPackage(disabled)

        assertFalse(isWhatsAppBusinessInstalled(context))
        val status = readRobotStatus(context, db)
        assertFalse(status.whatsappBusinessInstalled)
        assertFalse(status.isActive)
    }
}
