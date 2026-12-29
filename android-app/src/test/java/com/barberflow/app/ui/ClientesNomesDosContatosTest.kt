package com.barberflow.app.ui

import android.Manifest
import android.os.Looper
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.origemTrazidaDoContato
import com.barberflow.app.data.ClientEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tela Clientes aprende o nome novo de quem foi renomeado nos contatos (T14, ligada na integração): só se a permissão JÁ
 * existe, em segundo plano, no máximo uma vez por volta à tela (girar não conta) e sem nunca pedir permissão.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesNomesDosContatosTest : ClientesTelaHarness() {
    private class AgendaFalsa(@Volatile var leitura: LeituraContatos) : ContatosFonte {
        val leituras = AtomicInteger()

        @Volatile var lidaNaThreadPrincipal = false

        override suspend fun ler(): LeituraContatos {
            leituras.incrementAndGet()
            if (Thread.currentThread() === Looper.getMainLooper().thread) lidaNaThreadPrincipal = true
            return leitura
        }
    }

    private fun celular(nome: String) = ContatoCelular(1L, "k-carlos", nome, listOf(NumeroContato("(34) 99321-4455", null, 2, null)))

    /** O Carlos veio dos contatos (com a chave) e ainda não escreveu: o nome dele no WhatsApp está pendente. */
    private fun semearCarlosDosContatos() {
        val origem = origemTrazidaDoContato(celular("Carlos Mendes"), nomeNoWhatsApp = "Carlos Mendes")
        semear(clientes = listOf(ClientEntity("c-carlos", "Carlos Mendes", "(34) 99321-4455", encodeOrigem(origem), true)))
    }

    private fun agendaComCarlosRenomeado(): AgendaFalsa =
        AgendaFalsa(LeituraContatos.Lidos(listOf(celular("Carlos Mendes Filho")), truncado = false)).also { fonteDeContatos = it }

    private fun origemDoCarlos(): OrigemCliente.Contatos =
        decodeOrigem(runBlocking { db.dao().client("c-carlos") }!!.source) as OrigemCliente.Contatos

    private fun darPermissao() = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_CONTACTS)

    @Test(timeout = 30_000)
    fun `with the permission opening the screen teaches the new name, in the background`() {
        darPermissao()
        val agenda = agendaComCarlosRenomeado()
        semearCarlosDosContatos()

        abrirTela()

        esperar("o nome novo foi aprendido") { origemDoCarlos().nomeNoWhatsApp == "Carlos Mendes Filho" }
        assertEquals("o nome antigo vira apelido", "Carlos Mendes", origemDoCarlos().apelido)
        assertEquals("o nome que a dona vê não muda", "Carlos Mendes", runBlocking { db.dao().client("c-carlos") }!!.name)
        assertEquals(1, agenda.leituras.get())
        assertFalse("a agenda é lida fora da thread principal", agenda.lidaNaThreadPrincipal)
    }

    @Test(timeout = 30_000)
    fun `without the permission the screen neither reads the contacts nor asks for the permission`() {
        val agenda = agendaComCarlosRenomeado()
        semearCarlosDosContatos()

        abrirTela()
        Thread.sleep(300)
        settle()

        assertEquals(0, agenda.leituras.get())
        assertEquals("o nome pendente continua o mesmo", "Carlos Mendes", origemDoCarlos().nomeNoWhatsApp)
        assertNull("nunca pede a permissão sozinha", shadowOf(activity).lastRequestedPermission)
    }

    @Test(timeout = 30_000)
    fun `it runs once per visit to the screen, a rotation does not count and coming back does`() {
        darPermissao()
        val agenda = agendaComCarlosRenomeado()
        semearCarlosDosContatos()
        abrirTela()
        esperar("a primeira leitura") { agenda.leituras.get() == 1 }
        esperar("o nome novo foi aprendido") { origemDoCarlos().nomeNoWhatsApp == "Carlos Mendes Filho" }

        recriar()
        Thread.sleep(300)
        settle()
        assertEquals("girar a tela é a mesma volta: não lê de novo", 1, agenda.leituras.get())

        telaVisivel = false
        settle()
        telaVisivel = true
        settle()
        esperar("voltar à tela lê uma vez mais") { agenda.leituras.get() == 2 }
        Thread.sleep(300)
        settle()
        assertEquals(2, agenda.leituras.get())
    }

    @Test(timeout = 30_000)
    fun `a client that already wrote is never touched by the screen`() {
        darPermissao()
        val agenda = agendaComCarlosRenomeado()
        // Já escreveu: o nome pendente foi limpo (o robô o reconheceu), só sobra a chave.
        val origem = origemTrazidaDoContato(celular("Carlos Mendes"), nomeNoWhatsApp = null)
        semear(clientes = listOf(ClientEntity("c-carlos", "Carlos Mendes", "(34) 99321-4455", encodeOrigem(origem), true)))
        val antes = runBlocking { db.dao().client("c-carlos") }

        abrirTela()
        Thread.sleep(300)
        settle()

        assertEquals(antes, runBlocking { db.dao().client("c-carlos") })
        assertEquals("nada a aprender: nem lê os contatos", 0, agenda.leituras.get())
    }
}
