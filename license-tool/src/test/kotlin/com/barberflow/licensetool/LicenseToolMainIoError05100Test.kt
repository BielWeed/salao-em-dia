package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LicenseToolMainIoError05100Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-27T16:00:00Z")
    private val releaseUrl = "https://updates.example.test/salao-0.5.100.apk"
    private val deviceId: UUID = UUID.fromString("10000000-0000-4000-8000-000000005100")
    private val deviceCode: String = DeviceCode.format(deviceId)

    private fun runCliCapture(vararg args: String): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf(*args),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun prepareReleaseInputs(name: String): Pair<File, File> {
        val releaseDir = File(tempFolder.root, name).apply { mkdirs() }
        val apk = File(releaseDir, "android-app-release.apk").apply {
            writeBytes("fake-apk-05100".toByteArray(Charsets.UTF_8))
        }
        val metadata = File(releaseDir, "output-metadata.json").apply {
            writeText(
                """{"applicationId":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","elements":[{"outputFile":"android-app-release.apk","versionCode":100,"versionName":"0.5.100"}]}""",
                Charsets.UTF_8,
            )
        }
        return apk to metadata
    }

    private fun assertNoLeakOrStacktrace(stderr: String) {
        assertFalse("não pode cair no erro genérico: $stderr", stderr.contains("Ocorreu um erro inesperado"))
        assertFalse("não pode vazar nome de exceção: $stderr", stderr.contains("Exception", ignoreCase = true))
        assertFalse("não pode vazar stacktrace: $stderr", stderr.contains("at com.barberflow"))
        assertFalse("não pode vazar pacote java.io: $stderr", stderr.contains("java.io."))
        assertFalse("não pode vazar pacote java.nio: $stderr", stderr.contains("java.nio."))
        assertFalse("não pode vazar cabeçalho PEM/chave: $stderr", stderr.contains("BEGIN"))
    }

    @Test
    fun cli_atualizacaoManifesto_saidaExistingNonEmptyDirReturnsContextualPtBrWithoutStacktrace() {
        val vaultDir = File(tempFolder.root, "cofre-dir-saida")
        UpdateKeyVault(vaultDir).create()
        val (apk, metadata) = prepareReleaseInputs("release-dir-saida")
        val saidaDir = File(tempFolder.root, "saida-como-pasta").apply { mkdirs() }
        val sentinel = File(saidaDir, "manter.txt").apply { writeText("intacto", Charsets.UTF_8) }

        val (code, out, err) = runCliCapture(
            "atualizacao-manifesto",
            "--apk", apk.absolutePath,
            "--metadata", metadata.absolutePath,
            "--url", releaseUrl,
            "--primeira",
            "--saida", saidaDir.absolutePath,
            "--pasta", vaultDir.absolutePath,
        )

        assertEquals(1, code)
        assertEquals("", out)
        assertEquals("Não foi possível acessar ou gravar o arquivo ou pasta informado.", err.trim())
        assertFalse("não pode vazar caminho da saída: $err", err.contains("saida-como-pasta"))
        assertNoLeakOrStacktrace(err)
        assertEquals("intacto", sentinel.readText(Charsets.UTF_8))
    }

    @Test
    fun cli_atualizacaoManifesto_saidaParentIsExistingFileWithoutLeakingPathOrStacktrace() {
        val vaultDir = File(tempFolder.root, "cofre-pai-arquivo")
        UpdateKeyVault(vaultDir).create()
        val (apk, metadata) = prepareReleaseInputs("release-pai-arquivo")
        val blockingFile = tempFolder.newFile("arquivo-no-caminho")
        val invalidOut = File(blockingFile, "manifest.json")

        val (code, out, err) = runCliCapture(
            "atualizacao-manifesto",
            "--apk", apk.absolutePath,
            "--metadata", metadata.absolutePath,
            "--url", releaseUrl,
            "--primeira",
            "--saida", invalidOut.absolutePath,
            "--pasta", vaultDir.absolutePath,
        )

        assertEquals(1, code)
        assertEquals("", out)
        assertEquals("Não foi possível acessar ou gravar o arquivo ou pasta informado.", err.trim())
        assertFalse("não pode vazar caminho do arquivo conflitante: $err", err.contains("arquivo-no-caminho"))
        assertFalse("não pode vazar caminho absoluto: $err", err.contains(blockingFile.absolutePath))
        assertNoLeakOrStacktrace(err)
    }

    @Test
    fun cli_novaChave_pastaIsExistingFileWithoutLeakingPathOrStacktrace() {
        val notADir = tempFolder.newFile("cofre-como-arquivo")

        val (code, out, err) = runCliCapture(
            "nova-chave",
            "sed-05100",
            "--pasta", notADir.absolutePath,
        )

        assertEquals(1, code)
        assertEquals("", out)
        assertEquals("Não foi possível acessar ou gravar o arquivo ou pasta informado.", err.trim())
        assertFalse("não pode vazar caminho do arquivo conflitante: $err", err.contains("cofre-como-arquivo"))
        assertFalse("não pode vazar caminho absoluto: $err", err.contains(notADir.absolutePath))
        assertNoLeakOrStacktrace(err)
    }

    @Test
    fun cli_atualizacaoManifesto_lockedApkTriggersIoExceptionMessageOnWindows() {
        Assume.assumeTrue("trava obrigatória de byte-range só vale no Windows", System.getProperty("os.name").startsWith("Windows"))
        val vaultDir = File(tempFolder.root, "cofre-io-lock")
        UpdateKeyVault(vaultDir).create()
        val (apk, metadata) = prepareReleaseInputs("release-io-lock")
        val outManifest = File(tempFolder.root, "manifest-lock.json")

        val (code, out, err) = RandomAccessFile(apk, "rw").use { raf ->
            raf.channel.lock().use {
                runCliCapture(
                    "atualizacao-manifesto",
                    "--apk", apk.absolutePath,
                    "--metadata", metadata.absolutePath,
                    "--url", releaseUrl,
                    "--primeira",
                    "--saida", outManifest.absolutePath,
                    "--pasta", vaultDir.absolutePath,
                )
            }
        }

        assertEquals(1, code)
        assertEquals("", out)
        assertTrue(
            "mensagem pt-BR de IOException esperada: $err",
            err.contains("Não foi possível ler ou gravar um arquivo necessário para concluir a operação."),
        )
        assertFalse("não pode vazar mensagem em inglês do Windows: $err", err.contains("another process", ignoreCase = true))
        assertNoLeakOrStacktrace(err)
        assertFalse(outManifest.exists())
    }

    @Test
    fun cli_gerarDiasSemTeste_orientaUsoDeTesteWithoutManifestMessage() {
        val vaultDir = File(tempFolder.root, "cofre-dias-sem-teste")
        KeyVault(vaultDir).create("sed-05100")

        val forms = listOf(
            arrayOf("gerar", "--dias", "7", deviceCode, "--pasta", vaultDir.absolutePath),
            arrayOf("gerar", "--dias=7", deviceCode, "--pasta", vaultDir.absolutePath),
        )
        for (args in forms) {
            val (code, out, err) = runCliCapture(*args)
            assertEquals(1, code)
            assertEquals("", out)
            assertTrue("deve citar --dias: $err", err.contains("--dias"))
            assertTrue("deve orientar --teste: $err", err.contains("--teste"))
            assertTrue("deve citar gerar: $err", err.contains("gerar"))
            assertFalse("não deve usar mensagem enganosa de manifesto: $err", err.contains("Opções de manifesto"))
            assertFalse(File(vaultDir, KeyVault.REGISTER_FILE).exists())
        }
    }

    @Test
    fun cli_gerar_backupDirectoryFailureReportsBackupErrorWithoutLockedMessageOrPathLeak() {
        val vaultDir = File(tempFolder.root, "cofre-bak-pasta-05114")
        KeyVault(vaultDir).create("sed-05114")
        val register = File(vaultDir, KeyVault.REGISTER_FILE)
        val initialBytes = "\uFEFF${KeyVault.CSV_HEADER}\n2026-12-27T12:00:00Z,Cliente Ok,COD-OK,lic-ok,tok.ok.sig,permanente,\n"
            .toByteArray(Charsets.UTF_8)
        register.writeBytes(initialBytes)
        assertTrue(File(vaultDir, KeyVault.REGISTER_BACKUP_FILE).mkdirs())

        val directError = assertThrows(RegisterBackupException::class.java) {
            KeyVault(vaultDir).record(deviceCode, "lic-direto", "tok.direto.sig", emitidoEm = fixedNow)
        }
        assertTrue("mensagem deve citar registro.csv.bak: ${directError.message}", directError.message!!.contains("registro.csv.bak"))
        assertFalse("exceção não pode vazar nome da pasta: ${directError.message}", directError.message!!.contains("cofre-bak-pasta-05114"))
        assertArrayEquals(initialBytes, register.readBytes())

        val (code, out, err) = runCliCapture(
            "gerar",
            deviceCode,
            "--pasta",
            vaultDir.absolutePath,
        )

        assertEquals(1, code)
        assertEquals("", out)
        assertEquals(
            "Não foi possível criar ou atualizar a cópia de segurança registro.csv.bak. Nenhum código foi gerado.",
            err.trim(),
        )
        assertFalse("não pode culpar Excel/registro.csv travado: $err", err.contains("Excel"))
        assertFalse("não pode culpar registro.csv aberto: $err", err.contains("está aberto em outro programa"))
        assertFalse("não pode vazar caminho do cofre: $err", err.contains("cofre-bak-pasta-05114"))
        assertFalse("não pode vazar caminho absoluto: $err", err.contains(vaultDir.absolutePath))
        assertNoLeakOrStacktrace(err)
        assertArrayEquals(initialBytes, register.readBytes())
        assertTrue(
            "não pode sobrar arquivo .tmp após falha no backup",
            vaultDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
        )
    }
}
