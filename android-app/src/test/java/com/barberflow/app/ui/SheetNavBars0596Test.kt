package com.barberflow.app.ui

import android.content.res.Configuration
import android.os.Build
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.view.Window
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/**
 * Regressão das barras do sistema (status e navegação por gestos) nas `ModalBottomSheet`s quando o tema escuro do sistema
 * está ativado (`UI_MODE_NIGHT_YES`). Na material3 1.3.1, `ModalBottomSheetDialogWrapper` passa `!isSystemInDarkTheme()` ao
 * `WindowInsetsControllerCompat`, deixando a pílula/ícones brancos sobre a folha branca. [ForcarBarrasClarasDaFolha] (chamada
 * por [topoLivreDaFolha]) força as duas barras para o modo claro depois da abertura da janela.
 */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-night-xhdpi")
class SheetNavBars0596Test : ClientesSheetHarness() {

    private fun janelaDaFolhaAberta(): Window =
        ShadowDialog.getShownDialogs().last { it.isShowing }.window!!

    private fun conferirTemaEscuroAtivo() {
        assertEquals(
            "teste precisa rodar com tema escuro do sistema ativo (UI_MODE_NIGHT_YES)",
            Configuration.UI_MODE_NIGHT_YES,
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
        )
    }

    private fun conferirBarrasClaras(rotulo: String) {
        conferirTemaEscuroAtivo()
        val janela = janelaDaFolhaAberta()
        val controle = WindowCompat.getInsetsController(janela, janela.decorView)
        assertTrue(
            "[$rotulo] barra de navegação deve manter ícones escuros sobre folha clara mesmo em tema escuro",
            controle.isAppearanceLightNavigationBars,
        )
        assertTrue(
            "[$rotulo] barra de status deve manter ícones escuros sobre folha clara mesmo em tema escuro",
            controle.isAppearanceLightStatusBars,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertFalse(
                "[$rotulo] barra de navegação não deve aplicar contraste escuro forçado sobre folha clara",
                janela.isNavigationBarContrastEnforced,
            )
        }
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

    @Test
    fun `controle negativo - ModalBottomSheet sem topoLivreDaFolha em tema escuro deixa barras escuras`() {
        mostrar {
            ModalBottomSheet(
                onDismissRequest = {},
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text("ControleSemHelper")
                }
            }
        }

        conferirTemaEscuroAtivo()
        val janela = janelaDaFolhaAberta()
        val controle = WindowCompat.getInsetsController(janela, janela.decorView)
        assertFalse(
            "controle negativo: sem topoLivreDaFolha, o material3 deixa isAppearanceLightNavigationBars=false no tema escuro",
            controle.isAppearanceLightNavigationBars,
        )
        assertFalse(
            "controle negativo: sem topoLivreDaFolha, o material3 deixa isAppearanceLightStatusBars=false no tema escuro",
            controle.isAppearanceLightStatusBars,
        )
    }

    @Test
    fun `ModalBottomSheet com topoLivreDaFolha em tema escuro forca barras claras no SDK 34`() {
        mostrar {
            ModalBottomSheet(
                onDismissRequest = {},
                modifier = Modifier.topoLivreDaFolha(),
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text("ComHelper")
                }
            }
        }

        conferirBarrasClaras("ModalBottomSheet SDK 34")
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-night-xhdpi")
    fun `QualNumeroSheet em tema escuro mantem barras claras no SDK 35 e apos rotacao`() {
        mostrar {
            QualNumeroSheet(
                contato = ContatoCelular(
                    contactId = 1L,
                    chave = "k-1",
                    nome = "Maria",
                    numeros = listOf(
                        NumeroContato("(34) 99123-4567", null, Phone.TYPE_MOBILE, null),
                        NumeroContato("(34) 99123-4568", null, Phone.TYPE_WORK_MOBILE, null),
                    ),
                ),
                onUsar = {},
                onCancelar = {},
            )
        }

        conferirBarrasClaras("QualNumeroSheet SDK 35 antes da rotação")
        recriar()
        conferirBarrasClaras("QualNumeroSheet SDK 35 após rotação")
    }

    @Test
    fun `RemarcarSheet em tema escuro mantem barras claras`() {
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

        conferirBarrasClaras("RemarcarSheet")
    }

    @Test
    fun `ClienteDetalheSheet em tema escuro mantem barras claras`() {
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

        conferirBarrasClaras("ClienteDetalheSheet")
    }

    @Test
    fun `ClienteEditarSheet em tema escuro mantem barras claras`() {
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

        conferirBarrasClaras("ClienteEditarSheet")
    }

