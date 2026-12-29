package com.barberflow.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.historyNowEpochMs
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.BlocoWhatsApp
import com.barberflow.app.clientesconversas.ClienteDetalheModelo
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.ConversaIcone
import com.barberflow.app.clientesconversas.PontoStatus
import com.barberflow.app.clientesconversas.StatusDetalhe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.history.formatHistoryDateTime
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.instalacao.GuiaProgressHeader
import com.barberflow.app.instalacao.InstalacaoActionRow
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.BarbeariaSection
import com.barberflow.app.ui.shell.SubHeader
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val W320 = "w320dp-h640dp-xhdpi"
private const val W360 = "w360dp-h740dp-xhdpi"

/**
 * Trava em gráficos NATIVOS todos os cortes reais achados pela varredura de 63 telas (rodada 51968674096) e o recuo
 * positivo de [AoLadoOuEmbaixo].
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = W320)
class TelasSemCorteTest : ClientesHarness() {
    private val fuso: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val hoje: LocalDate = LocalDate.of(2026, 12, 26)
    private val agoraFixo: Long = ms(hoje, 11, 0)
    private var db: AppDatabase? = null
    private var escopo: CoroutineScope? = null

    private fun ms(dia: LocalDate, hora: Int, minuto: Int = 0): Long =
        dia.atTime(hora, minuto).atZone(fuso).toInstant().toEpochMilli()

    @After
    fun limpa() {
        hojeNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        historyNowEpochMs = System::currentTimeMillis
        escopo?.cancel()
        escopo = null
        db?.close()
        db = null
    }

    private fun abreBanco(): AppDatabase {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val aberto = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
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

    private fun esperar(oQue: String, condicao: () -> Boolean) {
        var tentativas = 0
        while (!condicao() && tentativas++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("tempo esgotado esperando: $oQue; textos: ${texts()}", condicao())
    }

    private fun confereSemCorteNemPartida(texto: String, onde: String) {
        val no = textoSolto(texto)
        val layout = layoutMedido(no)
        val lido = layout.layoutInput.text.text
        assertTrue("$onde: '$lido' sem linhas medidas", layout.lineCount > 0)
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        val larguraCaixa = minOf(layout.size.width, no.size.width)
        assertFalse(
            "$onde: '$lido' com reticências (linhas=${layout.lineCount}, caixa=${layout.size})",
            linhas.any { layout.isLineEllipsized(it) },
        )
        assertFalse(
            "$onde: '$lido' estourou largura (caixa=$larguraCaixa, maior=$maiorLinha)",
            maiorLinha > larguraCaixa + 1f,
        )
        assertTrue(
            "$onde: '$lido' terminou antes do fim (${layout.getLineEnd(layout.lineCount - 1)}/${lido.length})",
            layout.getLineEnd(layout.lineCount - 1) == lido.length,
        )
        for (i in 0 until layout.lineCount - 1) {
            val f = layout.getLineEnd(i)
            if (f in 1 until lido.length) {
                val a = lido[f - 1]
                val b = lido[f]
                assertFalse(
                    "$onde: palavra partida em '$lido' na posição $f ('$a'|'$b')",
                    (a.isLetterOrDigit() && b.isLetterOrDigit()) ||
                        (a.isDigit() && b in ":,.") ||
                        (a in ":,." && b.isDigit()),
                )
            }
        }
    }

    private fun dadosHoje(): AppData {
        val s1 = ServiceEntity("s1", "Escova e hidratação completa", 40, 7_500L, true)
        val s2 = ServiceEntity("s2", "Dia da noiva completo", 90, 125_000L, true)
        val p1 = ProfessionalEntity("p1", "Juliana Oliveira", true)
        val p2 = ProfessionalEntity("p2", "Mariana Ferreira", true)
        val p3 = ProfessionalEntity("p3", "Beatriz Mendes", false)
        val c1 = ClientEntity("c1", "Fernanda Costa", "34999110001")
        val c3 = ClientEntity("c3", "+55 34 99877-1203", "34998771203")
        val vinculos = listOf(
            ProfessionalServiceEntity("p1", "s1"),
            ProfessionalServiceEntity("p1", "s2"),
            ProfessionalServiceEntity("p2", "s1"),
            ProfessionalServiceEntity("p2", "s2"),
        )
        val horas = (1..7).map { WorkingHoursEntity("wh-p1-$it", "p1", it, 540, 1140) } +
            (1..6).map { WorkingHoursEntity("wh-p2-$it", "p2", it, 540, 1080) }
        val agendamentos = listOf(
            AppointmentEntity("a1", "c3", "p1", "s1", ms(hoje, 9, 0), ms(hoje, 9, 40), "CONFIRMED", 7_500L),
            AppointmentEntity("a2", "c1", "p1", "s1", ms(hoje, 14, 0), ms(hoje, 14, 40), "CONFIRMED", 7_500L),
            AppointmentEntity("a3", "c3", "p2", "s2", ms(hoje, 15, 0), ms(hoje, 16, 30), "CONFIRMED", 125_000L),
        )
        return AppData(
            services = listOf(s1, s2),
            professionals = listOf(p1, p2, p3),
            clients = listOf(c1, c3),
            appointments = agendamentos,
            workingHours = horas,
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = fuso,
            professionalServices = vinculos,
        )
    }

    private fun rolarAteTexto(esperado: String) {
        for (passo in 0 until 20) {
            if (allUnmergedNodes().any { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == esperado }) {
                return
            }
            val rolavel = allNodes().filter {
                it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            }.maxByOrNull { it.size.height } ?: break
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            if (eixo.maxValue() - eixo.value() <= 0.5f) break
            rolavel.config[SemanticsActions.ScrollBy].action?.invoke(0f, maxOf(64f * density, rolavel.size.height * 0.6f))
            settle()
        }
    }

    private fun medeHoje(escala: Float, onde: String) {
        hojeNowEpochMs = { agoraFixo }
        val aberto = abreBanco()
        val dados = dadosHoje()
        mostrar(fontScale = escala) {
            HojeScreen(db = aberto, data = dados, host = hostAgora())
        }
        esperar("total do dia na Hoje") { texts().any { it == "R$ 1.400" } }
        confereSemCorteNemPartida("R$ 1.400", onde)
        for (alvo in listOf(
            "Fernanda Costa",
            "Escova e hidratação completa · Juliana Oliveira",
            "+55 34 99877-1203",
            "Dia da noiva completo · Mariana Ferreira",
        )) {
            rolarAteTexto(alvo)
            confereSemCorteNemPartida(alvo, onde)
        }
    }

    @Test fun `ao lado ou embaixo com recuo positivo nao passa da largura do pai`() {
        val principalTexto = "Título comprido que força descida"
        val lateralLongo = "Texto lateral comprido o bastante para descer abaixo do título sem passar da borda"
        mostrar(fontScale = 1f) {
            Box(Modifier.width(200.dp)) {
                AoLadoOuEmbaixo(
                    principal = { Text(principalTexto) },
                    lateral = { Text(lateralLongo) },
                    modifier = Modifier.fillMaxWidth(),
                    recuoEmbaixo = 36.dp,
                )
            }
        }
        val larguraPaiPx = 200f * density
        val noPrincipal = textoSolto(principalTexto)
        val noLateral = textoSolto(lateralLongo)
        assertTrue(
            "lateral deveria ter descido abaixo do principal (lateral.top=${noLateral.boundsInRoot.top}, principal.bottom=${noPrincipal.boundsInRoot.bottom})",
            noLateral.boundsInRoot.top >= noPrincipal.boundsInRoot.bottom - 1f,
        )
        assertTrue(
            "lateral deveria respeitar o recuo de 36dp (left=${noLateral.boundsInRoot.left}, esperado>=${36f * density})",
            noLateral.boundsInRoot.left >= 36f * density - 1f,
        )
        assertTrue(
            "lateral passou da borda do pai (right=${noLateral.boundsInRoot.right}, pai=$larguraPaiPx)",
            noLateral.boundsInRoot.right <= larguraPaiPx + 1f,
        )
    }

    @Test fun `sub header funcionamento em 320dp com letra 2_0x nao parte palavra`() {
        mostrar(fontScale = 2f) {
            SubHeader(title = "Funcionamento", onBack = {})
        }
        confereSemCorteNemPartida("Funcionamento", "SubHeader 320@2x")
    }

    @Test fun `instalacao action row funcionamento em 320dp com letra 2_0x nao parte palavra`() {
        mostrar(fontScale = 2f) {
            Box(Modifier.width(272.dp)) {
                InstalacaoActionRow(
                    icon = Icons.Outlined.Settings,
                    title = "Funcionamento",
                    subtitle = "Diagnóstico do robô",
                    trailingLabel = "Atenção",
                    onClick = {},
                )
            }
        }
        confereSemCorteNemPartida("Funcionamento", "InstalacaoActionRow 320@2x")
        confereSemCorteNemPartida("Atenção", "InstalacaoActionRow 320@2x")
    }

    @Test fun `hoje proximos em 320dp com letra 1_0x nao corta cliente nem servico`() =
        medeHoje(1f, "Hoje 320@1x")

    @Test fun `hoje proximos e total do dia em 320dp com letra 2_0x ficam inteiros`() =
        medeHoje(2f, "Hoje 320@2x")

    @Test fun `cliente linha em 320dp com letra 1_0x nao corta nome ao lado da data`() {
        val linha = ClienteLinhaModelo(
            chave = "c:c1",
            clientId = "c1",
            conversationIds = listOf("wa:fernanda"),
            nome = "Fernanda Costa",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.PediuBarbeiro(null),
            iniciais = "FC",
            segundaLinha = ClientesTextos.PEDIU_BARBEIRO,
            icone = ConversaIcone.MAO,
            terceiraLinha = ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER,
            data = "Hoje, 14:00",
            dataDeHoje = true,
        )
        mostrar(fontScale = 1f) {
            Box(Modifier.width(272.dp)) {
                ClienteLinha(linha = linha, onClick = {})
            }
        }
        confereSemCorteNemPartida("Fernanda Costa", "ClienteLinha 320@1x")
    }

    private fun medeClienteLinha2x(onde: String) {
        val amanda = ClienteLinhaModelo(
            chave = "c:c4",
            clientId = "c4",
            conversationIds = emptyList(),
            nome = "Amanda Santos",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.AindaNaoEscreveu,
            iniciais = "AS",
            segundaLinha = "Cadastrada por você",
            icone = null,
            terceiraLinha = null,
            data = null,
            dataDeHoje = false,
        )
        val patricia = ClienteLinhaModelo(
            chave = "c:c2",
            clientId = "c2",
            conversationIds = listOf("wa:patricia"),
            nome = "Patrícia Almeida",
            naoECliente = false,
            bloqueado = true,
            marcador = false,
            estado = ConversaEstado.Bloqueado,
            iniciais = "PA",
            segundaLinha = "Bloqueada",
            icone = ConversaIcone.PROIBIDO,
            terceiraLinha = null,
            data = null,
            dataDeHoje = false,
        )
        val fernanda = ClienteLinhaModelo(
            chave = "c:c1",
            clientId = "c1",
            conversationIds = listOf("wa:fernanda"),
            nome = "Fernanda Costa",
            naoECliente = false,
            bloqueado = false,
            marcador = false,
            estado = ConversaEstado.PediuBarbeiro(null),
            iniciais = "FC",
            segundaLinha = ClientesTextos.PEDIU_BARBEIRO,
            icone = ConversaIcone.MAO,
            terceiraLinha = ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER,
            data = "10:50",
            dataDeHoje = true,
        )
        val larguraLista = if (onde.contains("320")) 272.dp else 312.dp
        mostrar(fontScale = 2f) {
            Column(Modifier.width(larguraLista)) {
                ClienteLinha(linha = amanda, onClick = {})
                ClienteLinha(linha = patricia, onClick = {})
                ClienteLinha(linha = fernanda, onClick = {})
            }
        }
        confereSemCorteNemPartida("Amanda Santos", onde)
        confereSemCorteNemPartida("Patrícia Almeida", onde)
        confereSemCorteNemPartida(ClientesTextos.PEDIU_BARBEIRO, onde)
        confereSemCorteNemPartida(ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER, onde)
    }

    @Test fun `cliente linha sem data em 320dp com letra 2_0x nao corta nome nem aviso`() =
        medeClienteLinha2x("ClienteLinha 320@2x")

    @Test @Config(sdk = [34], qualifiers = W360)
    fun `cliente linha sem data em 360dp com letra 2_0x nao corta nome`() =
        medeClienteLinha2x("ClienteLinha 360@2x")

    private fun medeClienteDetalhe(nome: String, onde: String) {
        val aberto = abreBanco()
        val acoes = ClientesAcoes(aberto)
        val bindings = ConversationBindings(aberto)
        val detalhe = ClienteDetalheModelo(
            clientId = "c1",
            nome = nome,
            subtitulos = listOf("(34) 99911-0001"),
            podeEditar = true,
            status = StatusDetalhe(
                icone = ConversaIcone.MAO,
                ponto = null,
                titulo = ClientesTextos.STATUS_PEDIU_TITULO,
                texto = "O robô parou e espera você.",
                quandoLigar = null,
            ),
            devolverConversaId = null,
            bloquearConversaIds = emptyList(),
            desbloquearConversaIds = emptyList(),
            desbloquearPedeConfirmacao = false,
            bloquearAntes = null,
            jaTenhoConversaId = null,
            dicaSemConversa = null,
            whatsapp = BlocoWhatsApp.Nenhum,
        )
        mostrar(fontScale = 2f) {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = emptyList(),
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }
        esperar("nome na ficha") { texts().any { it == nome } }
        confereSemCorteNemPartida(nome, onde)
    }

    @Test fun `cliente detalhe em 320dp com letra 2_0x nao parte nome`() =
        medeClienteDetalhe("Patrícia Almeida", "ClienteDetalhe 320@2x")

    @Test @Config(sdk = [34], qualifiers = W360)
    fun `cliente detalhe telefone em 360dp com letra 2_0x nao parte numero`() =
        medeClienteDetalhe("+55 34 99877-1203", "ClienteDetalhe 360@2x")

    private fun medeHorarioDetalhe(onde: String) {
        agendaNowEpochMs = { agoraFixo }
        val aberto = abreBanco()
        val dados = dadosHoje()
        mostrar(fontScale = 2f) {
            RemarcarSheet(
                db = aberto,
                data = dados,
                host = hostAgora(),
                appointmentId = "a2",
                onDismiss = {},
            )
        }
        val esperado = "Escova e hidratação completa · Juliana Oliveira · R$ 75"
        esperar("detalhe do horário") { texts().any { it == esperado } }
        confereSemCorteNemPartida(esperado, onde)
    }

    @Test fun `horario detalhe em 320dp com letra 2_0x nao corta servico nem preco`() =
        medeHorarioDetalhe("RemarcarSheet 320@2x")

    @Test @Config(sdk = [34], qualifiers = W360)
    fun `horario detalhe em 360dp com letra 2_0x nao corta servico nem preco`() =
        medeHorarioDetalhe("RemarcarSheet 360@2x")

    private fun medeHistoricoExpandido(onde: String) {
        historyNowEpochMs = { agoraFixo }
        val aberto = abreBanco()
        val anoAnterior = hoje.year - 1
        val eventoAnoAnterior = ms(LocalDate.of(anoAnterior, 12, 26), 11, 0)
        val rotuloAnoAnterior = formatHistoryDateTime(eventoAnoAnterior, fuso, agoraFixo)
        runBlocking {
            val dao = aberto.dao()
            val dados = dadosHoje()
            dados.services.forEach { dao.saveService(it) }
            dados.professionals.forEach { dao.saveProfessional(it) }
            dados.clients.forEach { dao.saveClient(it) }
            dados.appointments.forEach { dao.insertAppointment(it) }
            dao.insertAuditEvent(AuditEventEntity("ev1", "BOOKED", "a2", agoraFixo - 3_600_000L))
            dao.insertAuditEvent(
                AuditEventEntity("ev2", "CANCELLED", "a2", agoraFixo - 1_800_000L),
            )
            dao.insertAuditEvent(
                AuditEventEntity("ev3", "RESCHEDULED", "a2", agoraFixo - 900_000L),
            )
            dao.insertAuditEvent(AuditEventEntity("ev4", "BOOKED", "a2", eventoAnoAnterior))
        }
        mostrar(fontScale = 2f) {
            Box(Modifier.width(if (onde.contains("320")) 272.dp else 312.dp)) {
                OperationsHistoryPanel(
                    db = aberto,
                    hostBusy = false,
                    hostExecute = { bloco -> checkNotNull(escopo).launch { bloco() } },
                )
            }
        }
        esperar("cartão Histórico") { texts().any { it == "Histórico" } }
        clicar("Histórico")
        esperar("registros expandidos") { texts().any { it == "Horário remarcado" } }
        confereSemCorteNemPartida("Horário marcado", onde)
        confereSemCorteNemPartida("Horário cancelado", onde)
        confereSemCorteNemPartida("Horário remarcado", onde)
        confereSemCorteNemPartida("Fernanda Costa", onde)
        confereSemCorteNemPartida(rotuloAnoAnterior, onde)
    }

    @Test fun `historico expandido em 320dp com letra 2_0x nao corta cliente nem parte titulo`() =
        medeHistoricoExpandido("Historico 320@2x")

    @Test @Config(sdk = [34], qualifiers = W360)
    fun `historico expandido em 360dp com letra 2_0x nao corta cliente nem parte titulo`() =
        medeHistoricoExpandido("Historico 360@2x")

    @Test fun `guia progress header em 320dp com letra 2_0x nao parte prontos`() {
        mostrar(fontScale = 2f) {
            Box(Modifier.width(272.dp)) {
                GuiaProgressHeader(
                    states = listOf(
                        EstadoPasso.FEITO,
                        EstadoPasso.FEITO,
                        EstadoPasso.FEITO,
                        EstadoPasso.ATUAL,
                        EstadoPasso.FUTURO,
                    ),
                    currentStep = 4,
                    label = "3 de 5 prontos",
                )
            }
        }
        confereSemCorteNemPartida("3 de 5 prontos", "GuiaProgressHeader 320@2x")
    }

    @Test fun `profissional detalhe em 320dp com letra 2_0x nao parte agendamentos`() {
        val aberto = abreBanco()
        val dados = dadosHoje()
        mostrar(fontScale = 2f) {
            BarbeariaScreen(
                db = aberto,
                data = dados,
                host = hostAgora(),
                section = BarbeariaSection.EQUIPE,
            )
        }
        esperar("equipe listada") { texts().any { it == "Juliana Oliveira" } }
        clicar("Juliana Oliveira")
        esperar("detalhe de Juliana") { texts().any { it == "Disponível para novos agendamentos." } }
        confereSemCorteNemPartida("Disponível para novos agendamentos.", "ProfissionalAtiva 320@2x")
    }

    @Test fun `profissional pausado em 320dp com letra 2_0x nao parte agendamentos`() {
        val aberto = abreBanco()
        val dados = dadosHoje()
        mostrar(fontScale = 2f) {
            BarbeariaScreen(
                db = aberto,
                data = dados,
                host = hostAgora(),
                section = BarbeariaSection.EQUIPE,
            )
        }
        esperar("equipe listada") { texts().any { it == "Beatriz Mendes" } }
        clicar("Beatriz Mendes")
        esperar("detalhe de Beatriz") {
            texts().any { it == "Pausado para novos agendamentos. Os já marcados continuam valendo." }
        }
        confereSemCorteNemPartida(
            "Pausado para novos agendamentos. Os já marcados continuam valendo.",
            "ProfissionalPausada 320@2x",
        )
    }
}
