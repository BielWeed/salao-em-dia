package com.barberflow.app.ui

import android.os.Looper
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.AVISO_DESFAZER_MS
import com.barberflow.app.clientesconversas.AvisoDesfazer
import com.barberflow.app.clientesconversas.FabOuAvisoDesfazer
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

/**
 * Regressao de AvisoDesfazer enquanto ocupado == true (0.5.100, achado BAIXA #5.2).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesTalkbackDesfazer05100Test : ClientesHarness() {
    private var aviso by mutableStateOf<String?>(null)
    private var avisoId by mutableStateOf(0)
    private var ocupado by mutableStateOf(false)
    private var desfez = 0
    private var sumiu = 0

    private val esperas = mutableListOf<Long>()
    private val portoes = mutableListOf<CompletableDeferred<Unit>>()
    private var canceladas = 0

    private suspend fun relogioDoTeste(ms: Long) {
        esperas += ms
        val portao = CompletableDeferred<Unit>().also { portoes += it }
        try {
            portao.await()
        } catch (e: CancellationException) {
            canceladas++
            throw e
        }
    }

    private fun passaOTempo(quemEsperava: Int) {
        portoes[quemEsperava].complete(Unit)
        settle()
    }

    private fun espaco() = mostrar {
        FabOuAvisoDesfazer(
            aviso = aviso,
            avisoId = avisoId,
            ocupado = ocupado,
            onDesfazer = { desfez++ },
            onSumir = { sumiu++ },
            fab = { Text("Novo cliente") },
            modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
            esperar = ::relogioDoTeste,
        )
    }

    @Test(timeout = 30_000)
    fun `aviso desfazer nao fecha enquanto ocupado e fecha apos voltar ocupado false`() {
        aviso = "Bruno Lima bloqueado."
        ocupado = true
        espaco()

        mostra("Bruno Lima bloqueado.", "Desfazer")
        assertEquals("enquanto ocupado nao inicia contagem de 10 s", 0, esperas.size)
        assertEquals("enquanto ocupado nao fecha o aviso", 0, sumiu)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AVISO_DESFAZER_MS + 2_000L))
        settle()
        assertEquals("avancar > 10 s com ocupado true nao dispara espera", 0, esperas.size)
        assertEquals("avancar > 10 s com ocupado true nao fecha o aviso", 0, sumiu)
        mostra("Bruno Lima bloqueado.", "Desfazer")

        ocupado = false
        settle()
        assertEquals("ao sair de ocupado inicia a espera de 10 s", 1, esperas.size)
        assertTrue("espera >= 10 s: ${esperas[0]}", esperas[0] >= AVISO_DESFAZER_MS)
        assertEquals("antes dos 10 s ainda fica no ar", 0, sumiu)

        passaOTempo(0)
        assertEquals("fecha normalmente apos ocupado false + 10 s", 1, sumiu)
    }

    @Test(timeout = 30_000)
    fun `aviso desfazer cancela contagem se ficar ocupado e reinicia 10s depois`() {
        aviso = "Bruno Lima bloqueado."
        ocupado = false
        espaco()

        assertEquals(1, esperas.size)
        assertEquals(0, sumiu)

        ocupado = true
        settle()
        assertEquals("entrar em ocupado cancela o timer em andamento", 1, canceladas)

        passaOTempo(0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AVISO_DESFAZER_MS + 2_000L))
        settle()
        assertEquals("nao fecha enquanto ocupado permanece true", 0, sumiu)
        mostra("Bruno Lima bloqueado.", "Desfazer")

        ocupado = false
        settle()
        assertEquals("ao voltar ocupado false inicia nova espera de 10 s", 2, esperas.size)
        assertTrue("nova espera >= 10 s: ${esperas[1]}", esperas[1] >= AVISO_DESFAZER_MS)
        assertEquals(0, sumiu)

        passaOTempo(1)
        assertEquals(1, sumiu)
    }

    @Test(timeout = 30_000)
    fun `aviso desfazer direto pausa fechamento enquanto ocupado`() {
        ocupado = true
        mostrar {
            AvisoDesfazer(
                mensagem = "Bruno Lima bloqueado.",
                onDesfazer = { desfez++ },
                onSumir = { sumiu++ },
                modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
                ocupado = ocupado,
                esperar = ::relogioDoTeste,
            )
        }

        mostra("Bruno Lima bloqueado.", "Desfazer")
        assertEquals(0, esperas.size)
        assertEquals(0, sumiu)

        ocupado = false
        settle()
        assertEquals(1, esperas.size)
        assertTrue(esperas[0] >= AVISO_DESFAZER_MS)

        passaOTempo(0)
        assertEquals(1, sumiu)
    }
}
