package com.barberflow.app.contatos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Os contatos do celular são de terceiros: o app só os LÊ, no aparelho, e nada deles vai para registro, tela de depuração,
 * rede ou volta para a agenda do celular. Estas regras valem para o código-fonte de todo o app, e são verificadas aqui
 * porque a política da Play e a promessa feita à dona ("Nada entra sozinho", "O resto continua só nos contatos do celular")
 * dependem delas. Lê arquivos: roda em qualquer máquina.
 */
class ContatosPrivacidadeTest {
    private val moduleDir: File = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val fontes: List<File> = File(moduleDir, "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun daPasta(pasta: String): List<File> = fontes.filter { it.invariantSeparatorsPath.contains("/com/barberflow/app/$pasta/") }

    @Test fun `contatos sources never log, print, use the network or write contacts`() {
        val dasDuasPastas = daPasta("contatos") + daPasta("clientesconversas")
        assertTrue("nenhuma fonte achada: o teste não estaria vigiando nada", daPasta("contatos").size >= 4 && daPasta("clientesconversas").size >= 10)
        val infracoes = dasDuasPastas.flatMap { arquivo -> infracoesDePrivacidade(arquivo.readText()).map { "${arquivo.name}: $it" } }
        assertEquals("contatos e clientes não podem aparecer em registro, impressão, rede, arquivo, compartilhamento, nem ser escritos", emptyList<String>(), infracoes)
    }

    @Test fun `the scanner really catches each kind of violation and lets the ordinary code through`() {
        val deveFalhar = mapOf(
            "Log.d(\"x\", nome)" to "registro",
            "android.util.Log.e(TAG, \"falhou\")" to "registro",
            "Timber.d(\"x\")" to "registro",
            "println(contato)" to "impressão",
            "System.out.println(x)" to "impressão",
            "e.printStackTrace()" to "impressão",
            "val c = URL(\"http://x\")" to "rede",
            "conexao.openConnection()" to "rede",
            "okhttp3.OkHttpClient()" to "rede",
            "contentResolver.insert(uri, valores)" to "escrita",
            "resolver.update(uri, v, null, null)" to "escrita",
            "resolver.delete(uri, null, null)" to "escrita",
            "resolver.applyBatch(AUTORIDADE, operacoes)" to "escrita",
            "ContentProviderOperation.newInsert(uri)" to "escrita",
            "android.permission.WRITE_CONTACTS" to "escrita",
            "Intent(Intent.ACTION_INSERT, uri)" to "escrita",
            "Intent(Intent.ACTION_INSERT_OR_EDIT)" to "escrita",
            "Intent(Intent.ACTION_EDIT, uri)" to "escrita",
            "val v = ContentValues()" to "escrita",
            "import android.util.Log as Registro" to "registro",
            "lista.forEach(android.util.Log::w)" to "registro",
            "Log .d(\"x\", y)" to "registro",
            "Log\n.d(\"x\", y)" to "registro",
            "lista.forEach(::println)" to "impressão",
            "lista.forEach(::print)" to "impressão",
            "File(pasta, \"contatos.txt\").writeText(nome)" to "arquivo",
            "arquivo.appendText(telefone)" to "arquivo",
            "arquivo.writeBytes(dados)" to "arquivo",
            "FileOutputStream(arquivo)" to "arquivo",
            "context.openFileOutput(\"x\", 0)" to "arquivo",
            "val fluxo = endereco.openStream()" to "rede",
            "Intent(Intent.ACTION_SEND)" to "saída",
            "Intent(Intent.ACTION_SENDTO, uri)" to "saída",
            "Intent.ACTION_SEND_MULTIPLE" to "saída",
            "val r: ContentResolver = x; r.insert(uri, v)" to "escrita",
            "HttpClient.newHttpClient()" to "rede",
        )
        for ((codigo, tipo) in deveFalhar) {
            assertFalse("devia pegar ($tipo): $codigo", infracoesDePrivacidade(codigo).isEmpty())
        }
        val codigoNormal = listOf(
            "Dialog.show()",
            "val catalog = Catalog.load()",
            "// o dono não vê o Log aqui",
            "val blogger = x",
            "texto.print",
            "resolver.query(Phone.CONTENT_URI, PROJECAO, null, null, null)",
            "dao.update(cliente)",
            "val urlDoDesenho = 3",
            "val openStreamCount = 2",
            "val writeTextoCount = 1",
            "val textoLido = arquivo.readText()",
            "Intent(Intent.ACTION_VIEW, uri)",
            "val sendoUsado = true",
            "val registroDeVisitas = 3",
            "Uri.fromParts(\"package\", pacote, null)",
            "Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)",
        )
        for (codigo in codigoNormal) {
            assertEquals("não devia pegar: $codigo", emptyList<String>(), infracoesDePrivacidade(codigo))
        }
    }

    @Test fun `ContactsContract is used only in ContatosLeitor`() {
        val quemUsa = fontes.filter { "ContactsContract" in it.readText() }.map { it.name }.sorted()
        assertEquals(listOf("ContatosLeitor.kt"), quemUsa)
        // Falar com o provedor pelo endereço, sem o nome da classe, seria o mesmo acesso por outra porta.
        val porEndereco = fontes.filter { "com.android.contacts" in it.readText() || "content://contacts" in it.readText() }.map { it.name }
        assertEquals("nenhum arquivo chega aos contatos por endereço", emptyList<String>(), porEndereco)
    }

    @Test fun `no app source mentions WRITE_CONTACTS`() {
        assertTrue(fontes.size > 50)
        assertEquals(emptyList<String>(), fontes.filter { "WRITE_CONTACTS" in it.readText() }.map { it.name })
    }

    @Test fun `the contacts permission is named only in ContatosPermissao`() {
        val quemCita = fontes.filter { "READ_CONTACTS" in it.readText() }.map { it.name }.sorted()
        assertEquals("só ContatosPermissao.kt sabe o nome dela; as telas usam a constante dele", listOf("ContatosPermissao.kt"), quemCita)
    }

    /** Cada coisa que o código dos contatos e dos clientes nunca pode fazer, devolvida como texto para a mensagem do teste. */
    private fun infracoesDePrivacidade(codigo: String): List<String> {
        val regras = listOf(
            "registro" to Regex("""\bLog\s*(?:\.|::)|\bandroid\.util\.Log\b|\bTimber\b|\bLogger\b|\blogcat\b"""),
            "impressão" to Regex("""\bprintln\(|\bprint\(|::\s*print(?:ln)?\b|\bSystem\.(?:out|err)\b|\bprintStackTrace\b"""),
            "rede" to Regex("""\b(?:HttpURLConnection|HttpsURLConnection|URLConnection|java\.net\.URL|openConnection|okhttp3|retrofit2|ktor|HttpClient|InetAddress|ServerSocket|DatagramSocket|WebView)\b|\bURL\(|\bSocket\(|\.\s*openStream\s*\("""),
            "arquivo" to Regex("""\.\s*(?:writeText|appendText|writeBytes|appendBytes)\s*\(|\bFileOutputStream\b|\bFileWriter\b|\bopenFileOutput\b"""),
            "saída" to Regex("""\bACTION_SEND(?:TO|_MULTIPLE)?\b"""),
            "escrita" to Regex(
                """\b\w*[rR]esolver\w*\s*\.\s*(?:insert|update|delete|bulkInsert|applyBatch|call)\s*\(""" +
                    """|\bContentProviderOperation\b|\bContentValues\b|\bWRITE_CONTACTS\b|\bACTION_INSERT(?:_OR_EDIT)?\b|\bACTION_EDIT\b""",
            ),
        )
        val achadas = regras.flatMap { (nome, regra) -> regra.findAll(codigo).map { "$nome: ${it.value}" }.toList() }
        // Arquivo que conversa com um ContentResolver: qualquer .insert/.update/.delete é escrita, não importa o nome da variável.
        val escritaComOutroNome = if ("ContentResolver" in codigo || "contentResolver" in codigo) {
            Regex("""\.\s*(?:insert|update|delete|bulkInsert|applyBatch)\s*\(""").findAll(codigo).map { "escrita: ${it.value}" }.toList()
        } else {
            emptyList()
        }
        return (achadas + escritaComOutroNome).distinct()
    }
}
