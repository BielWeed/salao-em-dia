package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosEscolhas
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity

/** O elenco inventado e os gestos da lista "Contatos do celular", para as classes de teste dela. Nenhum contato é de gente de verdade. */
internal abstract class ContatosListaHarness : ClientesHarness() {
    protected fun num(texto: String, tipo: Int = 2, rotulo: String? = null) = NumeroContato(texto, null, tipo, rotulo)

    protected fun contato(chave: String, nome: String, vararg numeros: NumeroContato) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.toList())

    protected fun cliente(id: String, nome: String, telefone: String, source: String? = null) = ClientEntity(id, nome, telefone, source, true)

    protected fun conversa(id: String, rotulo: String, clientId: String? = null, visto: Long = 1_000, bloqueada: Boolean = false) =
        MessagingBindingEntity(conversationId = id, displayLabel = rotulo, clientId = clientId, paused = false, lastSeenAt = visto, blocked = bloqueada)

    protected fun lidos(contatos: List<ContatoCelular>, truncado: Boolean = false) = LeituraContatos.Lidos(contatos, truncado)

    // O elenco da tela 09 (os dois Rafael são o da 09f; o Paulo tem os dois números da 09g).
    protected val andre = contato("k-andre", "André Souza", num("(34) 99811-2020"))
    protected val carlos = contato("k-carlos", "Carlos Mendes", num("(34) 99321-4455"))
    protected val gelo = contato("k-gelo", "Distribuidora Gelo", num("(34) 3232-1100", tipo = 3))
    protected val gustavo = contato("k-gustavo", "Gustavo Reis", num("(34) 99402-1177"))
    protected val paulo = contato("k-paulo", "Paulo Freitas", num("(34) 99876-1122", tipo = 2), num("(34) 3214-5566", tipo = 3))
    protected val rafael1 = contato("k-rafael1", "Rafael", num("(34) 99771-0045"))
    protected val rafael2 = contato("k-rafael2", "Rafael", num("(34) 99602-3318"))
    protected val elenco = listOf(andre, carlos, gelo, gustavo, paulo, rafael1, rafael2)

    protected val clientes = listOf(
        cliente("c-andre", "André Souza", "(34) 99811-2020"),
        cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp"),
    )
    protected val conversas = listOf(
        conversa("wa:andre", "André Souza", "c-andre"),
        conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"),
        conversa("wa:rafael", "Rafael"),
    )

    protected val salvos = mutableListOf<ContatosEscolhas>()
    protected var fechou = 0
    protected var tentouDeNovo = 0

    protected fun abrir(
        leitura: LeituraContatos? = lidos(elenco),
        clientes: List<ClientEntity> = this.clientes,
        conversas: List<MessagingBindingEntity> = this.conversas,
        escala: Float? = null,
        salvando: Boolean = false,
        bancoCarregado: Boolean = true,
    ) {
        mostrar(fontScale = escala) {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = leitura,
                clientes = clientes,
                conversas = conversas,
                onSalvar = { salvos += it },
                onFechar = { fechou++ },
                onTentarDeNovo = { tentouDeNovo++ },
                salvando = salvando,
                bancoCarregado = bancoCarregado,
            )
        }
    }

    // ---- como achar as coisas -----------------------------------------------------------------------------------------

    /** O seletor de uma linha: "Cliente, Carlos Mendes" (com o número quando o nome se repete). */
    protected fun seletor(rotulo: String, nome: String, numero: String? = null): SemanticsNode {
        val descricao = if (numero == null) "$rotulo, $nome" else "$rotulo, $nome, $numero"
        return allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d == descricao } }
            ?: error("nenhum seletor '$descricao'; tem: ${descriptions()}")
    }

    protected fun marcar(rotulo: String, nome: String, numero: String? = null) = tocar(seletor(rotulo, nome, numero), "$rotulo $nome")

    protected fun SemanticsNode.marcado(): Boolean = config.getOrNull(SemanticsProperties.Selected) == true

    protected fun escrever(busca: String) {
        val campo = allNodes().first {
            it.config.contains(SemanticsActions.SetText) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Buscar nos contatos")
        }
        check(campo.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(busca))) { "o campo de busca recusou o texto" }
        settle()
    }

    protected fun salvar() = clicar("Salvar escolhas")

    protected fun salvarLigado(): Boolean = clickableWithText("Salvar escolhas").isEnabled()

    protected fun SemanticsNode.toqueNativo(): Boolean = config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ?: false

    /** 13 contatos que já escreveram, mais o André (já é cliente e também já escreveu): são os 14 do desenho. */
    protected fun quatorzeQueConversaram(): Triple<List<ContatoCelular>, List<MessagingBindingEntity>, List<ClientEntity>> {
        val nomes = (1..13).map { "Zap Teste ${it.toString().padStart(2, '0')}" }
        val zaps = nomes.mapIndexed { i, nome -> contato("k-zap$i", nome, num("(34) 98800-10${i + 10}")) }
        val bindings = nomes.mapIndexed { i, nome -> conversa("wa:zap$i", nome) } + conversa("wa:andre", "André Souza", "c-andre")
        return Triple(listOf(andre, carlos, gelo) + zaps, bindings, listOf(cliente("c-andre", "André Souza", "(34) 99811-2020")))
    }
}
