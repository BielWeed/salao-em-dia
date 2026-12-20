package com.barberflow.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.instalacao.ERRO_ABRIR_AJUSTE_BATERIA
import com.barberflow.app.instalacao.KEY_PASSO2_FEITO
import com.barberflow.app.instalacao.PREFS_BATERIA
import com.barberflow.app.instalacao.bateriaManufacturerProvider
import com.barberflow.app.instalacao.directBatteryExemptionEnabled
import com.barberflow.app.instalacao.intentsLiberacaoBateria
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BateriaScreenTest : ShellHarness() {

    @Test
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

    @Test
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

    @Test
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
            activity.shows("Saúde do sistema", "Conferir configurações de bateria")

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

            activity.click("Conferir configurações de bateria")
            assertFalse(activity.isFinishing)
            assertEquals(2, tried.size)
            activity.shows("Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia.")
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test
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
}
