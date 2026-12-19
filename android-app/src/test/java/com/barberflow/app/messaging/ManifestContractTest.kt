package com.barberflow.app.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * O que o manifesto precisa declarar para o aviso, o vigia e o modo "robô ligado" (spec B e C) e a regra de ouro da
 * spec: NENHUM código além do KeepAlive depende de o serviço existir. Lê os arquivos-fonte; roda em qualquer máquina.
 */
class ManifestContractTest {
    private val moduleDir: File = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val manifest: String = File(moduleDir, "src/main/AndroidManifest.xml").readText()
    private val sources: List<File> = File(moduleDir, "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test fun `manifest requests exactly the permissions the alert, the watchdog and the service need`() {
        for (permission in listOf(
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
        )) {
            assertTrue("falta $permission", manifest.contains("""<uses-permission android:name="$permission"/>"""))
        }
        assertFalse("alarme exato não é necessário (setAndAllowWhileIdle)", manifest.contains("SCHEDULE_EXACT_ALARM"))
        assertFalse(manifest.contains("USE_EXACT_ALARM"))
    }

    @Test fun `manifest declares WAKE_LOCK for replies while the screen is off`() {
        assertTrue(
            "falta android.permission.WAKE_LOCK",
            manifest.contains("""<uses-permission android:name="android.permission.WAKE_LOCK"/>"""),
        )
    }

    @Test fun `RoboLigadoService is a private specialUse foreground service in the same process with the approved subtype`() {
        val service = Regex("""<service android:name="\.messaging\.RoboLigadoService"[^>]*>.*?</service>""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)?.value ?: error("RoboLigadoService não está no manifesto")
        assertTrue(service.contains("""android:exported="false""""))
        assertTrue(service.contains("""android:foregroundServiceType="specialUse""""))
        assertFalse("mesmo processo", service.contains("android:process"))
        assertTrue(
            service.contains(
                """<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Mantém o atendimento automático do WhatsApp Business do salão"/>""",
            ),
        )
    }

    @Test fun `watchdog receiver is private and listens only to boot and package replaced`() {
        val receiver = Regex("""<receiver android:name="\.messaging\.RobotWatchdogReceiver"[^>]*>.*?</receiver>""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)?.value ?: error("RobotWatchdogReceiver não está no manifesto")
        assertTrue(receiver.contains("""android:exported="false""""))
        assertTrue(receiver.contains("android.intent.action.BOOT_COMPLETED"))
        assertTrue(receiver.contains("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse("o alarme é explícito, sem filtro", receiver.contains(RobotWatchdog.ACTION_TICK))
    }

    @Test fun `the build flag exists and defaults to on`() {
        val gradle = File(moduleDir, "build.gradle.kts").readText()
        assertTrue(gradle.contains("""buildConfigField("boolean", "KEEP_ALIVE_FGS", "true")"""))
        assertFalse("sem flavors: um único APK", gradle.contains("productFlavors"))
    }

    @Test fun `only KeepAlive and the service itself know the foreground service exists`() {
        assertTrue(sources.size > 50)
        val allowed = setOf("KeepAlive.kt", "RoboLigadoService.kt")
        val offenders = sources
            .filter { file -> file.name !in allowed }
            .filter { file -> file.readText().let { "RoboLigadoService" in it || "startForegroundService" in it } }
            .map { it.name }
        assertEquals("nenhum outro código pode depender do serviço", emptyList<String>(), offenders)
    }

    @Test fun `the build flag is only read inside KeepAlive`() {
        val flagReaders = sources.filter { "KEEP_ALIVE_FGS" in it.readText() }.map { it.name }
        assertEquals(listOf("KeepAlive.kt"), flagReaders)
    }
}
