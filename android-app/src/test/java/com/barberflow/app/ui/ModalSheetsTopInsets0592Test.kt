package com.barberflow.app.ui

import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.QualNumeroSheet
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Regressão de edge-to-edge (SDK 35/36, material3 1.3.1) nas 6 `ModalBottomSheet`s do app:
 * - Folhas altas não podem deixar o `Surface`, o `DragHandle` nem o cabeçalho invadirem `statusBars` ou `displayCutout`.
 * - Folhas baixas em retrato não ganham vão extra acima do `DragHandle` nem mudam de posição vertical.
 */
@OptIn(ExperimentalMaterial3Api::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
class ModalSheetsTopInsets0592Test : ClientesSheetHarness() {

    private fun janelaDeCima(): SemanticsNode = roots().last()

    private fun folhaSurface(): SemanticsNode =
        janelaDeCima().walk().firstOrNull { it.config.contains(SemanticsProperties.PaneTitle) }
            ?: error("nenhum Surface de ModalBottomSheet com PaneTitle na janela de cima")

    private fun dragHandle(): SemanticsNode =
        janelaDeCima().walk().firstOrNull { it.config.contains(SemanticsActions.Dismiss) }
            ?: error("nenhum DragHandle de ModalBottomSheet na janela de cima")

    private fun tituloNaFolha(texto: String): SemanticsNode =
        janelaDeCima().walk().firstOrNull { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
        } ?: error("nenhum texto '$texto' na janela da folha; textos: ${texts()}")

    private fun aplicarInsetsTopo(statusDp: Int, cutoutDp: Int) {
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val statusPx = (statusDp * density).toInt()
        val cutoutPx = (cutoutDp * density).toInt()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusPx, 0, 0))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(0, cutoutPx, 0, 0))
            .build()
        janela.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    private fun conferirTopoRespeitado(rotulo: String, titulo: String, topoEsperadoDp: Int) {
        val topoEsperadoPx = topoEsperadoDp * density
        val surfaceTop = folhaSurface().boundsInRoot.top
        val handleTop = dragHandle().boundsInRoot.top
        val tituloTop = tituloNaFolha(titulo).boundsInRoot.top
        assertTrue(
            "[$rotulo] Surface da folha invadiu o topo: top=$surfaceTop < $topoEsperadoPx",
            surfaceTop >= topoEsperadoPx - 0.5f,
        )
        assertTrue(
            "[$rotulo] DragHandle invadiu o topo: top=$handleTop < $topoEsperadoPx",
            handleTop >= topoEsperadoPx - 0.5f,
        )
        assertEquals(
            "[$rotulo] DragHandle não pode ganhar vão extra dentro do Surface",
            surfaceTop,
            handleTop,
            1f,
        )
        assertTrue(
            "[$rotulo] cabeçalho '$titulo' invadiu o topo: top=$tituloTop < $topoEsperadoPx",
            tituloTop >= topoEsperadoPx - 0.5f,
        )
    }

    private fun dadosBarbearia(): AppData {
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        val client = ClientEntity("c1", "Maria Silva", "34991234567")
        val startMs = System.currentTimeMillis() + 2 * 86_400_000L
        val appointment = AppointmentEntity("a1", client.id, professional.id, service.id, startMs, startMs + 1_800_000L, "CONFIRMED")
        return AppData(
            services = listOf(service),
            professionals = listOf(professional),
            clients = listOf(client),
            appointments = listOf(appointment),
            workingHours = (1..7).map { WorkingHoursEntity("w$it", professional.id, it, 9 * 60, 18 * 60) },
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
        )
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `folha baixa em retrato com topoLivreDaFolha nao ganha vao extra nem desloca com statusBars e displayCutout`() {
        mostrar {
            ModalBottomSheet(
                onDismissRequest = {},
                modifier = Modifier.topoLivreDaFolha(),
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text("Baixa")
                    Spacer(Modifier.height(120.dp))
                }
            }
        }

        val surfaceAntes = folhaSurface().boundsInRoot.top
        val handleAntes = dragHandle().boundsInRoot.top
        val tituloAntes = tituloNaFolha("Baixa").boundsInRoot.top
        assertTrue("folha baixa não deve encostar no topo antes dos insets: $surfaceAntes", surfaceAntes > 100f * density)

        aplicarInsetsTopo(statusDp = 32, cutoutDp = 40)

        assertEquals("Surface de folha baixa não deve deslocar com topoLivreDaFolha", surfaceAntes, folhaSurface().boundsInRoot.top, 1f)
        assertEquals("DragHandle de folha baixa não deve deslocar com topoLivreDaFolha", handleAntes, dragHandle().boundsInRoot.top, 1f)
        assertEquals("título de folha baixa não deve deslocar com topoLivreDaFolha", tituloAntes, tituloNaFolha("Baixa").boundsInRoot.top, 1f)
        assertEquals(
            "folha baixa não deve abrir vão branco acima do DragHandle",
            folhaSurface().boundsInRoot.top,
            dragHandle().boundsInRoot.top,
            1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `controle negativo - folha baixa com contentWindowInsets Top abre vao acima do DragHandle`() {
        mostrar {
            ModalBottomSheet(
                onDismissRequest = {},
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                contentWindowInsets = {
                    WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)
                        .union(BottomSheetDefaults.windowInsets)
                },
            ) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text("Controle")
                    Spacer(Modifier.height(120.dp))
                }
            }
        }

        aplicarInsetsTopo(statusDp = 32, cutoutDp = 40)

        val vaoPx = dragHandle().boundsInRoot.top - folhaSurface().boundsInRoot.top
        assertEquals("contentWindowInsets com Top deve abrir vão de 40dp acima do DragHandle", 40f * density, vaoPx, 2f)
    }

    @Test
    fun `controle negativo - folha alta sem topoLivreDaFolha invade statusBars e displayCutout`() {
        mostrar {
            ModalBottomSheet(
                onDismissRequest = {},
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text("SemProtecao")
                    Spacer(Modifier.height(600.dp))
                }
            }
        }

        aplicarInsetsTopo(statusDp = 48, cutoutDp = 20)
        assertTrue(
            "sem topoLivreDaFolha, o Surface alto deve invadir statusBars (top=${folhaSurface().boundsInRoot.top})",
            folhaSurface().boundsInRoot.top < 1f,
        )
    }

    @Test
    fun `folha alta com topoLivreDaFolha respeita quando statusBars e maior que displayCutout`() {
        mostrar {
            ModalBottomSheet(
                onDismissRequest = {},
                modifier = Modifier.topoLivreDaFolha(),
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text("ComProtecao")
                    Spacer(Modifier.height(600.dp))
                }
            }
        }

        aplicarInsetsTopo(statusDp = 48, cutoutDp = 20)
        conferirTopoRespeitado("ModalBottomSheet alta", "ComProtecao", topoEsperadoDp = 48)
    }

    @Test
    fun `RemarcarSheet em paisagem respeita statusBars e displayCutout no topo`() {
        val dados = dadosBarbearia()
        val appointmentId = dados.appointments.single().id
        mostrar {
            RemarcarSheet(
                db = db,
                data = dados,
                host = hostAgora(),
                appointmentId = appointmentId,
                onDismiss = {},
                appointmentsLoaded = true,
            )
        }

        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("RemarcarSheet resumo", "Maria Silva", topoEsperadoDp = 44)

        clicar("Remarcar horário")
        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("RemarcarSheet remarcar", "Remarcar", topoEsperadoDp = 44)
    }

    @Test
    fun `ClienteDetalheSheet em paisagem respeita statusBars e displayCutout no topo`() {
        val maria = cliente("Maria Silva", "(34) 99123-4567")
        val conv = conversa("m1", "Maria Silva", maria, paused = false)
        semear(listOf(maria), listOf(conv))
        val detalhe = detalheDe("Maria Silva", roboLigado = true)
        mostrar {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = listOf(maria),
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("ClienteDetalheSheet", "Maria Silva", topoEsperadoDp = 44)
    }

    @Test
    fun `ClienteEditarSheet em paisagem respeita statusBars e displayCutout no topo`() {
        val maria = cliente("Maria Silva", "(34) 99123-4567")
        semear(listOf(maria))
        mostrar {
            ClienteEditarSheet(
                cliente = maria,
                clientes = listOf(maria),
                nomeNoWhatsApp = "Maria Silva",
                conversasDoCliente = emptyList(),
                remocao = PodeRemover.Pode,
                zone = zone,
                db = db,
                acoes = acoes,
                host = hostAgora(),
                onFechar = {},
                onUsarCliente = {},
            )
        }

        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("ClienteEditarSheet", "Editar cliente", topoEsperadoDp = 44)
    }

    @Test
    fun `QualNumeroSheet alta em paisagem respeita statusBars e displayCutout no topo`() {
        mostrar {
            QualNumeroSheet(
                contato = ContatoCelular(
                    contactId = 1L,
                    chave = "k-1",
                    nome = "Maria",
                    numeros = listOf(
                        NumeroContato("(34) 99123-4567", null, Phone.TYPE_MOBILE, null),
                        NumeroContato("(34) 99123-4568", null, Phone.TYPE_WORK_MOBILE, null),
                        NumeroContato("(34) 3232-1100", null, Phone.TYPE_WORK, null),
                        NumeroContato("(34) 3232-1101", null, Phone.TYPE_HOME, null),
                    ),
                ),
                onUsar = {},
                onCancelar = {},
            )
        }

        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("QualNumeroSheet", "Qual número é o do WhatsApp?", topoEsperadoDp = 44)
    }

    @Test
    fun `BarbeariaScreen folhas de servico e profissional em paisagem respeitam statusBars e displayCutout no topo`() {
        val dados = dadosBarbearia()
        mostrar {
            BarbeariaScreen(
                db = db,
                data = dados,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
            )
        }

        clicar("Corte")
        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("BarbeariaScreen editar serviço", "Editar serviço", topoEsperadoDp = 44)

        clicar("Cancelar")
        val adicionarProfissional = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Adicionar profissional" }
        } ?: error("nenhum botão 'Adicionar profissional' encontrado em BarbeariaScreen")
        tocar(adicionarProfissional, "Adicionar profissional")
        aplicarInsetsTopo(statusDp = 32, cutoutDp = 44)
        conferirTopoRespeitado("BarbeariaScreen novo profissional", "Novo profissional", topoEsperadoDp = 44)
    }
}
