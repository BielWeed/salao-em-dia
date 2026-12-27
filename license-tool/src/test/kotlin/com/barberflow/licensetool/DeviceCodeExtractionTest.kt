package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Garante que o gerador de ativação ([Main.kt]) aceita o código do aparelho colado direto do
 * WhatsApp (incluindo o texto de "Enviar pelo WhatsApp", negrito/itálico/tachado e quebras de
 * linha), mantendo [DeviceCode.parse] estrito e rejeitando lixo ou múltiplos códigos.
 */
class DeviceCodeExtractionTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    // UUIDs fixos de teste — nunca colocar um código real de aparelho aqui.
    private val firstDeviceId: UUID = UUID.fromString("11111111-2222-4333-8444-555555555555")
    private val secondDeviceId: UUID = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
    private val firstCode: String = DeviceCode.format(firstDeviceId)
    private val secondCode: String = DeviceCode.format(secondDeviceId)

    @Test
    fun `extracts code from exact WhatsApp share text while keeping DeviceCode parse strict`() {
        val shareText = "Código do meu aparelho (Salão em Dia): $firstCode"

        assertNull("DeviceCode.parse deve continuar estrito", DeviceCode.parse(shareText))
        assertEquals(firstDeviceId, parseDeviceCodeInput(shareText))
    }

    @Test
    fun `accepts WhatsApp formatting markers and line breaks around or inside the code`() {
        val withBold = "*$firstCode*"
        val withItalic = "_${firstCode.lowercase()}_"
        val withStrikethrough = "~$firstCode~"
        val shareWithBoldAndPunctuation = "Código do meu aparelho (Salão em Dia): *$firstCode*."
        val shareWithLineBreakBefore = "Código do meu aparelho (Salão em Dia):\n$firstCode"
        val brokenAfterDash = "${firstCode.substring(0, 15)}\n${firstCode.substring(15)}"
        val brokenReplacingDash = "${firstCode.substring(0, 14)}\n${firstCode.substring(15)}"
        val spacesAndLineBreak = firstCode.replace('-', ' ').replaceRange(14, 15, "\n")
        val forwardedBubble = "[10:32, 18/12/2026] Barbeiro: Código do meu aparelho (Salão em Dia): $firstCode"
        val repeatedSameCode = "Código: $firstCode (confirmando: ${firstCode.lowercase()})"

        assertEquals(firstDeviceId, parseDeviceCodeInput(firstCode))
        assertEquals(firstDeviceId, parseDeviceCodeInput(withBold))
        assertEquals(firstDeviceId, parseDeviceCodeInput(withItalic))
        assertEquals(firstDeviceId, parseDeviceCodeInput(withStrikethrough))
        assertEquals(firstDeviceId, parseDeviceCodeInput(shareWithBoldAndPunctuation))
        assertEquals(firstDeviceId, parseDeviceCodeInput(shareWithLineBreakBefore))
        assertEquals(firstDeviceId, parseDeviceCodeInput(brokenAfterDash))
        assertEquals(firstDeviceId, parseDeviceCodeInput(brokenReplacingDash))
        assertEquals(firstDeviceId, parseDeviceCodeInput(spacesAndLineBreak))
        assertEquals(firstDeviceId, parseDeviceCodeInput(forwardedBubble))
        assertEquals(firstDeviceId, parseDeviceCodeInput(repeatedSameCode))
        // Palavra de 4 letras antes do código separado por espaço: a janela deslocada não pode vencer a certa.
        val spaced = firstCode.replace("-", " ")
        assertEquals(firstDeviceId, parseDeviceCodeInput("aqui $spaced"))
        assertEquals(firstDeviceId, parseDeviceCodeInput("$spaced fim"))
        assertEquals(firstDeviceId, parseDeviceCodeInput("meu codigo novo aqui $spaced pode ser"))

        // Invisíveis (CharCategory.FORMAT) e traços tipográficos vindos do WhatsApp / celular.
        val withBidiMarks = "\u200E$firstCode\u200F"
        val withBidiInside = firstCode.replaceFirst("-", "-\u200E").replace("-", "\u200F-")
        val withFormatChars = "\uFEFF\u2060${firstCode.replace("-", "\u00AD-")}\u200B"
        val withAlternateDashes = firstCode
            .replaceFirst('-', '\u2013')
            .replaceFirst('-', '\u2014')
            .replaceFirst('-', '\u2212')
            .replaceFirst('-', '\uFF0D')
        assertEquals(firstDeviceId, parseDeviceCodeInput(withBidiMarks))
        assertEquals(firstDeviceId, parseDeviceCodeInput("Código:\u200E $withBidiInside\u200F"))
        assertEquals(firstDeviceId, parseDeviceCodeInput(withFormatChars))
        assertEquals(firstDeviceId, parseDeviceCodeInput(withAlternateDashes))
        assertEquals(firstDeviceId, parseDeviceCodeInput(firstCode.replace("-", "\u200B")))
        assertEquals(firstDeviceId, parseDeviceCodeInput(firstCode.replace("-", "\uFEFF")))
        assertEquals(firstDeviceId, parseDeviceCodeInput("Código do meu aparelho (Salão em Dia): ${firstCode.replace("-", "\u2007")}"))
        assertEquals(firstDeviceId, parseDeviceCodeInput("Código do meu aparelho (Salão em Dia): ${firstCode.replace("-", "\u202F")}"))
        assertNull(parseDeviceCodeInput("X\u200E$firstCode"))
        assertNull(parseDeviceCodeInput("\u200E$firstCode\u200F\n\u200E$secondCode\u200F"))
    }

    @Test
    fun `rejects garbage, typos, glued characters, extra groups, and two different codes`() {
        val wrongChar = if (firstCode[0] == 'A') 'B' else 'A'
        val typoCode = wrongChar + firstCode.substring(1)

        assertNull(parseDeviceCodeInput(""))
        assertNull(parseDeviceCodeInput("   \n\t  "))
        assertNull(parseDeviceCodeInput("Olá, quero ativar o Salão em Dia no meu celular"))
        assertNull(parseDeviceCodeInput("Código do meu aparelho (Salão em Dia): $typoCode"))
        assertNull(parseDeviceCodeInput("X$firstCode"))
        assertNull(parseDeviceCodeInput("${firstCode}Y"))
        assertNull(parseDeviceCodeInput("$firstCode-AAAA"))
        assertNull(parseDeviceCodeInput("$firstCode\n$secondCode"))
        assertNull(parseDeviceCodeInput("Código 1: $firstCode / Código 2: $secondCode"))
        assertNull(parseDeviceCodeInput("$firstCode e AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG"))
        assertNull(parseDeviceCodeInput("a".repeat(5_000) + firstCode))
    }

    @Test
    fun `accepts Unicode spaces and common 4-letter prose without blocking valid code`() {
        val unicodeSpaces = listOf('\u2009', '\u2003', '\u3000', '\u205F')
        for (space in unicodeSpaces) {
            val label = "space U+%04X".format(space.code)
            val embedded = "Código do meu aparelho (Salão em Dia): ${firstCode.replace('-', space)}"
            assertEquals(label, firstDeviceId, parseDeviceCodeInput(embedded))
        }
        assertEquals(
            firstDeviceId,
            parseDeviceCodeInput("Código do meu aparelho (Salão em Dia): ${firstCode.replace("-", "\u2009-\u2003")}"),
        )
        assertNull(parseDeviceCodeInput("$firstCode\u2028$secondCode"))
        assertNull(parseDeviceCodeInput("$firstCode\u2029$secondCode"))

        val goldenId = UUID.fromString("438b45d7-3454-88a4-a4fd-c8872a3939ef")
        val goldenCode = "8E5M-BNSM-AJ4A-997X-S23J-ME9S-XWME"
        assertEquals(goldenId, parseDeviceCodeInput("Esse aqui sera para voce usar hoje $goldenCode"))
        assertEquals(
            goldenId,
            parseDeviceCodeInput("Esse aqui sera para voce usar hoje ${goldenCode.replace('-', ' ')}"),
        )
        assertNull(parseDeviceCodeInput("$firstCode 1234 5678 9012 3456 7890 1234 5678"))
    }

    @Test
    fun `scans past 256 four-letter windows within input limit`() {
        val filler = "aaaa ".repeat(265)
        assertTrue(("$firstCode $filler$secondCode").length <= 4_096)
        assertNull(parseDeviceCodeInput("$firstCode $filler$secondCode"))
        assertEquals(firstDeviceId, parseDeviceCodeInput("$filler$firstCode"))
        assertEquals(firstDeviceId, parseDeviceCodeInput("$firstCode $filler"))
        assertNull(parseDeviceCodeInput("$firstCode ${filler}AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG"))
    }

    @Test
    fun `cli gerar accepts WhatsApp bubble text and rejects garbage or multiple codes`() {
        val vaultDir = File(tempFolder.root, "cofre-m1")
        KeyVault(vaultDir).create("bf-teste-m1")

        // 1) Mensagem exata do botão "Enviar pelo WhatsApp" em argumento único.
        val shareResult = runTool(
            "gerar",
            "Código do meu aparelho (Salão em Dia): $firstCode",
            "--pasta",
            vaultDir.absolutePath,
        )
        assertEquals("stderr: ${shareResult.err}", 0, shareResult.exitCode)
        assertTrue("stdout deve ser o token JWT limpo", shareResult.out.trim().startsWith("eyJhbGciOiJFUzI1NiIs"))
        assertEquals("", shareResult.err.trim())
        val registerText = File(vaultDir, KeyVault.REGISTER_FILE).readText(StandardCharsets.UTF_8)
        assertTrue("registro.csv deve gravar o código formatado", registerText.contains(firstCode))

        // 2) Texto dividido em vários argumentos com negrito do WhatsApp.
        val splitResult = runTool(
            "gerar",
            "Código",
            "do",
            "meu",
            "aparelho",
            "(Salão",
            "em",
            "Dia):",
            "*$firstCode*",
            "--pasta",
            vaultDir.absolutePath,
        )
        assertEquals("stderr: ${splitResult.err}", 0, splitResult.exitCode)
        assertTrue(splitResult.out.trim().startsWith("eyJhbGciOiJFUzI1NiIs"))

        // 3) Lixo e dois códigos diferentes continuam retornando código de saída 2.
        val garbageResult = runTool("gerar", "mensagem sem codigo nenhum", "--pasta", vaultDir.absolutePath)
        assertEquals(2, garbageResult.exitCode)
        assertTrue(garbageResult.err.contains("Código do aparelho inválido"))

        val twoCodesResult = runTool("gerar", "$firstCode $secondCode", "--pasta", vaultDir.absolutePath)
        assertEquals(2, twoCodesResult.exitCode)
        assertTrue(twoCodesResult.err.contains("Código do aparelho inválido"))
    }

    private data class CliResult(val exitCode: Int, val out: String, val err: String)

    private fun runTool(vararg args: String): CliResult {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val exitCode = runCli(
            args = args.toList().toTypedArray(),
            out = PrintStream(outBuf, true, StandardCharsets.UTF_8.name()),
            err = PrintStream(errBuf, true, StandardCharsets.UTF_8.name()),
        )
        return CliResult(
            exitCode = exitCode,
            out = outBuf.toString(StandardCharsets.UTF_8.name()),
            err = errBuf.toString(StandardCharsets.UTF_8.name()),
        )
    }
}
