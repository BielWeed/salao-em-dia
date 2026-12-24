package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barberflow.app.conversation.BookingChangeKind
import java.time.ZoneId
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SÓ DO ENSAIO (não vai para o ramo do app). Cada método é um caso, rodado com o app instalado limpo e a bandeja vazia.
 * Usa as classes reais de aviso do app; dados inventados. O veredito é tirado do registro do Android, fora daqui.
 */
@RunWith(AndroidJUnit4::class)
class SomAndroid16EnsaioTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private var passo = 0
    private var ultimo = 0L

    private fun marca(texto: String) {
        Log.i("SOMENSAIO", texto)
    }

    /** 70 s desde o aviso anterior; 5 s depois deste, fotografa a bandeja e pede a leitura do dumpsys. */
    private fun posta(nome: String, chave: String, bloco: () -> Boolean) {
        if (ultimo != 0L) {
            val falta = ultimo + 70_000L - System.currentTimeMillis()
            if (falta > 0) Thread.sleep(falta)
        }
        passo++
        marca("POSTA passo=$passo nome=$nome chave=$chave")
        ultimo = System.currentTimeMillis()
        assertTrue("$nome não foi entregue ao Android", bloco())
        Thread.sleep(5_000)
        bandeja()
        marca("LEIA passo=$passo")
        Thread.sleep(5_000)
    }

    private fun bandeja() {
        manager.activeNotifications.sortedBy { it.postTime }.forEach { s ->
            val n = s.notification
            marca(
                "BANDEJA passo=$passo id=${s.id} tag=${s.tag} canal=${n.channelId} grupoDoApp=${n.group} " +
                    "grupoDoSistema=${s.overrideGroupKey} flags=0x${Integer.toHexString(n.flags)} " +
                    "silencioso=${n.flags and 0x20000 != 0} resumo=${n.flags and Notification.FLAG_GROUP_SUMMARY != 0} " +
                    "primeiroPlano=${n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0}",
            )
        }
    }

    private fun prepara() {
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        assertTrue("sem permissão de avisar", RobotAlerts.canPost(context))
        assertTrue("a bandeja não começou vazia", manager.activeNotifications.isEmpty())
        val audio = context.getSystemService(AudioManager::class.java)
        marca(
            "APARELHO sdk=${android.os.Build.VERSION.SDK_INT} modoToque=${audio.ringerMode} " +
                "volumeAviso=${audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION)}",
        )
    }

    private fun fim() {
        manager.notificationChannels.forEach {
            marca("CANAL id=${it.id} importancia=${it.importance} som=${it.sound}")
        }
        marca("FIM passos=$passo")
    }

    private fun horario(letra: String) = posta("horario-$letra", "|7106|novo:ensaio-$letra|") {
        val agora = System.currentTimeMillis()
        BookingAlerts(context).raise(
            BookingNotice(
                BookingChangeKind.BOOKED, "ensaio-$letra", "Cliente Inventado ${letra.uppercase()}", agora + 86_400_000L,
                null, "Corte", "Profissional Inventado", ZoneId.of("America/Sao_Paulo"),
            ),
        )
    }

    private fun cliente(mudo: Boolean = false) {
        val conversa = "wa:" + "a".repeat(64)
        posta(if (mudo) "cliente-mudo" else "cliente", "|7105|$conversa|") {
            BarberRequestAlerts(context).raise(conversa, "Cliente Inventado", silent = mudo)
        }
    }

    private fun roboParou() = posta("robo-parou", "|7101|null|") { RobotAlerts(context).raise(RobotAlertKind.FALHAS) }

    @Test fun caso1() {
        prepara()
        horario("a")
        cliente()
        fim()
    }

    @Test fun caso2() {
        prepara()
        horario("a")
        roboParou()
        fim()
    }

    @Test fun caso3() {
        prepara()
        horario("a")
        horario("b")
        cliente()
        fim()
    }

    @Test fun caso4() {
        prepara()
        horario("a")
        cliente(mudo = true)
        fim()
    }

    /** O aviso fixo do "robô ligado" sobe pelo caminho do app ([KeepAlive.start]); só a licença é fingida. */
    @Test fun caso5() {
        prepara()
        robotLicenseProvider = { true }
        assertTrue("o app não pediu o serviço", KeepAlive.start(context))
        val limite = System.currentTimeMillis() + 20_000
        while (manager.activeNotifications.none { it.id == RoboLigadoService.NOTIFICATION_ID } && System.currentTimeMillis() < limite) {
            Thread.sleep(500)
        }
        assertTrue("o aviso fixo não subiu", manager.activeNotifications.any { it.id == RoboLigadoService.NOTIFICATION_ID })
        ultimo = System.currentTimeMillis()
        Thread.sleep(3_000)
        marca("FIXO no ar")
        bandeja()
        horario("a")
        cliente()
        fim()
    }
}
