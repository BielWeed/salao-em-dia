package com.barberflow.app.ui

import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.podeRemoverDe
import com.barberflow.app.clientesconversas.textoRemocaoRecusada
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.scopedReminderRequestKey
import com.barberflow.app.history.reminderRequestKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * A folha de cadastrar e editar cliente, com o "Remover cliente" no pé (telas 04g, 04h e 04i). Banco de verdade em memória:
 * a remoção e o salvamento são conferidos no que ficou gravado. Agora são 09:10 de 20/12/2026.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteEditarSheetTest : ClientesSheetHarness() {
    private var aberta by mutableStateOf(true)
    private val usouCliente = mutableListOf<String>()

    private val gustavo = cliente("Gustavo Reis", source = "whatsapp")
    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")

    /** [remocao] nulo: calcula dos horários semeados (o que a tela faz). */
    private fun abrir(cliente: ClientEntity?, remocao: PodeRemover? = null, nomeNoWhatsApp: String? = null) {
        aberta = true
        val regra = remocao ?: cliente?.let { podeRemoverDe(it.id, horariosNoBanco, agora) } ?: PodeRemover.Pode
        val todos = clientesNoBanco.toList()
        val dele = conversasDoBanco().filter { it.clientId != null && it.clientId == cliente?.id }
        mostrar {
            if (aberta) {
                ClienteEditarSheet(
                    cliente = cliente,
                    clientes = todos,
                    nomeNoWhatsApp = nomeNoWhatsApp,
                    conversasDoCliente = dele,
                    remocao = regra,
                    zone = zone,
                    db = db,
                    acoes = acoes,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onUsarCliente = { usouCliente += it },
                )
            }
        }
    }

    // ---- 04g: editar e remover quem nunca teve horário -------------------------------------------------------------------

    @Test
    fun `edit of a client that never had an appointment shows remover cliente and the hint`() {
        semear(listOf(gustavo))
        abrir(gustavo, nomeNoWhatsApp = "Gustavo Reis")
        mostra(
            "Editar cliente", "Nome", "Telefone",
            "No WhatsApp aparece como “Gustavo Reis”. Mudar o nome aqui não muda isso: o robô continua reconhecendo.",
            "Salvar cliente", "Remover cliente", "Só dá para remover quem nunca teve horário.", "Cancelar",
        )
        assertEquals("Gustavo Reis", valorDoCampo("Nome"))
        // Telefone vazio: o campo mostra "Sem telefone" (04g); o teste de salvar abaixo prova que o valor guardado continua vazio.
        assertEquals("Sem telefone", textoDesenhadoDoCampo("Telefone"))
    }

    @Test
    fun `remove asks remover gustavo reis and removes only him`() {
        semear(listOf(gustavo, bruno))
        abrir(gustavo)
        clicar("Remover cliente")
        mostra(
            "Remover Gustavo Reis?",
            "Ele sai de Clientes. Se escrever de novo, volta a aparecer em “Pessoas sem cadastro” e o robô pergunta o nome.",
            "Cancelar", "Remover",
        )
        assertNotNull("só perguntar não remove", clienteNoBanco(gustavo.id))

        clicar("Cancelar")
        settle()
        assertNotNull(clienteNoBanco(gustavo.id))
        assertTrue(aberta)

        clicar("Remover cliente")
        clicar("Remover")
        esperar("o cliente saiu do banco") { clienteNoBanco(gustavo.id) == null }
        esperar("a folha fechou") { !aberta }
        assertNotNull("os outros ficam", clienteNoBanco(bruno.id))
        assertEquals(listOf("Cliente removido."), mensagens.toList())
    }

    // ---- 04i: recusas ---------------------------------------------------------------------------------------------------------

    @Test
    fun `edit of client with history shows the refusal band and no remover link`() {
        semear(listOf(bruno), horarios = listOf(horaDe(bruno.id, "10:00", "2026-12-03")))
        abrir(bruno)
        mostra("Editar cliente", "Tem horários ou lembretes no histórico. Não dá para remover.", "Salvar cliente")
        assertEquals("com telefone o campo mostra o número, não o aviso", "(34) 99702-3344", textoDesenhadoDoCampo("Telefone"))
        naoMostra("Remover cliente", "Só dá para remover quem nunca teve horário.")
    }

    @Test
    fun `edit of client with a future appointment says the real day`() {
        semear(listOf(bruno), horarios = listOf(horaDe(bruno.id, "15:00", "2026-12-22")))
        abrir(bruno)
        mostra("Tem horário em 22/12. Não dá para remover.")
        naoMostra("Remover cliente")
    }

    @Test
    fun `a cancelled appointment still blocks removal and says history`() {
        semear(listOf(bruno), horarios = listOf(horaDe(bruno.id, "15:00", "2026-12-22", status = "CANCELLED")))
        abrir(bruno)
        mostra("Tem horários ou lembretes no histórico. Não dá para remover.")
        naoMostra("Remover cliente")
    }

    @Test
    fun `removal refused at the moment of the action keeps the client and shows the reason`() {
        semear(listOf(gustavo))
        abrir(gustavo) // a folha abre dizendo que pode remover...
        mostra("Remover cliente")
        // ...mas um horário entra antes do toque (o robô agendou): quem decide é a transação, não a tela.
        runBlocking { db.dao().insertAppointment(horaDe(gustavo.id, "15:00", "2026-12-22")) }
        clicar("Remover cliente")
        clicar("Remover")
        esperar("a recusa aparece na folha") { texts().contains("Tem horário em 22/12. Não dá para remover.") }
        assertNotNull("o cliente continua cadastrado", clienteNoBanco(gustavo.id))
        assertTrue("a folha continua aberta", aberta)
        naoMostra("Remover cliente")
    }

    @Test
    fun `removal refused when client only appears in a reminder keeps the client and shows the history reason`() {
        val horarioBruno = horaDe(bruno.id, "15:00", "2026-12-22")
        semear(listOf(gustavo, bruno), horarios = listOf(horarioBruno))
        val due = horarioBruno.startsAtEpochMs - 3_600_000L
        runBlocking {
            db.dao().insertReminder(
                ReminderEntity(
                    id = "r-gustavo",
                    appointmentId = horarioBruno.id,
                    dueAtEpochMs = due,
                    status = "DONE",
                    requestKey = scopedReminderRequestKey(reminderRequestKey(horarioBruno.id, due), gustavo.id, horarioBruno.startsAtEpochMs),
                    appointmentStartsAtEpochMs = horarioBruno.startsAtEpochMs,
                ),
            )
        }
        abrir(gustavo)
        clicar("Remover cliente")
        clicar("Remover")
        esperar("a recusa aparece na folha") { texts().contains("Tem horários ou lembretes no histórico. Não dá para remover.") }
        assertNotNull("o cliente continua cadastrado", clienteNoBanco(gustavo.id))
        assertTrue("a folha continua aberta", aberta)
        naoMostra("Remover cliente")
    }

    @Test
    fun `remove of a client with a conversation lets the robot ask the name again`() {
        val conversaGustavo = conversa("g1", "Gustavo", gustavo)
        semear(listOf(gustavo), listOf(conversaGustavo))
        abrir(gustavo)
        clicar("Remover cliente")
        clicar("Remover")
        esperar("o cliente saiu") { clienteNoBanco(gustavo.id) == null }
        // A conversa ficou, sem cliente: a próxima mensagem cai em "não é cliente" e o robô pergunta o nome.
        assertNull(binding(conversaGustavo.conversationId)?.clientId)
        assertEquals("a conversa nunca tem de apontar para um cliente que não existe", 0, conversasDoBanco().count { it.clientId == gustavo.id })
    }

    @Test
    fun `remove of a blocked client says he stays blocked and never promises an answer`() {
        val bloqueada = conversa("g1", "Gustavo", gustavo).copy(blocked = true, paused = true)
        semear(listOf(gustavo), listOf(bloqueada))
        abrir(gustavo)
        clicar("Remover cliente")
        mostra("Ele sai de Clientes, mas continua bloqueado: o robô não responde. Para mudar isso, desbloqueie em Bloqueados.")
        clicar("Remover")
        esperar("o cliente saiu") { clienteNoBanco(gustavo.id) == null }
        assertTrue("remover não desbloqueia", binding(bloqueada.conversationId)!!.blocked)
    }

    @Test
    fun `remove of a client with one blocked and one active conversation tells them apart`() {
        semear(listOf(gustavo), listOf(conversa("g1", "Gustavo", gustavo).copy(blocked = true, paused = true), conversa("g2", "Gustavo Reis", gustavo)))
        abrir(gustavo)
        clicar("Remover cliente")
        mostra("Ele sai de Clientes. A conversa bloqueada continua bloqueada. Na que está ativa, o robô volta a perguntar o nome.")
    }

    // ---- Cadastrar e salvar (o formulário que morava na tela) ----------------------------------------------------------------

    @Test
    fun `new client without a name says informe o nome and does not save`() {
        abrir(null)
        mostra("Novo cliente", "Adicionar cliente")
        clicar("Adicionar cliente")
        mostra("Informe o nome do cliente.")
        assertTrue("nada foi gravado", clientesDoBanco().isEmpty())
        assertTrue(aberta)
    }

    @Test
    fun `new client is saved trimmed and the sheet closes`() {
        abrir(null)
        digitar("Nome", "  Lucas Andrade ")
        digitar("Telefone", "(34) 99450-7781")
        clicar("Adicionar cliente")
        esperar("gravou o cliente") { clientesDoBanco().any { it.name == "Lucas Andrade" } }
        esperar("a folha fechou") { !aberta }
        assertEquals(listOf("Cliente salvo."), mensagens.toList())
    }

    @Test
    fun `edit saves the new name and keeps the client id`() {
        semear(listOf(bruno))
        abrir(bruno)
        digitar("Nome", "Bruno Lima Souza")
        clicar("Salvar cliente")
        esperar("o nome mudou") { clienteNoBanco(bruno.id)?.name == "Bruno Lima Souza" }
        assertEquals("(34) 99702-3344", clienteNoBanco(bruno.id)?.phone)
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `saving a client without phone keeps the phone empty and never saves the sem telefone text`() {
        semear(listOf(gustavo))
        abrir(gustavo)
        digitar("Nome", "Gustavo Reis Neto")
        clicar("Salvar cliente")
        esperar("o nome mudou") { clienteNoBanco(gustavo.id)?.name == "Gustavo Reis Neto" }
        assertEquals("", clienteNoBanco(gustavo.id)?.phone)
    }

    @Test
    fun `phone of another client asks use that client or save anyway`() {
        val maria = cliente("Maria Souza", "(34) 99811-2020")
        semear(listOf(maria, bruno))
        abrir(bruno)
        digitar("Telefone", "(34) 99811-2020")
        clicar("Salvar cliente")
        mostra("Já existe um cliente com esse telefone: Maria Souza.", "Usar esse cliente", "Salvar mesmo assim")
        assertEquals("ainda não gravou", "(34) 99702-3344", clienteNoBanco(bruno.id)?.phone)

        clicar("Usar esse cliente")
        assertEquals(listOf("Maria Souza"), usouCliente)

        clicar("Salvar mesmo assim")
        esperar("gravou mesmo assim") { clienteNoBanco(bruno.id)?.phone == "(34) 99811-2020" }
    }

    // ---- Ocupado ---------------------------------------------------------------------------------------------------------------------

    @Test
    fun `sheet cannot be dismissed while busy and every writing button is off`() {
        semear(listOf(gustavo))
        abrir(gustavo)
        ocupado = true
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(desligado("Salvar cliente"))
        assertTrue(desligado("Remover cliente"))
        assertTrue(desligado("Cancelar"))

        val folha = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull(folha)
        folha!!.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(folha.isShowing)
        roots().last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
        assertTrue(folha.isShowing)
        assertTrue(aberta)

        ocupado = false
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(desligado("Salvar cliente"))
    }

    @Test
    fun `edit of client with a future appointment in another year shows day month and year`() {
        semear(listOf(bruno), horarios = listOf(horaDe(bruno.id, "15:00", "2027-01-05")))
        abrir(bruno)
        mostra("Tem horário em 05/01/2027. Não dá para remover.")
        naoMostra("Remover cliente")
    }

    @Test
    fun `removal refused at action time for another year shows year and respects schedule timezone`() {
        semear(listOf(gustavo))
        abrir(gustavo)
        mostra("Remover cliente")
        runBlocking { db.dao().insertAppointment(horaDe(gustavo.id, "15:00", "2027-01-05")) }
        clicar("Remover cliente")
        clicar("Remover")
        esperar("a recusa com ano aparece na folha") { texts().contains("Tem horário em 05/01/2027. Não dá para remover.") }
        assertNotNull("o cliente continua cadastrado", clienteNoBanco(gustavo.id))
        assertTrue("a folha continua aberta", aberta)

        // Virada do ano: 01:30 UTC de 01/01/2027 ainda é 2026 em São Paulo.
        val edge = Instant.parse("2027-01-01T01:30:00Z").toEpochMilli()
        val jan5Utc = LocalDateTime.of(2027, 1, 5, 15, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals(
            "Tem horário em 05/01/2027. Não dá para remover.",
            textoRemocaoRecusada(PodeRemover.TemFuturo(jan5Utc), zone, edge),
        )
        assertEquals(
            "Tem horário em 05/01. Não dá para remover.",
            textoRemocaoRecusada(PodeRemover.TemFuturo(jan5Utc), ZoneId.of("UTC"), edge),
        )
    }

    @Test
    fun `new client sanitizes line breaks and tabs and keeps blank line breaks invalid`() {
        abrir(null)
        digitar("Nome", "\n\t\r")
        assertEquals(" ", valorDoCampo("Nome"))
        clicar("Adicionar cliente")
        mostra("Informe o nome do cliente.")
        assertTrue("nome só com quebra de linha não pode gravar", clientesDoBanco().isEmpty())

        digitar("Nome", "Maria\nClara\tSilva")
        assertEquals("Maria Clara Silva", valorDoCampo("Nome"))
        clicar("Adicionar cliente")
        esperar("gravou o nome em linha única") { clientesDoBanco().any { it.name == "Maria Clara Silva" } }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `name field caps at 120 chars without splitting surrogate pair emoji`() {
        abrir(null)
        val truncadoAntesDoEmoji = "a".repeat(119) + "😀"
        digitar("Nome", truncadoAntesDoEmoji)
        val esperadoSemSurrogate = "a".repeat(119)
        assertEquals(esperadoSemSurrogate, valorDoCampo("Nome"))
        assertFalse(
            "não pode deixar high surrogate solto no fim",
            valorDoCampo("Nome").last().isHighSurrogate(),
        )

        val comEmojiInteiro = "a".repeat(118) + "😀"
        digitar("Nome", comEmojiInteiro)
        assertEquals(comEmojiInteiro, valorDoCampo("Nome"))

        digitar("Nome", truncadoAntesDoEmoji)
        clicar("Adicionar cliente")
        esperar("gravou com limite sem partir emoji") { clientesDoBanco().any { it.name == esperadoSemSurrogate } }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `editing only phone preserves unconfirmed whatsapp client name with line break`() {
        val provisorio = ClientEntity(
            id = "c-wa-quebra",
            name = "Ana\nWhats",
            phone = "",
            source = "whatsapp",
            nameConfirmed = false,
        )
        semear(listOf(provisorio))
        abrir(provisorio)
        digitar("Telefone", "(34) 99123-4567")
        clicar("Salvar cliente")
        esperar("o telefone mudou") { clienteNoBanco(provisorio.id)?.phone == "(34) 99123-4567" }
        val salvo = clienteNoBanco(provisorio.id)
        assertEquals("Ana\nWhats", salvo?.name)
        assertFalse("editar só o telefone não pode confirmar o nome provisório", salvo!!.nameConfirmed)
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `editing only phone preserves legacy client name longer than 120 chars`() {
        val nomeLongo = "L".repeat(130)
        val legado = ClientEntity(
            id = "c-legado-longo",
            name = nomeLongo,
            phone = "",
            source = "whatsapp",
            nameConfirmed = true,
        )
        semear(listOf(legado))
        abrir(legado)
        digitar("Telefone", "(34) 99888-7766")
        clicar("Salvar cliente")
        esperar("o telefone mudou") { clienteNoBanco(legado.id)?.phone == "(34) 99888-7766" }
        assertEquals(nomeLongo, clienteNoBanco(legado.id)?.name)
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `phone field caps at 64 chars without splitting surrogate pair emoji`() {
        abrir(null)
        digitar("Nome", "Lucas Dias")
        val truncadoAntesDoEmoji = "1".repeat(63) + "😀"
        digitar("Telefone", truncadoAntesDoEmoji)
        assertEquals("1".repeat(63), valorDoCampo("Telefone"))
        assertFalse(
            "não pode deixar high surrogate solto no fim",
            valorDoCampo("Telefone").last().isHighSurrogate(),
        )

        val validoComEspacos = "+55 34 99123-4567" + " ".repeat(60)
        digitar("Telefone", validoComEspacos)
        assertEquals(64, valorDoCampo("Telefone").length)
        clicar("Adicionar cliente")
        esperar("gravou telefone limitado e sem espaços") {
            clientesDoBanco().any { it.name == "Lucas Dias" && it.phone == "+55 34 99123-4567" }
        }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `editing only name preserves legacy client phone longer than 64 chars`() {
        val telefoneLongo = "+55 34 99123-4567" + "-".repeat(53)
        val legado = ClientEntity(
            id = "c-tel-legado-longo",
            name = "Nome Antigo",
            phone = telefoneLongo,
            source = "whatsapp",
            nameConfirmed = true,
        )
        semear(listOf(legado))
        abrir(legado)
        digitar("Nome", "Nome Novo")
        clicar("Salvar cliente")
        esperar("o nome mudou") { clienteNoBanco(legado.id)?.name == "Nome Novo" }
        assertEquals(telefoneLongo, clienteNoBanco(legado.id)?.phone)
        esperar("a folha fechou") { !aberta }
    }
}