    @Test
    fun `BarbeariaScreen folhas de servico e profissional em tema escuro mantem barras claras`() {
        val dados = dadosBarbearia()
        mostrar {
            BarbeariaScreen(
                db = db,
                data = dados,
                host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
            )
        }

        clicar("Corte")
        esperar("folha Editar serviço abriu") { ShadowDialog.getShownDialogs().any { it.isShowing } }
        conferirBarrasClaras("BarbeariaScreen editar serviço")

        clicar("Cancelar")
        esperar("folha Editar serviço fechou") { ShadowDialog.getShownDialogs().none { it.isShowing } }

        val adicionarProfissional = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Adicionar profissional" }
        } ?: error("nenhum botão 'Adicionar profissional' encontrado em BarbeariaScreen")
        tocar(adicionarProfissional, "Adicionar profissional")
        esperar("folha Novo profissional abriu") { ShadowDialog.getShownDialogs().any { it.isShowing } }
        conferirBarrasClaras("BarbeariaScreen novo profissional")
    }

    @Test
    fun `contrato - todas as ModalBottomSheet de main usam topoLivreDaFolha com ForcarBarrasClarasDaFolha`() {
        val moduleDir = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val fontes = File(moduleDir, "src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()

        val voltarDaFolha = fontes.first { it.name == "VoltarDaFolha.kt" }.readText()
        assertTrue(
            "topoLivreDaFolha() deve invocar ForcarBarrasClarasDaFolha()",
            voltarDaFolha.contains("ForcarBarrasClarasDaFolha()"),
        )

        val chamadas = mutableListOf<String>()
        val semHelper = mutableListOf<String>()
        for (arquivo in fontes) {
            val texto = arquivo.readText()
            val argsList = extrairArgumentosDeChamadas(texto, "ModalBottomSheet")
            for ((linha, args) in argsList) {
                val local = "${arquivo.name}:$linha"
                chamadas += local
                if (!args.contains("topoLivreDaFolha()")) {
                    semHelper += local
                }
            }
        }

        assertTrue("esperava ao menos 6 chamadas a ModalBottomSheet em src/main; encontrou: $chamadas", chamadas.size >= 6)
        assertTrue("ModalBottomSheet sem topoLivreDaFolha() (ficaria com barra invisível no tema escuro): $semHelper", semHelper.isEmpty())
    }

    private fun extrairArgumentosDeChamadas(codigo: String, nomeFuncao: String): List<Pair<Int, String>> {
        val resultados = mutableListOf<Pair<Int, String>>()
        val n = codigo.length
        var i = 0
        var linha = 1
        while (i < n) {
            val c = codigo[i]
            if (c == '\n') {
                linha++
                i++
                continue
            }
            if (c == '/' && i + 1 < n && codigo[i + 1] == '/') {
                while (i < n && codigo[i] != '\n') i++
                continue
            }
            if (c == '/' && i + 1 < n && codigo[i + 1] == '*') {
                i += 2
                while (i + 1 < n && !(codigo[i] == '*' && codigo[i + 1] == '/')) {
                    if (codigo[i] == '\n') linha++
                    i++
                }
                i += 2
                continue
            }
            if (c == '"') {
                if (i + 2 < n && codigo[i + 1] == '"' && codigo[i + 2] == '"') {
                    i += 3
                    while (i + 2 < n && !(codigo[i] == '"' && codigo[i + 1] == '"' && codigo[i + 2] == '"')) {
                        if (codigo[i] == '\n') linha++
                        i++
                    }
                    i += 3
                } else {
                    i++
                    while (i < n && codigo[i] != '"') {
                        if (codigo[i] == '\\' && i + 1 < n) i += 2 else i++
                    }
                    i++
                }
                continue
            }
            if (codigo.startsWith(nomeFuncao, i)) {
                val antesOk = i == 0 || (!codigo[i - 1].isLetterOrDigit() && codigo[i - 1] != '_')
                var j = i + nomeFuncao.length
                while (j < n && codigo[j].isWhitespace()) j++
                if (antesOk && j < n && codigo[j] == '(') {
                    val inicioArgs = j + 1
                    val linhaInicio = linha
                    var prof = 1
                    var k = inicioArgs
                    while (k < n && prof > 0) {
                        val ch = codigo[k]
                        if (ch == '\n') linha++
                        if (ch == '/' && k + 1 < n && codigo[k + 1] == '/') {
                            while (k < n && codigo[k] != '\n') k++
                            continue
                        }
                        if (ch == '/' && k + 1 < n && codigo[k + 1] == '*') {
                            k += 2
                            while (k + 1 < n && !(codigo[k] == '*' && codigo[k + 1] == '/')) {
                                if (codigo[k] == '\n') linha++
                                k++
                            }
                            k += 2
                            continue
                        }
                        if (ch == '"') {
                            k++
                            while (k < n && codigo[k] != '"') {
                                if (codigo[k] == '\\' && k + 1 < n) k += 2 else k++
                            }
                            k++
                            continue
                        }
                        if (ch == '(') prof++ else if (ch == ')') prof--
                        k++
                    }
                    resultados += linhaInicio to codigo.substring(inicioArgs, (k - 1).coerceAtLeast(inicioArgs))
                    i = k
                    continue
                }
            }
            i++
        }
        return resultados
    }
}
