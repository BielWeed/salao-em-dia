package com.barberflow.app.instalacao

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Caca K4i (21/12/2026): a tela "Ligar o robo" tambem nao le SharedPreferences na thread principal, alem de `paused` (K3e).
 *
 * Antes, a cada 1,5 s do polling e a cada retomada ela lia `operationalEnabled` na thread principal, e a cada recomposicao chamava
 * `currentAlertsAction`, que le `RobotWatchState.permissionRequests` (cria o `RobotWatchState` e le o `SharedPreferences` toda vez).
 *
 * Decisao registrada: o PRIMEIRO quadro continua lendo `operationalEnabled` e o pedido de permissao uma vez, como estao gravados (sem
 * trava, sem gravar nada; e o mesmo padrao de `pausedAsStored` do K3e). Trocar por um valor padrao faria a tela piscar o passo 1 para
 * quem ja aceitou o termo. O que sai da thread principal e o que se repete: o polling, a retomada e a recomposicao.
 */
class CacaK4iTest {
    private val moduleDir: File = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val screen: String =
        File(moduleDir, "src/main/java/com/barberflow/app/instalacao/RoboGuiaScreen.kt").readText().replace("\r\n", "\n")

    @Test fun `caca K4i - the generic reader runs the read off the calling thread and returns its value`() {
        val caller = Thread.currentThread()
        var readOn: Thread? = null
        val value = runBlocking {
            lerForaDaThreadPrincipal {
                readOn = Thread.currentThread()
                42
            }
        }
        assertEquals(42, value)
        assertNotEquals("a leitura nao pode rodar na thread de quem chama (a principal, na tela)", caller, readOn)
        assertEquals("o pool de IO", true, readOn?.name?.contains("DefaultDispatcher"))
        assertFalse(readOn === caller)
    }

    private val lines: List<String> = screen.lines()

    private fun readsOutsideTheMainThread(token: String): List<String> = lines.withIndex().filter { (_, line) ->
        line.contains(token) && !line.trimStart().startsWith("import ") && !line.trimStart().startsWith("//") && !line.trimStart().startsWith("*")
    }.filter { (index, line) ->
        val inIo = (maxOf(0, index - 8)..index).any { lines[it].contains("withContext(Dispatchers.IO)") }
        !(line.contains("remember(context)") || line.contains("lerForaDaThreadPrincipal") || inIo)
    }.map { it.value.trim() }

    @Test fun `caca K4i - every read of operationalEnabled and of the alerts action is the first frame, the IO reader or an IO block`() {
        assertEquals("leituras de operationalEnabled na thread principal", emptyList<String>(), readsOutsideTheMainThread("settings.operationalEnabled"))
        assertEquals("leituras do pedido de permissao na thread principal", emptyList<String>(), readsOutsideTheMainThread("currentAlertsAction("))
        assertEquals("ninguem le o RobotWatchState direto na tela", 0, Regex("""RobotWatchState\(""").findAll(screen).count())
    }

    @Test fun `caca K4i - the polling and the resume still refresh the states through the IO reader`() {
        assertTrue(
            "as leituras repetidas passam pelo leitor fora da thread principal",
            screen.contains("lerForaDaThreadPrincipal { settings.operationalEnabled to currentAlertsAction(context, avisosAgora) }"),
        )
        // O primeiro quadro: so a leitura pontual, uma vez, dentro de `remember` (nao a cada recomposicao).
        assertTrue(screen.contains("var acaoAvisos by remember(context) { mutableStateOf(currentAlertsAction(context, avisosLigados)) }"))
        assertTrue("a retomada atualiza os estados", screen.contains("scope.launch { atualizarEstados() }"))
        val polling = screen.substringAfter("repeatOnLifecycle(Lifecycle.State.RESUMED)").substringBefore("delay(POLL_INTERVAL_MS)")
        assertTrue("o polling atualiza os estados", polling.contains("atualizarEstados()"))
    }
}
