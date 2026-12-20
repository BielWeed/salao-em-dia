package com.barberflow.app.instalacao

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BateriaAtalhosTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `samsung shortcut uses the official device care list and opens it without asking the package manager`() {
        val launched = mutableListOf<Intent>()
        // Nada registrado no PackageManager (como no aparelho real, onde a tela da Samsung é invisível sem <queries>).
        val tela = abrirAjustePasso2(context, Marca.SAMSUNG) { _, intent -> launched += intent }

        assertEquals(TelaAjustePasso2.SAMSUNG_NUNCA_SUSPENDER, tela)
        assertEquals(1, launched.size)
        assertEquals("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY", launched[0].action)
        assertEquals("com.samsung.android.lool", launched[0].`package`)
        assertEquals(2, launched[0].getIntExtra("activity_type", -1))
    }

    @Test
    fun `samsung shortcut missing on the phone falls back to app details`() {
        val launched = mutableListOf<Intent>()
        val tela = abrirAjustePasso2(context, Marca.SAMSUNG) { _, intent ->
            launched += intent
            if (intent.`package` == "com.samsung.android.lool") throw ActivityNotFoundException("sem Device Care")
        }

        assertEquals(TelaAjustePasso2.INFORMACOES_APP, tela)
        assertEquals(2, launched.size)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launched[1].action)
        assertEquals("package:${context.packageName}", launched[1].dataString)
    }

    @Test
    fun `xiaomi autostart still opens directly without asking the package manager`() {
        val launched = mutableListOf<Intent>()
        val tela = abrirAjustePasso2(context, Marca.XIAOMI) { _, intent -> launched += intent }

        assertEquals(TelaAjustePasso2.AUTOSTART, tela)
        assertEquals("com.miui.securitycenter", launched.single().component?.packageName)
        assertEquals("com.miui.permcenter.autostart.AutoStartManagementActivity", launched.single().component?.className)
    }

    @Test
    fun `other brands go straight to app details`() {
        val launched = mutableListOf<Intent>()
        val tela = abrirAjustePasso2(context, Marca.OUTRA) { _, intent -> launched += intent }

        assertEquals(TelaAjustePasso2.INFORMACOES_APP, tela)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launched.single().action)
    }
}
