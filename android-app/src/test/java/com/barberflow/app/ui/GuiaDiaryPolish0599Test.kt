package com.barberflow.app.ui

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.instalacao.GuiaAllDoneBannerCard
import com.barberflow.app.instalacao.GuiaStepCard
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotDiary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class GuiaDiaryPolish0599Test : ClientesHarness() {

    @Test
    fun `RobotDiary report pluralizes 0 rodadas, 1 rodada and 2 rodadas`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        try {
            val diary = RobotDiary(context, now = { 1_000_000L })
            assertTrue(diary.report(null).any { it.startsWith("Vigia: 0 rodadas; 0 sem ouvinte") })

            diary.recordTick(lateMs = 0L, bucket = null, batteryFree = null, listenerUp = true)
            assertTrue(diary.report(null).any { it.startsWith("Vigia: 1 rodada; 0 sem ouvinte") })

            diary.recordTick(lateMs = 0L, bucket = null, batteryFree = null, listenerUp = true)
            assertTrue(diary.report(null).any { it.startsWith("Vigia: 2 rodadas; 0 sem ouvinte") })
        } finally {
            context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun `GuiaStepCard and GuiaAllDoneBannerCard titles do not split words at 320dp 2_0x`() {
        mostrar(fontScale = 2.0f) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GuiaAllDoneBannerCard(
                    title = "Pronto! O robô está respondendo seus clientes.",
                )
                GuiaStepCard(
                    number = 2,
                    title = "Liberar as notificações",
                    explanation = "Na lista que vai abrir, ligue o Salão em Dia e toque em Permitir.",
                    state = EstadoPasso.ATUAL,
                    errorMessage = null,
                    actionContent = {},
                )
            }
        }

        confereInteiro(
            textoSolto("Pronto! O robô está respondendo seus clientes."),
            "GuiaAllDoneBannerCard w320dp 2.0x",
        )
        confereInteiro(
            textoSolto("Liberar as notificações"),
            "GuiaStepCard ATUAL w320dp 2.0x",
        )
    }

    @Test
    fun `RoboGuiaScreen external launch buttons ignore rapid double tap within window and allow after cooldown`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousLauncher = settingsActivityLauncher
        val launchedActions = mutableListOf<String>()
        try {
            settings.operationalEnabled = true
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            settingsActivityLauncher = { _, intent ->
                launchedActions += (intent.action ?: intent.dataString ?: "")
            }

            mostrar {
                RoboGuiaScreen(onBack = {})
            }
            mostra("Abrir acesso a notificações", "Abrir informações do app", "Instalar WhatsApp Business")

            clicar("Abrir acesso a notificações")
            assertEquals(listOf(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), launchedActions)
            clicar("Abrir acesso a notificações")
            assertEquals(
                "segundo toque em Abrir acesso a notificações dentro de 800ms deve ser ignorado",
                1,
                launchedActions.size,
            )

            clicar("Abrir informações do app")
            assertEquals(
                listOf(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
                launchedActions,
            )
            clicar("Abrir informações do app")
            assertEquals(
                "segundo toque em Abrir informações do app dentro de 800ms deve ser ignorado",
                2,
                launchedActions.size,
            )

            clicar("Instalar WhatsApp Business")
            assertEquals(
                listOf(
                    Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Intent.ACTION_VIEW,
                ),
                launchedActions,
            )
            clicar("Instalar WhatsApp Business")
            assertEquals(
                "segundo toque em Instalar WhatsApp Business dentro de 800ms deve ser ignorado",
                3,
                launchedActions.size,
            )

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))

            clicar("Abrir acesso a notificações")
            clicar("Abrir informações do app")
            clicar("Instalar WhatsApp Business")
            assertEquals(
                listOf(
                    Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Intent.ACTION_VIEW,
                    Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Intent.ACTION_VIEW,
                ),
                launchedActions,
            )
        } finally {
            settingsActivityLauncher = previousLauncher
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
        }
    }
}
