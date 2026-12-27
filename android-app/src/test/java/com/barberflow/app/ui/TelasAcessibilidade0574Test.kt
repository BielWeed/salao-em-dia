package com.barberflow.app.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.contatos.ContatosResultadoTela
import com.barberflow.app.contatos.ConversaDoNovo
import com.barberflow.app.contatos.LinhaImportacao
import com.barberflow.app.contatos.ReciboImportacao
import com.barberflow.app.contatos.ResultadoDesfazer
import com.barberflow.app.contatos.EfeitoDesfazer
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.mensagens.ExemploConversaDialog
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Cobre os 7 ajustes de layout e acessibilidade do Lote 0.5.74-C:
 * - NovoAgendamentoScreen: rodapé rolável em tela compacta com letra >= 1,5x e sanitização/limite do nome do cliente.
 * - ExemploConversaDialog: painel inferior rolável em paisagem (< 480 dp) e avatar "S" sem semântica isolada.
 * - ContatosResultadoTela: status à direita desce abaixo em fonte grande ou quando partiria palavra.
 * - OperationsHistoryPanel: BookingPickerDialog sem corte seco em 320 dp com letra 2,0x.
 * - TeamSchedulePanel: cabeçalhos semânticos e chips de dia sem leitura duplicada ("Seg").
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TelasAcessibilidade0574Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val monday: LocalDate = LocalDate.of(2031, 2, 3)
    private val fakeNow: Long = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null
    private var escalaAnimacaoAnterior: Float = 1f

    @Before
    fun preparaAmbiente() {
        escalaAnimacaoAnterior = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        escopo?.cancel()
        escopo = null
        agendaNowEpochMs = System::currentTimeMillis
        db?.close()
        db = null
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            escalaAnimacaoAnterior,
        )
    }

    private fun abreBanco(): AppDatabase {
        val aberto = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        aberto.openHelper.writableDatabase
        db = aberto
        escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return aberto
    }

    private fun hostAgora(): ScreenHost = ScreenHost(
        busy = false,
        execute = { bloco -> checkNotNull(escopo).launch { bloco() } },
        navigate = {},
        onOpenAppointment = {},
    )

    private fun dadosNovoAgendamento(
        clients: List<ClientEntity>,
        professionals: List<ProfessionalEntity> = listOf(ProfessionalEntity("p1", "Fábio", active = true)),
        services: List<ServiceEntity> = listOf(ServiceEntity("s1", "Corte", 30, 4_500L)),
        links: List<ProfessionalServiceEntity> = listOf(ProfessionalServiceEntity("p1", "s1")),
        hours: List<WorkingHoursEntity> = listOf(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60)),
    ): AppData = fakeAppData(clients = clients, zone = zone).copy(
        services = services,
        professionals = professionals,
        workingHours = hours,
        professionalServices = links,
        professionalServicesLoaded = true,
    )

    private fun esperar(oQue: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando: $oQue", condicao())
    }

    private fun rolavelVertical(): SemanticsNode =
        allNodes().first {
            it.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                it.config.contains(SemanticsActions.ScrollBy)
        }

    private fun contemTexto(no: SemanticsNode, texto: String): Boolean =
        no.walk().any { filho ->
            filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
        }

    private fun rolarAteFim() {
        val passo = 240f * context.resources.displayMetrics.density
        repeat(60) {
            val eixo = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolarLista(minOf(passo, falta))
        }
        val eixoFinal = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("rolarAteFim não alcançou o fim (falta=${eixoFinal.maxValue() - eixoFinal.value()})", eixoFinal.maxValue() - eixoFinal.value() <= 1f)
    }

    private fun campoPorRotulo(rotulo: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { no ->
            no.config.contains(SemanticsProperties.EditableText) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo }
                }
        } ?: error("nenhum campo '$rotulo'; textos: ${texts()}")

    private fun campoBuscaCliente(): SemanticsNode =
        allNodes().firstOrNull { no ->
            no.config.contains(SemanticsActions.SetText) &&
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca; textos: ${texts()}")

    // ---- Item 1: NovoAgendamentoScreen.scrollFooter ---------------------------------------------------------------

    @Config(sdk = [34], qualifiers = "w320dp-h533dp-xhdpi")
    @Test
    fun `item 1 NovoAgendamento puts Confirmar agendamento inside scroll on 320x533dp at fontScale 2_0x`() {
        val banco = abreBanco()
        val clientes = (1..8).map { ClientEntity("c$it", "Cliente $it", "3499000000$it") }
        val dados = dadosNovoAgendamento(clients = clientes)

        mostrar(fontScale = 2.0f) {
            NovoAgendamentoScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                args = Destination.NovoAgendamento(date = monday.toString()),
                onBack = {},
            )
        }
        esperar("Novo agendamento carregou") { texts().any { it == "Confirmar agendamento" } }

        assertTrue(
            "em 320x533dp com fonte 2,0x o rodapé precisa entrar no scroll",
            contemTexto(rolavelVertical(), "Confirmar agendamento"),
        )
        rolarAteFim()
        val janela = roots().first().boundsInRoot
        val confirmar = clickableWithText("Confirmar agendamento").boundsInRoot
        assertTrue(
            "botão Confirmar agendamento precisa aparecer após rolar (confirmar=$confirmar, janela=$janela)",
            confirmar.height >= 48f * density - 1f && confirmar.bottom <= janela.bottom + 1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `item 1 NovoAgendamento puts Confirmar agendamento inside scroll at height 640dp and fontScale 2_0x`() {
        val banco = abreBanco()
        val clientes = (1..8).map { ClientEntity("c$it", "Cliente $it", "3499000000$it") }
        val dados = dadosNovoAgendamento(clients = clientes)

        mostrar(fontScale = 2.0f) {
            NovoAgendamentoScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                args = Destination.NovoAgendamento(date = monday.toString()),
                onBack = {},
            )
        }
        esperar("Novo agendamento carregou") { texts().any { it == "Confirmar agendamento" } }

        assertTrue(
            "em altura <= 640dp com fonte >= 1,5x o rodapé entra no scroll para não cobrir metade da tela",
            contemTexto(rolavelVertical(), "Confirmar agendamento"),
        )
    }

    // ---- Item 2: NovoAgendamentoScreen.newClientName sanitization & cap ------------------------------------------

    @Test
    fun `item 2 Novo cliente sanitizes line breaks and caps name at 120 chars without splitting emoji`() {
        val banco = abreBanco()
        val dados = dadosNovoAgendamento(clients = listOf(ClientEntity("c1", "Carlos", "34991110001")))

        mostrar {
            NovoAgendamentoScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                args = Destination.NovoAgendamento(date = monday.toString()),
                onBack = {},
            )
        }
        esperar("campo de busca visível") { texts().any { it == "Cadastrar novo cliente" } }

        val busca = campoBuscaCliente()
        check(busca.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("João\nSilva")))
        settle()
        clicar("Cadastrar novo cliente")
        esperar("diálogo Novo cliente abriu") { texts().any { it == "Nome do cliente" } }

        assertEquals("João Silva", campoPorRotulo("Nome do cliente").config[SemanticsProperties.EditableText].text)

        val comQuebras = "Maria\r\nClara\tSilva"
        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(comQuebras)))
        settle()
        assertEquals("Maria Clara Silva", campoPorRotulo("Nome do cliente").config[SemanticsProperties.EditableText].text)

        val longoComEmoji = "A".repeat(119) + "😀" + "B".repeat(5)
        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(longoComEmoji)))
        settle()
        assertEquals(
            "limite de 120 não pode partir par substituto de emoji",
            "A".repeat(119),
            campoPorRotulo("Nome do cliente").config[SemanticsProperties.EditableText].text,
        )

        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Ana\r\nBia\tLima")))
        settle()
        clicar("Salvar cliente")
        esperar("cliente salvo no banco") { runBlocking { banco.dao().clients().first().any { it.name == "Ana Bia Lima" } } }
        val salvo = runBlocking { banco.dao().clients().first().first { it.name == "Ana Bia Lima" } }
        assertFalse(salvo.name.any { it == '\r' || it == '\n' || it == '\t' })
    }

    @Test
    fun `item 2 Novo cliente caps phone at 64 chars from search and input without splitting emoji`() {
        val banco = abreBanco()
        val dados = dadosNovoAgendamento(clients = listOf(ClientEntity("c1", "Carlos", "34991110001")))

        mostrar {
            NovoAgendamentoScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                args = Destination.NovoAgendamento(date = monday.toString()),
                onBack = {},
            )
        }
        esperar("campo de busca visível") { texts().any { it == "Cadastrar novo cliente" } }

        val busca = campoBuscaCliente()
        check(busca.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("1".repeat(70))))
        settle()
        clicar("Cadastrar novo cliente")
        esperar("diálogo Novo cliente abriu") { texts().any { it == "Telefone" } }
        assertEquals("1".repeat(64), campoPorRotulo("Telefone").config[SemanticsProperties.EditableText].text)

        val comEmoji = "1".repeat(63) + "😀" + "2".repeat(5)
        check(campoPorRotulo("Telefone").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(comEmoji)))
        settle()
        val semSurrogate = campoPorRotulo("Telefone").config[SemanticsProperties.EditableText].text
        assertEquals("1".repeat(63), semSurrogate)
        assertFalse("não pode deixar high surrogate solto no fim", semSurrogate.last().isHighSurrogate())

        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Pedro Rocha")))
        check(campoPorRotulo("Telefone").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("+55 34 99123-4567" + " ".repeat(60))))
        settle()
        assertEquals(64, campoPorRotulo("Telefone").config[SemanticsProperties.EditableText].text.length)
        clicar("Salvar cliente")
        esperar("cliente salvo com telefone válido") {
            runBlocking { banco.dao().clients().first().any { it.name == "Pedro Rocha" && it.phone == "+55 34 99123-4567" } }
        }
    }

    @Test
    fun `Novo cliente shows name requirement hint when empty and clears it once filled`() {
        val banco = abreBanco()
        val dados = dadosNovoAgendamento(clients = listOf(ClientEntity("c1", "Carlos", "34991110001")))

        mostrar {
            NovoAgendamentoScreen(
                db = banco,
                data = dados,
                host = hostAgora(),
                args = Destination.NovoAgendamento(date = monday.toString()),
                onBack = {},
            )
        }
        esperar("botão de novo cliente visível") { texts().any { it == "Cadastrar novo cliente" } }

        clicar("Cadastrar novo cliente")
        esperar("diálogo Novo cliente abriu") { texts().any { it == "Nome do cliente" } }

        val hint = "O nome é obrigatório para habilitar Salvar cliente."
        mostra(hint)
        assertFalse("Salvar cliente deve continuar desabilitado sem nome", clickableWithText("Salvar cliente").isEnabled())

        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("   ")))
        settle()
        mostra(hint)
        assertFalse("Salvar cliente deve continuar desabilitado só com espaços", clickableWithText("Salvar cliente").isEnabled())

        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Marina")))
        settle()
        naoMostra(hint)
        assertTrue("Salvar cliente deve habilitar após preencher o nome", clickableWithText("Salvar cliente").isEnabled())

        check(campoPorRotulo("Telefone").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("34991110001")))
        settle()
        clicar("Salvar cliente")
        esperar("aviso de telefone duplicado abriu") { texts().any { it == "Salvar mesmo assim" } }

        val duplicateHint = "O nome é obrigatório para habilitar Salvar mesmo assim."
        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("")))
        settle()
        mostra(duplicateHint)
        naoMostra(hint)
        assertFalse("Salvar mesmo assim deve desabilitar sem nome", clickableWithText("Salvar mesmo assim").isEnabled())

        check(campoPorRotulo("Nome do cliente").config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Marina")))
        settle()
        naoMostra(duplicateHint)
        assertTrue("Salvar mesmo assim deve habilitar após preencher o nome", clickableWithText("Salvar mesmo assim").isEnabled())
    }

    // ---- Itens 3 e 4: ExemploConversaDialog paisagem e avatar decorativo -----------------------------------------

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `items 3 and 4 ExemploConversaDialog scrolls bottom panel in landscape and hides avatar S from TalkBack`() {
        mostrar(fontScale = 2.0f) {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
            )
        }
        esperar("Exemplo de conversa abriu") { texts().any { it == "Exemplo de conversa" } }

        assertTrue(
            "em paisagem (360dp < 480dp) o painel inferior precisa rolar junto com a conversa",
            contemTexto(rolavelVertical(), "Usar este estilo"),
        )
        assertTrue(contemTexto(rolavelVertical(), "Fechar"))
        assertTrue(
            "avatar decorativo 'S' não pode aparecer na árvore semântica mesclada",
            texts().none { it == "S" },
        )
        assertTrue(
            "avatar decorativo 'S' não pode aparecer na árvore semântica sem mesclar",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "S" } ||
                    no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "S" }
            },
        )
        mostra("Seu cliente", "online")
        assertTrue(descriptions().contains("Voltar"))

        if (texts().any { it == "Mostrar tudo" }) {
            clicar("Mostrar tudo")
        }
        rolarAteFim()
        val janela = roots().last().boundsInRoot
        val usar = clickableWithText("Usar este estilo").boundsInRoot
        assertTrue(
            "botão Usar este estilo precisa ficar alcançável após rolar (usar=$usar, janela=$janela)",
            usar.height >= 48f * density - 1f && usar.bottom <= janela.bottom + 1f,
        )
    }

    @Test
    fun `item 3 ExemploConversaDialog keeps bottom panel fixed in portrait 800dp`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
            )
        }
        esperar("Exemplo de conversa abriu") { texts().any { it == "Exemplo de conversa" } }

        assertFalse(
            "em pé (800dp >= 480dp) o painel inferior continua fixo fora do scroll",
            contemTexto(rolavelVertical(), "Usar este estilo"),
        )
        assertTrue(texts().none { it == "S" })
    }

    // ---- Item 5: ContatosResultadoTela.LinhaDoResultado -----------------------------------------------------------

    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    @Test
    fun `item 5 ContatosResultadoTela stacks right status below at fontScale 2_0x without splitting words`() {
        val recibo = ReciboImportacao(
            listOf(
                LinhaImportacao.ClienteNovo("Ana Carolina Mendonça", "c1", ConversaDoNovo.NAO_ESCREVEU),
                LinhaImportacao.ClienteNovo("Bruno Silva", "c2", ConversaDoNovo.LIGADA),
            ),
        )
        mostrar(fontScale = 2.0f) {
            ContatosResultadoTela(
                recibo = recibo,
                previsao = { EfeitoDesfazer(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()) },
                desfazer = { ResultadoDesfazer.Falhou },
                onVerClientes = {},
                onFechar = {},
            )
        }
        mostra("Ana Carolina Mendonça", "Ainda não escreveu", "Bruno Silva", "Conversa ligada")

        confereInteiro(textoSolto("Ana Carolina Mendonça"), "nome Ana Carolina em 320dp 2,0x")
        confereInteiro(textoSolto("Ainda não escreveu"), "status Ainda não escreveu em 320dp 2,0x")
        confereInteiro(textoSolto("Bruno Silva"), "nome Bruno Silva em 320dp 2,0x")
        confereInteiro(textoSolto("Conversa ligada"), "status Conversa ligada em 320dp 2,0x")

        val cartaoAna = nodeWithText("Ana Carolina Mendonça")
        assertEquals(
            listOf("Ana Carolina Mendonça", "Cliente novo", "Ainda não escreveu"),
            cartaoAna.config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        val detalheAna = unmergedTextInside("Cliente novo", cartaoAna.boundsInRoot)
        val statusAna = textoSolto("Ainda não escreveu")
        assertTrue(
            "status deve descer abaixo do detalhe em 320dp 2,0x (detalhe=${detalheAna.boundsInRoot}, status=${statusAna.boundsInRoot})",
            statusAna.boundsInRoot.top >= detalheAna.boundsInRoot.bottom - 1f,
        )

        val cartaoBruno = nodeWithText("Bruno Silva")
        val detalheBruno = unmergedTextInside("Cliente novo", cartaoBruno.boundsInRoot)
        val statusBruno = textoSolto("Conversa ligada")
        assertTrue(
            "status Conversa ligada deve descer abaixo do detalhe em 320dp 2,0x",
            statusBruno.boundsInRoot.top >= detalheBruno.boundsInRoot.bottom - 1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    @Test
    fun `item 5 ContatosResultadoTela stacks status for long unbroken word at 1_0x and stays beside at 360dp 1_0x`() {
        val reciboPalavraLonga = ReciboImportacao(
            listOf(LinhaImportacao.ClienteNovo("Constantinopolitanos", "c1", ConversaDoNovo.NAO_ESCREVEU)),
        )
        mostrar(fontScale = 1.0f) {
            ContatosResultadoTela(
                recibo = reciboPalavraLonga,
                previsao = { EfeitoDesfazer(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()) },
                desfazer = { ResultadoDesfazer.Falhou },
                onVerClientes = {},
                onFechar = {},
            )
        }
        mostra("Constantinopolitanos", "Ainda não escreveu")
        val nomeLongo = textoSolto("Constantinopolitanos")
        val statusLongo = textoSolto("Ainda não escreveu")
        confereInteiro(nomeLongo, "nome comprido sem espaço em 320dp 1,0x")
        confereInteiro(statusLongo, "status abaixo do nome comprido em 320dp 1,0x")
        assertTrue(
            "palavra longa precisa empurrar o status para baixo em vez de partir o nome",
            statusLongo.boundsInRoot.top >= nomeLongo.boundsInRoot.bottom - 1f,
        )
    }

    @Test
    fun `item 5 ContatosResultadoTela keeps right status beside short name at 360dp 1_0x`() {
        val recibo = ReciboImportacao(
            listOf(LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU)),
        )
        mostrar(fontScale = 1.0f) {
            ContatosResultadoTela(
                recibo = recibo,
                previsao = { EfeitoDesfazer(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()) },
                desfazer = { ResultadoDesfazer.Falhou },
                onVerClientes = {},
                onFechar = {},
            )
        }
        mostra("Carlos Mendes", "Ainda não escreveu")
        val nome = textoSolto("Carlos Mendes")
        val status = textoSolto("Ainda não escreveu")
        assertTrue(
            "em 360dp 1,0x o status permanece ao lado direito (nome=${nome.boundsInRoot}, status=${status.boundsInRoot})",
            status.boundsInRoot.left >= nome.boundsInRoot.right - 1f,
        )
    }

    // ---- Item 6: OperationsHistoryPanel.BookingPickerDialog ------------------------------------------------------

    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    @Test
    fun `item 6 BookingPickerDialog wraps client name and keeps date and time untruncated at 320dp 2_0x`() {
        assumeNotNearMidnight(zone)
        val banco = abreBanco()
        val nomeCliente = "Ana Carolina Mendonça"
        val inicio = LocalDateTime.of(LocalDate.now(zone).plusDays(2), LocalTime.of(14, 30))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        runBlocking {
            banco.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            banco.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            banco.dao().saveClient(ClientEntity("c1", nomeCliente, "34992220001"))
            banco.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", inicio, inicio + 1_800_000L, "CONFIRMED"),
            )
        }

        mostrar(fontScale = 2.0f) {
            ScreenColumn {
                OperationsHistoryPanel(db = banco)
            }
        }
        esperar("Histórico carregou") { texts().any { it == "Escolher horário" } }
        var tentativas = 0
        while (tentativas++ < 10) {
            val botao = clickableWithText("Escolher horário")
            if (botao.boundsInRoot.height >= 48f * density - 1f && botao.boundsInRoot.bottom <= roots().first().boundsInRoot.bottom) {
                break
            }
            rolarLista(160f * density)
        }
        clicar("Escolher horário")
        esperar("diálogo Escolher horário abriu") { texts().any { it.contains("às 14:30") } }

        val noCliente = allUnmergedNodes().first { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == nomeCliente
        }
        val layoutCliente = layoutMedido(noCliente)
        assertFalse("nome do cliente não pode transbordar altura", layoutCliente.didOverflowHeight)
        assertTrue(
            "nome do cliente precisa quebrar em mais de 1 linha ou caber inteiro (linhas=${layoutCliente.lineCount})",
            layoutCliente.lineCount >= 2 || !layoutCliente.isLineEllipsized(0),
        )

        val noDataHora = allUnmergedNodes().first { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text?.contains("às 14:30") == true
        }
        confereInteiro(noDataHora, "data e hora no BookingPickerDialog 320dp 2,0x")
    }

    // ---- Item 7: TeamSchedulePanel headings e chip de dia sem "Seg" duplicado ------------------------------------

    @Test
    fun `item 7 TeamSchedulePanel exposes headings and hides abbreviated weekday text from TalkBack`() {
        val banco = abreBanco()
        mostrar {
            ScreenColumn {
                TeamSchedulePanel(
                    db = banco,
                    professionals = listOf(ProfessionalEntity("p1", "Ana")),
                    zone = zone,
                    busy = false,
                    execute = {},
                )
            }
        }
        esperar("TeamSchedulePanel carregou") { texts().any { it == "Jornada semanal" } }

        for (titulo in listOf("Horários de atendimento", "Jornada semanal", "Folgas e bloqueios")) {
            val no = allUnmergedNodes().firstOrNull { candidato ->
                candidato.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == titulo
            } ?: error("nenhum título '$titulo'; textos: ${texts()}")
            assertTrue("'$titulo' precisa ter semântica heading()", no.config.contains(SemanticsProperties.Heading))
        }

        val abreviacoes = setOf("Seg", "Ter", "Qua", "Qui", "Sex", "Sáb", "Dom")
        assertTrue(
            "abreviações não devem vazar na árvore mesclada: ${texts()}",
            texts().none { it in abreviacoes },
        )
        assertTrue(
            "abreviações não devem vazar na árvore sem mesclar",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text in abreviacoes }
            },
        )

        val chipSegunda = allNodes().first { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == "Segunda-feira" || desc.startsWith("Segunda-feira, ") }
                }
        }
        assertEquals(false, chipSegunda.config.getOrNull(SemanticsProperties.Selected))
        check(chipSegunda.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        val chipSegundaMarcado = allNodes().first { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.walk().any { filho ->
                    filho.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == "Segunda-feira" || desc.startsWith("Segunda-feira, ") }
                }
        }
        assertEquals(true, chipSegundaMarcado.config.getOrNull(SemanticsProperties.Selected))
    }
}
