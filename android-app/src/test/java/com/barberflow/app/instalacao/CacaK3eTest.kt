package com.barberflow.app.instalacao

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Caca K3e (21/12/2026): a tela "Ligar o robo" nao le `paused` na thread principal.
 *
 * O getter `settings.paused` pode soltar uma pausa por limite vencida (dois `commit()` sincronos, mais a trava das pausas que o vigia
 * segura). Antes a tela o lia na composicao e a cada 1,5 s no polling, sem sair da thread principal.
 */
class CacaK3eTest {
    private val moduleDir: File = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val screen: String =
        File(moduleDir, "src/main/java/com/barberflow/app/instalacao/RoboGuiaScreen.kt").readText().replace("\r\n", "\n")

    @Test fun `caca K3e - the reader runs the read off the calling thread and returns its value`() {
        val caller = Thread.currentThread()
        var readOn: Thread? = null
        val value = runBlocking {
            lerPausadoForaDaThreadPrincipal {
                readOn = Thread.currentThread()
                true
            }
        }
        assertTrue(value)
        assertNotEquals("a leitura nao pode rodar na thread de quem chama (a principal, na tela)", caller, readOn)
        assertEquals("o pool de IO", true, readOn?.name?.contains("DefaultDispatcher"))
        assertFalse(readOn === caller)
    }

    @Test fun `caca K3e - the screen never reads paused on its own thread, neither in the first frame nor in the polling`() {
        assertFalse("o primeiro quadro nao chama o getter de paused", screen.contains("mutableStateOf(settings.paused)"))
        // (`pausado = settings.paused,` como argumento nomeado dentro de `withContext(Dispatchers.IO)` e outra coisa: so a atribuicao solta conta)
        assertFalse(
            "o polling nao chama o getter de paused",
            Regex("""^\s*pausado = settings\.paused\s*$""", RegexOption.MULTILINE).containsMatchIn(screen),
        )
        assertTrue(
            "a atualizacao le paused dentro de withContext(Dispatchers.IO)",
            screen.contains("internal suspend fun lerEstadoRoboGuia(") &&
                screen.substringAfter("internal suspend fun lerEstadoRoboGuia(")
                    .substringBefore("/**")
                    .let { block -> block.contains("withContext(Dispatchers.IO)") && block.contains("val pausadoAgora = settings.paused") },
        )
        assertTrue("atualizarEstados delega para lerEstadoRoboGuia", screen.contains("lerEstadoRoboGuia(context, settings)"))
        assertFalse("a retomada nao atualiza os estados na thread principal", Regex("""ON_RESUME\)\s*\{\s*atualizarEstados\(\)""").containsMatchIn(screen))
    }
}
