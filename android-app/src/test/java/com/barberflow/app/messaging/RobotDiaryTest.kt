package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Intent
import android.os.Process
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class RobotDiaryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var clock = 1_000_000L
    private fun diary() = RobotDiary(context, now = { clock })

    @Before fun clean() {
        context.getSharedPreferences("robot_diary", 0).edit().clear().commit()
        context.getSharedPreferences("robot_watch", 0).edit().clear().commit()
    }

    @Test fun `several events in one tick are all kept`() {
        diary().recordTick(lateMs = 6 * 60_000L, bucket = 40, batteryFree = false, listenerUp = false)
        val types = diary().events().map { it.type }
        assertEquals(listOf(RobotDiary.VIGIA_ATRASOU, RobotDiary.VIGIA_SEM_OUVINTE, RobotDiary.BALDE, RobotDiary.BATERIA), types)
    }

    @Test fun `bucket and battery only become events when they change`() {
        diary().recordTick(lateMs = 0L, bucket = 10, batteryFree = true, listenerUp = true)
        diary().recordTick(lateMs = 1_000L, bucket = 10, batteryFree = true, listenerUp = true)
        diary().recordTick(lateMs = 1_000L, bucket = 45, batteryFree = true, listenerUp = true)
        val events = diary().events()
        assertEquals(listOf(RobotDiary.BALDE, RobotDiary.BATERIA, RobotDiary.BALDE), events.map { it.type })
        assertEquals(45L, events.last().value)
        val report = diary().report(null, ZoneId.of("UTC"))
        assertTrue(report.any { it.startsWith("Vigia: 3 rodadas; 0 sem ouvinte") })
        assertTrue(report.any { it.startsWith("Balde do Android: agora restrito; rodadas: ativo 2, restrito 1") })
    }

    @Test fun `a late watchdog under five minutes is counted but not listed`() {
        diary().recordTick(lateMs = 4 * 60_000L, bucket = null, batteryFree = null, listenerUp = true)
        assertTrue(diary().events().isEmpty())
        assertTrue(diary().report(null).any { it.contains("maior atraso 4 min") })
    }

    @Test fun `reply delays fall into bands and only slow ones are listed`() {
        diary().recordReply(5_000L)
        diary().recordReply(90_000L)
        diary().recordReply(400_000L)
        diary().recordReply(-50L)
        val report = diary().report(null)
        assertTrue(report.any { it.startsWith("Respostas medidas: 4; média 2 min; maior 6 min; até 30 s 2, até 2 min 1, até 10 min 1, mais 0") })
        assertEquals(listOf(RobotDiary.RESPOSTA_LENTA), diary().events().map { it.type })
    }

    @Test fun `event list keeps only the newest entries`() {
        repeat(RobotDiary.MAX_EVENTS + 5) { clock += 1; diary().recordDisconnected() }
        val events = diary().events()
        assertEquals(RobotDiary.MAX_EVENTS, events.size)
        assertEquals(clock, events.last().at)
    }

    @Test fun `outage shows duration and start in the report`() {
        clock = 3_600_000L
        diary().recordOutage(from = 3_600_000L - 720_000L, durationMs = 720_000L)
        val line = diary().report(null, ZoneId.of("UTC")).last()
        assertEquals("01/01 01:00:00 ouvinte voltou após 12 min sem sinal (desde 01/01 00:48:00)", line)
    }

    @Test fun `report includes listener outage counters from the watch state`() {
        val watch = RobotWatchState(context, now = { clock })
        watch.recordAlive(1_000L, force = true)
        watch.onListenerConnectedHeartbeat(at = 181_000L)
        assertTrue(diary().report(watch).first().startsWith("Quedas do ouvinte: 1; total 3 min; maior 3 min; última 3 min"))
    }

    @Test fun `corrupt event lines are skipped instead of breaking the report`() {
        context.getSharedPreferences("robot_diary", 0).edit().putString("events", "lixo\n5;QUEDA;60000;1\n;;;").commit()
        assertEquals(1, diary().events().size)
        assertFalse(diary().report(null).contains("Diário indisponível"))
    }

    @Test fun `a sent reply records the delay since the newest customer message`() = runBlocking {
        val peer = Person.Builder().setName("Cliente").setKey("peer").build()
        val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply"), PendingIntent.FLAG_UPDATE_CURRENT)
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).addRemoteInput(RemoteInput.Builder("reply").build()).build()
        val style = Notification.MessagingStyle(Person.Builder().setName("Loja").setKey("self").build()).setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message("oi", 1000L, peer))
        val built = Notification.Builder(context, "test").setShortcutId("chat").setStyle(style).addAction(action).build()
        val current = StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, built, Process.myUserHandle(), 1000L)
        val batch = OperationalNotificationParser.parse(current.packageName, 7, current.notification)!!
        val adapter = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { true }, { effect -> effect() }, { 8_000L })
        assertEquals(SendResult.Sent, adapter.send(batch.identityHash, "Resposta"))
        assertTrue(RobotDiary(context).report(null).any { it.startsWith("Respostas medidas: 1; média 7 s; maior 7 s") })
        val refused = OperationalAndroidAdapter(context, batch, current.key, { current }, { 7 }, { false }, { effect -> effect() }, { 9_000L })
        assertTrue(refused.send(batch.identityHash, "Resposta") is SendResult.Unavailable)
        assertTrue(RobotDiary(context).report(null).any { it.startsWith("Respostas medidas: 1;") })
    }
}
