package com.barberflow.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_MARKET_URI
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PLAY_WEB_URI
import com.barberflow.app.instalacao.abrirLojaWhatsAppBusiness
import com.barberflow.app.instalacao.isWhatsAppBusinessInstalled
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class RoboGuiaScreenTest : ShellHarness() {

    private fun installFakePackage(context: Context, packageName: String) {
        val info = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    @Test
    fun `robot guide shows dedicated number card and install button when WhatsApp Business is missing with market to web fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows(
            "Use um número só do salão",
            "Use um chip só do salão, não o seu número pessoal",
            "Para o WhatsApp confiar no número",
            "Instalar WhatsApp Business",
        )

        activity.click("Instalar WhatsApp Business")
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("Tocar em Instalar WhatsApp Business deve abrir a loja", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(WHATSAPP_BUSINESS_MARKET_URI, started.dataString)

        // Sem app para atender market://, deve cair para o link web da Play Store.
        val triedIntents = mutableListOf<Intent>()
        val noMarketWrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                triedIntents += intent
                if (intent.data?.scheme == "market") {
                    throw ActivityNotFoundException("Sem loja instalada")
                }
            }
        }
        assertTrue(abrirLojaWhatsAppBusiness(noMarketWrapper))
        assertEquals(2, triedIntents.size)
        assertEquals(Intent.ACTION_VIEW, triedIntents[0].action)
        assertEquals(WHATSAPP_BUSINESS_MARKET_URI, triedIntents[0].dataString)
        assertEquals(Intent.ACTION_VIEW, triedIntents[1].action)
        assertEquals(WHATSAPP_BUSINESS_PLAY_WEB_URI, triedIntents[1].dataString)

        // Quando nenhuma activity responde nem a market:// nem a https://, devolve false sem lançar exceção.
        val noHandlerWrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException("Nenhuma activity disponível")
            }
        }
        assertFalse(abrirLojaWhatsAppBusiness(noHandlerWrapper))
    }

    @Test
    fun `robot guide shows dedicated number card and hides install button when WhatsApp Business is installed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
        assertTrue(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows(
            "Use um número só do salão",
            "Use um chip só do salão, não o seu número pessoal",
            "Para o WhatsApp confiar no número",
        )
        activity.doesNotShow("Instalar WhatsApp Business")
    }

    @Test
    fun `regular WhatsApp package does not satisfy WhatsApp Business check and still shows install button`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakePackage(context, "com.whatsapp")
        assertFalse(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Use um número só do salão", "Instalar WhatsApp Business")
    }
}
