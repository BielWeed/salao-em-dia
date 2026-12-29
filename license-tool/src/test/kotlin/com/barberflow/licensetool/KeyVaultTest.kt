package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import com.sun.nio.file.ExtendedOpenOption
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.util.EnumSet
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KeyVaultTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun vault_createRefusesOverwrite() {
        val dir = File(tempFolder.root, "cofre-overwrite")
        val vault = KeyVault(dir)

        val publicBase64 = vault.create("bf-venda-test")
        assertTrue(publicBase64.isNotBlank())

        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(publicBase64)),
        ) as ECPublicKey
        requireP256(publicKey.params)

        val pkFile = File(dir, KeyVault.PRIVATE_KEY_FILE)
        val kidFile = File(dir, KeyVault.KID_FILE)
        val originalHash = sha256(pkFile.readBytes())
        assertEquals("bf-venda-test", Files.readString(kidFile.toPath(), Charsets.UTF_8))

        assertThrows(IllegalStateException::class.java) {
            vault.create("bf-venda-outro")
        }

        assertArrayEquals(originalHash, sha256(pkFile.readBytes()))
        assertEquals("bf-venda-test", Files.readString(kidFile.toPath(), Charsets.UTF_8))
    }

    @Test
    fun vault_createRefusesWhenOnlyKidExistsWithoutOverwriting() {
        val dir = File(tempFolder.root, "cofre-so-kid").apply { mkdirs() }
        val kidFile = File(dir, KeyVault.KID_FILE).apply { writeText("bf-kid-original", Charsets.UTF_8) }
        val pkFile = File(dir, KeyVault.PRIVATE_KEY_FILE)

        val err = assertThrows(IllegalStateException::class.java) {
            KeyVault(dir).create("bf-kid-novo")
        }

        assertTrue(err.message!!.contains("Já existe uma chave de venda"))
        assertEquals("bf-kid-original", Files.readString(kidFile.toPath(), Charsets.UTF_8))
        assertFalse("não deve criar .pk8 quando .kid já existe", pkFile.exists())
    }

    @Test
    fun vault_createRollsBackPk8WhenKidWriteFailsOrRaces() {
        val failDir = File(tempFolder.root, "cofre-kid-io")
        val failVault = KeyVault(failDir) { _, _ ->
            throw IOException("falha simulada ao gravar chave-venda.kid")
        }

        assertThrows(IOException::class.java) {
            failVault.create("bf-rollback")
        }
        assertFalse(
            "chave-venda.pk8 deve ser removida se a escrita do .kid falhar",
            File(failDir, KeyVault.PRIVATE_KEY_FILE).exists(),
        )
        assertFalse(File(failDir, KeyVault.KID_FILE).exists())

        val raceDir = File(tempFolder.root, "cofre-kid-corrida")
        val raceVault = KeyVault(raceDir) { path, _ ->
            Files.writeString(path, "bf-kid-vencedor", Charsets.UTF_8)
            throw FileAlreadyExistsException(path.toString())
        }

        val raceErr = assertThrows(IllegalStateException::class.java) {
            raceVault.create("bf-kid-perdedor")
        }
        assertTrue(raceErr.message!!.contains("Já existe uma chave de venda"))
        assertFalse(
            "chave-venda.pk8 recém-criada deve ser removida em corrida no .kid",
            File(raceDir, KeyVault.PRIVATE_KEY_FILE).exists(),
        )
        assertEquals(
            "bf-kid-vencedor",
            Files.readString(File(raceDir, KeyVault.KID_FILE).toPath(), Charsets.UTF_8),
        )
    }

    @Test
    fun vault_recordInsertsNewlineWhenExistingRegisterHasNoTrailingBreak() {
        val dir = File(tempFolder.root, "cofre-sem-eol")
        val vault = KeyVault(dir)
        vault.create("bf-venda-eol")
        val (kid, privateKey) = vault.load()
        val fixedNow = Instant.parse("2026-12-20T15:00:00Z")
        val issuer = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow })
        val deviceId = UUID.fromString("10000000-0000-4000-8000-000000000099")
        val deviceCode = DeviceCode.format(deviceId)
        val paid = issuer.issuePaid(deviceId, months = 1)
        val permanent = issuer.issue(deviceId)

        val registerFile = File(dir, KeyVault.REGISTER_FILE)
        val initialWithoutNewline =
            "\uFEFF${KeyVault.CSV_HEADER}\n2026-12-20T15:00:00Z,Primeiro,$deviceCode,lic-paid,${paid.token},mensal,${paid.expiresAt}"
        registerFile.writeBytes(initialWithoutNewline.toByteArray(Charsets.UTF_8))

        vault.record(deviceCode, "lic-perm", permanent, cliente = "Segundo", emitidoEm = fixedNow)

        val history = vault.paidHistory(deviceId)
        assertEquals(PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = true), history)
        val rows = readCsv(registerFile)
        assertEquals(3, rows.size)
        assertEquals(paid.token, rows[1][4])
        assertEquals(permanent, rows[2][4])

        // Casos de borda: arquivo vazio (0 bytes) e 1 byte ('x', '\n', '\r').
        val emptyDir = File(tempFolder.root, "cofre-vazio-reg").apply { mkdirs() }
        val emptyReg = File(emptyDir, KeyVault.REGISTER_FILE).apply { writeBytes(ByteArray(0)) }
        KeyVault(emptyDir).record(deviceCode, "lic-0", permanent, emitidoEm = fixedNow)
        assertArrayEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), emptyReg.readBytes().copyOfRange(0, 3))
        assertEquals(2, readCsv(emptyReg).size)

        val oneByteCharDir = File(tempFolder.root, "cofre-1byte-char").apply { mkdirs() }
        val oneByteCharReg = File(oneByteCharDir, KeyVault.REGISTER_FILE).apply { writeBytes(byteArrayOf('x'.code.toByte())) }
        KeyVault(oneByteCharDir).record(deviceCode, "lic-1", permanent, emitidoEm = fixedNow)
        assertTrue(oneByteCharReg.readText(Charsets.UTF_8).startsWith("x\n2026-12-20T15:00:00Z,"))

        val oneByteLfDir = File(tempFolder.root, "cofre-1byte-lf").apply { mkdirs() }
        val oneByteLfReg = File(oneByteLfDir, KeyVault.REGISTER_FILE).apply { writeBytes(byteArrayOf('\n'.code.toByte())) }
        KeyVault(oneByteLfDir).record(deviceCode, "lic-2", permanent, emitidoEm = fixedNow)
        assertTrue(oneByteLfReg.readText(Charsets.UTF_8).startsWith("\n2026-12-20T15:00:00Z,"))

        val oneByteCrDir = File(tempFolder.root, "cofre-1byte-cr").apply { mkdirs() }
        val oneByteCrReg = File(oneByteCrDir, KeyVault.REGISTER_FILE).apply { writeBytes(byteArrayOf('\r'.code.toByte())) }
        KeyVault(oneByteCrDir).record(deviceCode, "lic-3", permanent, emitidoEm = fixedNow)
        assertTrue(oneByteCrReg.readText(Charsets.UTF_8).startsWith("\r2026-12-20T15:00:00Z,"))
    }

    @Test
    fun vault_recordConcurrentWritesPreserveAllRowsAndInitialLine() {
        val dir = File(tempFolder.root, "cofre-concorrente").apply { mkdirs() }
        val registerFile = File(dir, KeyVault.REGISTER_FILE)
        val initialHeaderWithoutNewline = "\uFEFF${KeyVault.CSV_HEADER}"
        registerFile.writeBytes(initialHeaderWithoutNewline.toByteArray(Charsets.UTF_8))

        val threadCount = 8
        val writesPerThread = 5
        val ready = CountDownLatch(threadCount)
        val start = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val fixedNow = Instant.parse("2026-12-26T18:00:00Z")
        val expectedLicenseIds = mutableSetOf<String>()

        val threads = (0 until threadCount).map { threadIndex ->
            (0 until writesPerThread).forEach { writeIndex ->
                expectedLicenseIds.add("lic-$threadIndex-$writeIndex")
            }
            Thread {
                val vaultDir = if (threadIndex % 2 == 0) dir else File(dir, ".")
                val vault = KeyVault(vaultDir)
                ready.countDown()
                if (!start.await(5, TimeUnit.SECONDS)) {
                    failures.add(AssertionError("Timeout aguardando barreira inicial na thread $threadIndex"))
                    return@Thread
                }
                for (writeIndex in 0 until writesPerThread) {
                    try {
                        vault.record(
                            deviceCode = "COD-$threadIndex-$writeIndex",
                            licenseId = "lic-$threadIndex-$writeIndex",
                            token = "tok.$threadIndex.$writeIndex.sig",
                            cliente = "Cliente $threadIndex-$writeIndex",
                            emitidoEm = fixedNow,
                        )
                    } catch (t: Throwable) {
                        failures.add(t)
                    }
                }
            }
        }

        threads.forEach { it.start() }
        assertTrue("threads não atingiram a barreira inicial", ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        threads.forEach { thread ->
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs > 0L) thread.join(remainingMs)
        }
        assertTrue("threads não terminaram a tempo", threads.all { !it.isAlive })
        assertTrue("falhas concorrentes: $failures", failures.isEmpty())

        val bytes = registerFile.readBytes()
        assertFalse("arquivo não pode conter byte NUL", bytes.contains(0.toByte()))
        val text = String(bytes, Charsets.UTF_8)
        assertEquals("BOM deve aparecer exatamente uma vez", 1, text.count { it == '\uFEFF' })
        assertTrue("arquivo deve terminar com \\n", text.endsWith('\n'))
        assertEquals("total de linhas (cabeçalho + 40 vendas)", 41, text.removeSuffix("\n").split('\n').size)

        val expectedHeader = listOf("data", "cliente", "codigo_aparelho", "license_id", "codigo_ativacao", "tipo", "vence")
        val rows = readCsv(registerFile)
        assertEquals("cabeçalho + 40 vendas = 41 linhas", 41, rows.size)
        assertEquals("linha inicial preservada sem colar com a primeira nova linha", expectedHeader, rows[0])
        assertEquals("cabeçalho não pode duplicar", 1, rows.count { it == expectedHeader })
        assertTrue("todas as linhas devem ter 7 colunas", rows.all { it.size == 7 })
        assertEquals(expectedLicenseIds, rows.drop(1).map { it[3] }.toSet())
    }

    @Test
    fun vault_createNeverPrintsPrivate() {
        val dir = File(tempFolder.root, "cofre-sigilo")
        val vault = KeyVault(dir)

        val originalOut = System.out
        val originalErr = System.err
        val capturedOut = ByteArrayOutputStream()
        val capturedErr = ByteArrayOutputStream()
        val publicBase64: String
        try {
            System.setOut(PrintStream(capturedOut, true, Charsets.UTF_8))
            System.setErr(PrintStream(capturedErr, true, Charsets.UTF_8))
            publicBase64 = vault.create("bf-venda-sigilo")
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }

        assertTrue(publicBase64.isNotBlank())
        val pkBytes = File(dir, KeyVault.PRIVATE_KEY_FILE).readBytes()
        val (_, loadedPrivateKey) = vault.load()

        val combinedOutput = capturedOut.toString(Charsets.UTF_8) + "\n" + capturedErr.toString(Charsets.UTF_8)
        assertPrivateMaterialAbsent(combinedOutput, pkBytes, loadedPrivateKey.s.toString(16))

        // Também valida a saída do comando CLI `nova-chave`.
        val cliDir = File(tempFolder.root, "cofre-cli-sigilo")
        val cliOut = ByteArrayOutputStream()
        val cliErr = ByteArrayOutputStream()
        val exitCode = runCli(
            args = arrayOf("nova-chave", "bf-cli-sigilo", "--pasta", cliDir.absolutePath),
            out = PrintStream(cliOut, true, Charsets.UTF_8),
            err = PrintStream(cliErr, true, Charsets.UTF_8),
        )
        assertEquals(0, exitCode)
        val cliPkBytes = File(cliDir, KeyVault.PRIVATE_KEY_FILE).readBytes()
        val (_, cliLoadedKey) = KeyVault(cliDir).load()
        val cliCombined = cliOut.toString(Charsets.UTF_8) + "\n" + cliErr.toString(Charsets.UTF_8)
        assertPrivateMaterialAbsent(cliCombined, cliPkBytes, cliLoadedKey.s.toString(16))
        assertTrue(cliOut.toString(Charsets.UTF_8).contains("pen drive", ignoreCase = true))
    }

    @Test
    fun vault_recordAppends() {
        val dir = File(tempFolder.root, "cofre-registro")
        val vault = KeyVault(dir)

        val id1 = UUID.fromString("10000000-0000-4000-8000-000000000001")
        val id2 = UUID.fromString("20000000-0000-4000-8000-000000000002")
        val code1 = DeviceCode.format(id1)
        val code2 = DeviceCode.format(id2)
        val lic1 = "30000000-0000-4000-8000-000000000001"
        val lic2 = "40000000-0000-4000-8000-000000000002"

        vault.record(code1, lic1, "tok.um.sig")
        vault.record(code2, lic2, "tok.dois.sig", cliente = "Barbearia do João")

        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(3, rows.size)
        assertEquals(
            listOf("data", "cliente", "codigo_aparelho", "license_id", "codigo_ativacao", "tipo", "vence"),
            rows[0],
        )
        assertEquals("data,cliente,codigo_aparelho,license_id,codigo_ativacao,tipo,vence", KeyVault.CSV_HEADER)

        assertEquals(7, rows[1].size)
        Instant.parse(rows[1][0])
        assertEquals(listOf("", code1, lic1, "tok.um.sig", "permanente", ""), rows[1].drop(1))

        assertEquals(7, rows[2].size)
        Instant.parse(rows[2][0])
        assertEquals(listOf("Barbearia do João", code2, lic2, "tok.dois.sig", "permanente", ""), rows[2].drop(1))
    }

    @Test
    fun vault_recordWritesBomOnlyOnceSoExcelReadsAccents() {
        val dir = File(tempFolder.root, "cofre-bom")
        val vault = KeyVault(dir)
        repeat(3) { vault.record("CODIGO", "lic-$it", "tok.$it.sig", cliente = "José") }

        val bytes = File(dir, KeyVault.REGISTER_FILE).readBytes()
        assertArrayEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), bytes.copyOfRange(0, 3))
        val text = String(bytes, Charsets.UTF_8)
        assertEquals("BOM só no começo do arquivo", 1, text.count { it == '\uFEFF' })
        assertEquals(4, readCsv(File(dir, KeyVault.REGISTER_FILE)).size)
    }

    @Test
    fun vault_recordEscapesCsvCorrectly() {
        val dir = File(tempFolder.root, "cofre-csv")
        val vault = KeyVault(dir)
        vault.record("CODIGO-1", "lic-1", "tok.1.sig", cliente = "Silva, Barbearia Centro")
        vault.record("CODIGO-2", "lic-2", "tok.2.sig", cliente = "Zé \"Tesoura\" & Cia")
        vault.record("CODIGO-3", "lic-3", "tok.3.sig", cliente = "linha um\nlinha dois\r\nlinha tres")
        vault.record("CODIGO-4", "lic-4", "tok.4.sig", cliente = "  ")

        val raw = File(dir, KeyVault.REGISTER_FILE).readText(Charsets.UTF_8)
        assertTrue(raw.contains(",\"Silva, Barbearia Centro\","))
        assertTrue(raw.contains(",\"Zé \"\"Tesoura\"\" & Cia\","))

        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals("cabeçalho + 4 registros, uma linha cada", 5, rows.size)
        for (row in rows) assertEquals(7, row.size)
        assertEquals("Silva, Barbearia Centro", rows[1][1])
        assertEquals("Zé \"Tesoura\" & Cia", rows[2][1])
        assertEquals("linha um linha dois linha tres", rows[3][1])
        assertEquals("", rows[4][1])
        assertEquals("tok.4.sig", rows[4][4])
    }

    @Test
    fun vault_recordNeutralizesCsvFormulaInjection() {
        val dir = File(tempFolder.root, "cofre-csv-formula")
        val vault = KeyVault(dir)
        val emitido = Instant.parse("2026-12-26T15:00:00Z")
        val vence = "2027-01-26T15:00:00Z"

        vault.record("COD-1", "lic-1", "tok.1.sig", cliente = "=CMD|'/C calc'!A0", tipo = KeyVault.TYPE_MONTHLY, vence = vence, emitidoEm = emitido)
        vault.record("COD-2", "lic-2", "tok.2.sig", cliente = "+1+1", emitidoEm = emitido)
        vault.record("COD-3", "lic-3", "tok.3.sig", cliente = "-2+3", emitidoEm = emitido)
        vault.record("COD-4", "lic-4", "tok.4.sig", cliente = "@SUM(1+1)", emitidoEm = emitido)
        vault.record("COD-5", "lic-5", "tok.5.sig", cliente = "\t=1+1", emitidoEm = emitido)
        vault.record("COD-6", "lic-6", "tok.6.sig", cliente = "\r=1+1", emitidoEm = emitido)
        vault.record("COD-7", "lic-7", "tok.7.sig", cliente = "=1,2", emitidoEm = emitido)
        vault.record("COD-8", "lic-8", "tok.8.sig", cliente = "=1\"2", emitidoEm = emitido)
        vault.record("COD-9", "lic-9", "tok.9.sig", cliente = "Zé - Barbearia", emitidoEm = emitido)
        vault.record("\t=CMD", "lic-10", "tok.10.sig", cliente = "Normal", emitidoEm = emitido)
        vault.record("\r=CMD", "lic-11", "tok.11.sig", cliente = "Normal", emitidoEm = emitido)

        val raw = File(dir, KeyVault.REGISTER_FILE).readText(Charsets.UTF_8)
        assertTrue(raw.contains(",\"'=1,2\","))
        assertTrue(raw.contains(",\"'=1\"\"2\","))

        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(12, rows.size)
        assertEquals("2026-12-26T15:00:00Z", rows[1][0])
        assertEquals("2027-01-26T15:00:00Z", rows[1][6])
        assertEquals("'=CMD|'/C calc'!A0", rows[1][1])
        assertEquals("'+1+1", rows[2][1])
        assertEquals("'-2+3", rows[3][1])
        assertEquals("'@SUM(1+1)", rows[4][1])
        assertEquals("'=1+1", rows[5][1])
        assertEquals("'=1+1", rows[6][1])
        assertEquals("'=1,2", rows[7][1])
        assertEquals("'=1\"2", rows[8][1])
        assertEquals("Zé - Barbearia", rows[9][1])
        assertEquals("'\t=CMD", rows[10][2])
        assertEquals("' =CMD", rows[11][2])
    }

    @Test
    fun vault_loadStripsBomAndRevalidatesKid() {
        val dir = File(tempFolder.root, "cofre-kid-bom")
        val vault = KeyVault(dir)
        vault.create("bf-venda-bom")

        val kidFile = File(dir, KeyVault.KID_FILE)
        Files.writeString(kidFile.toPath(), "\uFEFFbf-venda-bom\r\n", Charsets.UTF_8)
        assertEquals("bf-venda-bom", vault.load().first)

        val invalidKids = listOf(
            "\uFEFF   \r\n",
            "com espaco",
            "com\"aspa",
            "com\\barra",
            "com\ntab",
            "ctrl\u0007x",
            "a".repeat(129),
        )
        for (badKid in invalidKids) {
            Files.writeString(kidFile.toPath(), badKid, Charsets.UTF_8)
            val err = assertThrows("esperava recusa para kid inválido: $badKid", IllegalStateException::class.java) {
                vault.load()
            }
            assertTrue(err.message!!.contains(KeyVault.KID_FILE))
        }
    }

    @Test
    fun vault_loadWithoutKeyExplainsInPlainPortuguese() {
        val dir = File(tempFolder.root, "cofre-vazio")
        val error = assertThrows(IllegalStateException::class.java) { KeyVault(dir).load() }
        assertTrue(error.message!!.contains("chave de venda", ignoreCase = true))
        assertTrue(error.message!!.contains("pen drive", ignoreCase = true))
        assertFalse("load não pode criar a pasta nem arquivos", dir.exists())
    }

    @Test
    fun cli_gerar_acceptsLenientCodeAndRejectsInvalidCode() {
        val dir = File(tempFolder.root, "cofre-cli")
        val vault = KeyVault(dir)
        val publicBase64 = vault.create("bf-venda-cli")
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(publicBase64)),
        ) as ECPublicKey

        val deviceId = UUID(0x0040_0000_0000_0000L, 1L)
        val formatted = DeviceCode.format(deviceId)
        val lenientCode = formatted.lowercase().replace("-", " ").replace('0', 'O').replace('1', 'I')

        val outOk = ByteArrayOutputStream()
        val errOk = ByteArrayOutputStream()
        val codeOk = runCli(
            args = arrayOf("gerar", lenientCode, "--cliente", "Barbearia Teste, Centro", "--pasta", dir.absolutePath),
            out = PrintStream(outOk, true, Charsets.UTF_8),
            err = PrintStream(errOk, true, Charsets.UTF_8),
        )
        assertEquals(0, codeOk)
        assertEquals("", errOk.toString(Charsets.UTF_8))

        val outLines = outOk.toString(Charsets.UTF_8).trim().lines()
        assertEquals("`gerar` deve imprimir apenas o código de ativação", 1, outLines.size)
        val token = outLines[0]
        val parts = token.split('.')
        assertEquals(3, parts.size)

        val sig = Base64.getUrlDecoder().decode(parts[2])
        assertEquals(64, sig.size)
        val valid = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(publicKey)
            update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
            verify(sig)
        }
        assertTrue(valid)
        val claims = String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
        assertTrue("o token fica preso ao aparelho do código digitado", claims.contains("\"deviceId\":\"$deviceId\""))
        assertFalse("a chave privada nunca aparece na saída", outOk.toString(Charsets.UTF_8).contains(
            Base64.getEncoder().encodeToString(File(dir, KeyVault.PRIVATE_KEY_FILE).readBytes()),
        ))

        // Código com erro de digitação deve retornar exit 2 e a mensagem esperada em português.
        val raw = formatted.replace("-", "")
        val replacement = if (raw[0] == '0') '2' else '0'
        val typoCode = "$replacement${raw.substring(1)}"

        val outBad = ByteArrayOutputStream()
        val errBad = ByteArrayOutputStream()
        val codeBad = runCli(
            args = arrayOf("gerar", typoCode, "--pasta", dir.absolutePath),
            out = PrintStream(outBad, true, Charsets.UTF_8),
            err = PrintStream(errBad, true, Charsets.UTF_8),
        )
        assertEquals(2, codeBad)
        assertEquals("", outBad.toString(Charsets.UTF_8))
        assertEquals(
            "Código do aparelho inválido. Peça para o cliente copiar de novo em Instalação > Ativação.",
            errBad.toString(Charsets.UTF_8).trim(),
        )

        // O registro deve conter somente o código válido emitido (cabeçalho + 1 linha), com cliente.
        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(2, rows.size)
        assertEquals(listOf("Barbearia Teste, Centro", formatted), rows[1].subList(1, 3))
        assertEquals(token, rows[1][4])
        assertEquals(UUID.fromString(rows[1][3]).toString(), rows[1][3])
    }

    @Test
    fun cli_gerar_acceptsCodeSplitIntoSeveralArguments() {
        // O .bat pode entregar o código entre aspas; digitado à mão no terminal ele vira vários argumentos.
        val dir = File(tempFolder.root, "cofre-cli-varios")
        KeyVault(dir).create("bf-venda-cli")
        val formatted = DeviceCode.format(DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app"))

        val out = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", *formatted.split('-').toTypedArray(), "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
        )
        assertEquals(0, code)
        assertEquals(3, out.toString(Charsets.UTF_8).trim().split('.').size)
    }

    @Test
    fun cli_gerar_withoutKeyFailsClearlyAndWritesNothing() {
        val dir = File(tempFolder.root, "cofre-cli-sem-chave")
        val formatted = DeviceCode.format(UUID(1L, 2L))
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", formatted, "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
        )
        assertEquals(1, code)
        assertEquals("", out.toString(Charsets.UTF_8))
        assertTrue(err.toString(Charsets.UTF_8).contains("chave de venda", ignoreCase = true))
        assertFalse("sem chave nada é criado", dir.exists())
    }

    @Test
    fun cli_gerar_clienteWithoutValueIsRejected() {
        val dir = File(tempFolder.root, "cofre-cli-cliente")
        KeyVault(dir).create("bf-venda-cli")
        val formatted = DeviceCode.format(UUID(1L, 2L))
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", formatted, "--cliente", "--pasta", dir.absolutePath),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
        )
        assertEquals(1, code)
        assertFalse("nenhum registro gravado", File(dir, KeyVault.REGISTER_FILE).exists())
    }

    private val registerLockedMessage =
        "O arquivo registro.csv está aberto em outro programa (ex.: Excel). Feche-o e tente de novo."

    @Test
    fun cli_gerar_registerLockedByExcelEmitsNoCode() {
        // Excel abre o .csv sem permitir outra gravação (NOSHARE_WRITE). Só dá para reproduzir no Windows.
        Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = File(tempFolder.root, "cofre-cli-excel")
        KeyVault(dir).create("bf-venda-cli")
        val formatted = DeviceCode.format(UUID(1L, 2L))
        val register = File(dir, KeyVault.REGISTER_FILE)
        Files.writeString(register.toPath(), "\uFEFF${KeyVault.CSV_HEADER}\n", Charsets.UTF_8)
        val before = register.readBytes()

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = Files.newByteChannel(
            register.toPath(),
            StandardOpenOption.READ,
            ExtendedOpenOption.NOSHARE_WRITE,
        ).use {
            runCli(
                args = arrayOf("gerar", formatted, "--pasta", dir.absolutePath),
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
            )
        }

        assertEquals(1, code)
        assertEquals("nenhum código pode sair se o registro não foi gravado", "", out.toString(Charsets.UTF_8))
        assertEquals(registerLockedMessage, err.toString(Charsets.UTF_8).trim())
        assertArrayEquals("o registro existente não muda", before, register.readBytes())

        // Fechado o Excel, a mesma chamada funciona e registra.
        val outAgain = ByteArrayOutputStream()
        val codeAgain = runCli(
            args = arrayOf("gerar", formatted, "--pasta", dir.absolutePath),
            out = PrintStream(outAgain, true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
        )
        assertEquals(0, codeAgain)
        assertEquals(2, readCsv(register).size)
    }

    @Test
    fun cli_gerar_registerNotWritableEmitsNoCode() {
        // Qualquer plataforma: registro.csv que não dá para abrir para gravação (aqui, uma pasta no lugar do arquivo).
        val dir = File(tempFolder.root, "cofre-cli-registro-pasta")
        KeyVault(dir).create("bf-venda-cli")
        File(dir, KeyVault.REGISTER_FILE).mkdirs()
        val formatted = DeviceCode.format(UUID(1L, 2L))

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", formatted, "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
        )

        assertEquals(1, code)
        assertEquals("", out.toString(Charsets.UTF_8))
        assertEquals(registerLockedMessage, err.toString(Charsets.UTF_8).trim())
    }

    @Test
    fun vault_recordAndCliRefuseSymbolicLinkRegisterWithoutModifyingTarget() {
        val dir = File(tempFolder.root, "cofre-reg-symlink")
        KeyVault(dir).create("bf-symlink-test")
        val targetDir = File(tempFolder.root, "alvo-symlink-externo").apply { mkdirs() }
        val target = File(targetDir, "alvo.csv")
        val initialBytes = "\uFEFF${KeyVault.CSV_HEADER}\n2026-12-27T12:00:00Z,Alvo,COD-0,lic-0,tok.0.sig,permanente,\n"
            .toByteArray(Charsets.UTF_8)
        target.writeBytes(initialBytes)

        val registerPath = File(dir, KeyVault.REGISTER_FILE).toPath()
        val created = try {
            Files.createSymbolicLink(registerPath, target.toPath())
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: FileSystemException) {
            false
        }
        Assume.assumeTrue("Ambiente não permite criar symlink", created)
        try {
            val formatted = DeviceCode.format(UUID(1L, 3L))
            val directErr = assertThrows(IllegalStateException::class.java) {
                KeyVault(dir).record(formatted, "lic-1", "tok.1.sig", emitidoEm = Instant.parse("2026-12-28T12:00:00Z"))
            }
            assertTrue("erro deve citar link simbólico: ${directErr.message}", directErr.message!!.contains("link simbólico"))
            assertFalse("erro não pode vazar nome do alvo: ${directErr.message}", directErr.message!!.contains("alvo.csv"))
            assertFalse("erro não pode vazar pasta do cofre: ${directErr.message}", directErr.message!!.contains("cofre-reg-symlink"))
            assertArrayEquals(initialBytes, target.readBytes())

            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val code = runCli(
                args = arrayOf("gerar", formatted, "--pasta", dir.absolutePath),
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
            )
            val errText = err.toString(Charsets.UTF_8)
            assertEquals(1, code)
            assertEquals("", out.toString(Charsets.UTF_8))
            assertTrue("CLI deve citar link simbólico: $errText", errText.contains("link simbólico"))
            assertFalse("CLI não deve culpar Excel: $errText", errText.contains("Excel"))
            assertFalse("CLI não deve culpar registro aberto: $errText", errText.contains("está aberto em outro programa"))
            assertFalse("CLI não deve vazar alvo: $errText", errText.contains("alvo.csv"))
            assertFalse("CLI não deve vazar pasta: $errText", errText.contains("cofre-reg-symlink"))
            assertTrue(Files.isSymbolicLink(registerPath))
            assertArrayEquals(initialBytes, target.readBytes())
        } finally {
            Files.deleteIfExists(registerPath)
        }
    }

    @Test
    fun vault_recordWithWriterRefusesSymlinkAndDanglingSymlinkWithoutCallingWriter() {
        val dir = File(tempFolder.root, "cofre-writer-sym").apply { mkdirs() }
        val targetDir = File(tempFolder.root, "alvo-writer-sym").apply { mkdirs() }
        val target = File(targetDir, "alvo-writer.csv")
        val initialBytes = "\uFEFF${KeyVault.CSV_HEADER}\n2026-12-27T12:00:00Z,Alvo,COD-0,lic-0,tok.0.sig,permanente,\n"
            .toByteArray(Charsets.UTF_8)
        target.writeBytes(initialBytes)

        val registerPath = File(dir, KeyVault.REGISTER_FILE).toPath()
        val created = try {
            Files.createSymbolicLink(registerPath, target.toPath())
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: FileSystemException) {
            false
        }
        Assume.assumeTrue("Ambiente não permite criar symlink", created)
        try {
            var writerCalled = false
            val err = assertThrows(IllegalStateException::class.java) {
                KeyVault(dir).recordWithWriter(
                    deviceCode = "COD-1",
                    licenseId = "lic-1",
                    token = "tok.1.sig",
                    emitidoEm = Instant.parse("2026-12-28T12:00:00Z"),
                ) { _, _ ->
                    writerCalled = true
                }
            }
            assertFalse("writeBuffer não pode ser chamado para symlink", writerCalled)
            assertTrue("erro deve citar link simbólico: ${err.message}", err.message!!.contains("link simbólico"))
            assertFalse("erro não pode vazar nome do alvo: ${err.message}", err.message!!.contains("alvo-writer.csv"))
            assertFalse("erro não pode vazar pasta do cofre: ${err.message}", err.message!!.contains("cofre-writer-sym"))
            assertTrue(Files.isSymbolicLink(registerPath))
            assertArrayEquals(initialBytes, target.readBytes())
        } finally {
            Files.deleteIfExists(registerPath)
        }

        val missingTarget = File(targetDir, "inexistente-writer.csv").toPath()
        Files.createSymbolicLink(registerPath, missingTarget)
        try {
            var writerCalled = false
            val err = assertThrows(IllegalStateException::class.java) {
                KeyVault(dir).recordWithWriter(
                    deviceCode = "COD-2",
                    licenseId = "lic-2",
                    token = "tok.2.sig",
                    emitidoEm = Instant.parse("2026-12-28T12:00:00Z"),
                ) { _, _ ->
                    writerCalled = true
                }
            }
            assertFalse("writeBuffer não pode ser chamado para symlink quebrado", writerCalled)
            assertTrue("erro deve citar link simbólico: ${err.message}", err.message!!.contains("link simbólico"))
            assertTrue(Files.isSymbolicLink(registerPath))
            assertFalse("alvo inexistente não pode ser criado", Files.exists(missingTarget, LinkOption.NOFOLLOW_LINKS))
        } finally {
            Files.deleteIfExists(registerPath)
        }
    }

    @Test
    fun vault_recordWithWriterRefusesDirectoryAndWindowsJunctionWithoutCallingWriter() {
        val dirAsReg = File(tempFolder.root, "cofre-writer-dir").apply { mkdirs() }
        val regDir = File(dirAsReg, KeyVault.REGISTER_FILE).apply { mkdirs() }
        var dirWriterCalled = false
        assertThrows(FileSystemException::class.java) {
            KeyVault(dirAsReg).recordWithWriter(
                deviceCode = "COD-DIR",
                licenseId = "lic-dir",
                token = "tok.dir.sig",
                emitidoEm = Instant.parse("2026-12-28T12:00:00Z"),
            ) { _, _ ->
                dirWriterCalled = true
            }
        }
        assertFalse("writeBuffer não pode ser chamado para diretório", dirWriterCalled)
        assertTrue(Files.isDirectory(regDir.toPath(), LinkOption.NOFOLLOW_LINKS))

        Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val juncDir = File(tempFolder.root, "cofre-writer-junc")
        KeyVault(juncDir).create("bf-junc-writer")
        val targetDir = File(tempFolder.root, "alvo-writer-junc").apply { mkdirs() }
        val sentinel = File(targetDir, "intacto.txt").apply { writeText("ok", Charsets.UTF_8) }
        val registerPath = File(juncDir, KeyVault.REGISTER_FILE).toPath()
        createNtfsJunction(registerPath, targetDir.toPath())
        try {
            var writerCalled = false
            assertThrows(FileSystemException::class.java) {
                KeyVault(juncDir).recordWithWriter(
                    deviceCode = "COD-JUNC",
                    licenseId = "lic-junc",
                    token = "tok.junc.sig",
                    emitidoEm = Instant.parse("2026-12-28T12:00:00Z"),
                ) { _, _ ->
                    writerCalled = true
                }
            }
            assertFalse("writeBuffer não pode ser chamado para junction NTFS", writerCalled)
            assertTrue(Files.exists(registerPath, LinkOption.NOFOLLOW_LINKS))
            assertEquals("ok", sentinel.readText(Charsets.UTF_8))
            assertEquals(listOf("intacto.txt"), targetDir.list()?.toList())

            val formatted = DeviceCode.format(UUID(1L, 4L))
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val code = runCli(
                args = arrayOf("gerar", formatted, "--pasta", juncDir.absolutePath),
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
            )
            assertEquals(1, code)
            assertEquals("", out.toString(Charsets.UTF_8))
            assertEquals("ok", sentinel.readText(Charsets.UTF_8))
            assertEquals(listOf("intacto.txt"), targetDir.list()?.toList())
        } finally {
            Files.deleteIfExists(registerPath)
        }
    }

    @Test
    fun vault_createSetsRestrictedPermissionsOnNewDirAndPrivateKey() {
        val dir = File(tempFolder.root, "cofre-permissoes")
        KeyVault(dir).create("bf-perm-test")
        val pkFile = File(dir, KeyVault.PRIVATE_KEY_FILE)
        val views = dir.toPath().fileSystem.supportedFileAttributeViews()

        if ("posix" in views) {
            val dirPerms = Files.getFileAttributeView(dir.toPath(), PosixFileAttributeView::class.java)
                ?.readAttributes()?.permissions()
            val filePerms = Files.getFileAttributeView(pkFile.toPath(), PosixFileAttributeView::class.java)
                ?.readAttributes()?.permissions()
            assertEquals("rwx------", PosixFilePermissions.toString(dirPerms))
            assertEquals("rw-------", PosixFilePermissions.toString(filePerms))
        } else if ("acl" in views) {
            val dirView = Files.getFileAttributeView(dir.toPath(), AclFileAttributeView::class.java)
            val fileView = Files.getFileAttributeView(pkFile.toPath(), AclFileAttributeView::class.java)
            val currentUser = System.getProperty("user.name")?.takeIf { it.isNotBlank() }?.let {
                try {
                    dir.toPath().fileSystem.userPrincipalLookupService.lookupPrincipalByName(it)
                } catch (_: UserPrincipalNotFoundException) {
                    null
                }
            }
            val allowedDir = setOfNotNull(dirView.owner, currentUser)
            val allowedFile = setOfNotNull(fileView.owner, currentUser)
            assertTrue("ACL da pasta não pode ficar vazia", dirView.acl.isNotEmpty())
            assertTrue("ACL do .pk8 não pode ficar vazia", fileView.acl.isNotEmpty())
            assertTrue("ACL da pasta só pode listar owner/usuário corrente: ${dirView.acl}", dirView.acl.all { it.principal() in allowedDir })
            assertTrue("ACL do .pk8 só pode listar owner/usuário corrente: ${fileView.acl}", fileView.acl.all { it.principal() in allowedFile })
            assertTrue("ACL do .pk8 precisa manter DELETE", fileView.acl.all { AclEntryPermission.DELETE in it.permissions() })
        }
    }

    @Test
    fun vault_recordCreatesRestrictedRegisterAndBackupAndPreservesExistingRegister() {
        val dir = File(tempFolder.root, "cofre-reg-permissoes").apply { mkdirs() }
        val views = dir.toPath().fileSystem.supportedFileAttributeViews()
        val isWindows = System.getProperty("os.name").startsWith("Windows")

        // Prepara a pasta existente com permissão aberta para provar que registro.csv não herda ACE ampla.
        if ("posix" in views) {
            Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        } else if (isWindows && "acl" in views) {
            val process = ProcessBuilder("icacls", dir.absolutePath, "/grant", "*S-1-1-0:(OI)(CI)(R)")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
            assertEquals("icacls falhou em $dir: $output", 0, process.waitFor())
        }

        val vault = KeyVault(dir)
        val register = File(dir, KeyVault.REGISTER_FILE)
        val backup = File(dir, KeyVault.REGISTER_BACKUP_FILE)

        // 1ª gravação: cria registro.csv com 0600 (POSIX) ou ACL owner-only com DELETE (Windows).
        vault.record("COD-1", "lic-1", "tok.1.sig", cliente = "Um", emitidoEm = Instant.parse("2026-12-28T12:00:00Z"))
        assertTrue(register.isFile)
        val afterFirst = register.readBytes()
        assertRestrictedRegisterFile(register)

        // 2ª gravação: cria registro.csv.bak também restrito contendo o estado anterior.
        vault.record("COD-2", "lic-2", "tok.2.sig", cliente = "Dois", emitidoEm = Instant.parse("2026-12-28T12:01:00Z"))
        assertTrue(backup.isFile)
        assertArrayEquals(afterFirst, backup.readBytes())
        assertRestrictedRegisterFile(register)
        assertRestrictedRegisterFile(backup)

        // registro.csv preexistente: preserva conteúdo e permissões existentes sem recriar.
        val existingDir = File(tempFolder.root, "cofre-reg-preexistente").apply { mkdirs() }
        val existingRegister = File(existingDir, KeyVault.REGISTER_FILE)
        val existingBytes = "\uFEFF${KeyVault.CSV_HEADER}\n2026-12-27T10:00:00Z,Antigo,COD-0,lic-0,tok.0.sig,permanente,\n"
            .toByteArray(Charsets.UTF_8)
        existingRegister.writeBytes(existingBytes)
        val posixBefore = if ("posix" in views) {
            Files.setPosixFilePermissions(existingRegister.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            PosixFilePermissions.toString(
                Files.getFileAttributeView(existingRegister.toPath(), PosixFileAttributeView::class.java)
                    .readAttributes().permissions(),
            )
        } else {
            null
        }
        val aclBefore = if ("posix" !in views && isWindows && "acl" in views) {
            val process = ProcessBuilder("icacls", existingRegister.absolutePath, "/grant", "*S-1-1-0:(R)")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
            assertEquals("icacls falhou em $existingRegister: $output", 0, process.waitFor())
            Files.getFileAttributeView(existingRegister.toPath(), AclFileAttributeView::class.java).acl.toList()
        } else {
            null
        }

        KeyVault(existingDir).record("COD-N", "lic-n", "tok.n.sig", cliente = "Novo", emitidoEm = Instant.parse("2026-12-28T12:02:00Z"))
        val updatedBytes = existingRegister.readBytes()
        assertTrue(updatedBytes.size > existingBytes.size)
        assertArrayEquals(existingBytes, updatedBytes.copyOfRange(0, existingBytes.size))
        assertArrayEquals(existingBytes, File(existingDir, KeyVault.REGISTER_BACKUP_FILE).readBytes())
        assertRestrictedRegisterFile(File(existingDir, KeyVault.REGISTER_BACKUP_FILE))
        if (posixBefore != null) {
            val posixAfter = PosixFilePermissions.toString(
                Files.getFileAttributeView(existingRegister.toPath(), PosixFileAttributeView::class.java)
                    .readAttributes().permissions(),
            )
            assertEquals("registro.csv preexistente não deve ter permissão alterada", posixBefore, posixAfter)
        }
        if (aclBefore != null) {
            val aclAfter = Files.getFileAttributeView(existingRegister.toPath(), AclFileAttributeView::class.java).acl
            assertEquals("registro.csv preexistente não deve ter ACL alterada", aclBefore, aclAfter)
        }
    }

    private fun assertRestrictedRegisterFile(file: File) {
        val views = file.toPath().fileSystem.supportedFileAttributeViews()
        if ("posix" in views) {
            val perms = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java)
                ?.readAttributes()?.permissions()
            assertEquals("rw-------", PosixFilePermissions.toString(perms))
        } else if (System.getProperty("os.name").startsWith("Windows") && "acl" in views) {
            val allPerms = EnumSet.allOf(AclEntryPermission::class.java)
            val view = Files.getFileAttributeView(file.toPath(), AclFileAttributeView::class.java)
            val currentUser = System.getProperty("user.name")?.takeIf { it.isNotBlank() }?.let {
                try {
                    file.toPath().fileSystem.userPrincipalLookupService.lookupPrincipalByName(it)
                } catch (_: UserPrincipalNotFoundException) {
                    null
                }
            }
            val allowed = setOfNotNull(view.owner, currentUser)
            assertTrue("ACL de ${file.name} não pode ficar vazia", view.acl.isNotEmpty())
            assertTrue(
                "ACL de ${file.name} só pode permitir owner/usuário corrente com controle total: ${view.acl}",
                view.acl.all {
                    it.type() == AclEntryType.ALLOW &&
                        it.principal() in allowed &&
                        it.permissions().containsAll(allPerms)
                },
            )
        }
    }

    @Test
    fun cli_treatsEverythingAfterDoubleDashAsPositional() {
        val dir = File(tempFolder.root, "cofre-cli-double-dash")
        KeyVault(dir).create("bf-venda-dd")
        val formatted = DeviceCode.format(DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app"))

        // `--revisor` após `--` vira argumento posicional inválido, nunca gera token universal de 12 meses.
        val outRev = ByteArrayOutputStream()
        val errRev = ByteArrayOutputStream()
        val codeRev = runCli(
            args = arrayOf("gerar", "--pasta", dir.absolutePath, "--", "--revisor"),
            out = PrintStream(outRev, true, Charsets.UTF_8),
            err = PrintStream(errRev, true, Charsets.UTF_8),
        )
        assertEquals(2, codeRev)
        assertEquals("", outRev.toString(Charsets.UTF_8))
        assertTrue(errRev.toString(Charsets.UTF_8).contains("Código do aparelho inválido"))
        assertFalse(File(dir, KeyVault.REGISTER_FILE).exists())

        // `--cliente` antes de `--` continua funcionando quando o código vem depois de `--`.
        val outOk = ByteArrayOutputStream()
        val errOk = ByteArrayOutputStream()
        val codeOk = runCli(
            args = arrayOf("gerar", "--cliente", "Salão DD", "--pasta", dir.absolutePath, "--", formatted),
            out = PrintStream(outOk, true, Charsets.UTF_8),
            err = PrintStream(errOk, true, Charsets.UTF_8),
        )
        assertEquals(errOk.toString(Charsets.UTF_8), 0, codeOk)
        assertEquals(3, outOk.toString(Charsets.UTF_8).trim().split('.').size)

        // `--teste` depois de `--` não liga modo de teste: emite lifetime.
        val outPerm = ByteArrayOutputStream()
        val codePerm = runCli(
            args = arrayOf("gerar", "--pasta", dir.absolutePath, "--", "--teste", formatted),
            out = PrintStream(outPerm, true, Charsets.UTF_8),
            err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
        )
        assertEquals(0, codePerm)
        val claims = SimpleJson.parseObject(
            String(Base64.getUrlDecoder().decode(outPerm.toString(Charsets.UTF_8).trim().split('.')[1]), Charsets.UTF_8),
        )
        assertEquals("lifetime", claims["plan"])
    }

    @Test
    fun cli_rejectsDuplicateFlags() {
        val dir = File(tempFolder.root, "cofre-cli-dup")
        KeyVault(dir).create("bf-venda-dup")
        val formatted = DeviceCode.format(UUID(1L, 2L))
        val duplicates = listOf(
            arrayOf("gerar", formatted, "--pasta", dir.absolutePath, "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--pasta", dir.absolutePath, "--pasta=${dir.absolutePath}"),
            arrayOf("gerar", formatted, "--cliente", "A", "--cliente", "B", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--cliente=", "--cliente=B", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--meses", "1", "--meses", "6", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--meses", "1", "--meses=3", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--teste", "--dias", "7", "--dias=3", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--teste", "--teste", "--pasta", dir.absolutePath),
            arrayOf("gerar", "--revisor", "--revisor", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--meses", "1", "--do-zero", "--do-zero", "--pasta", dir.absolutePath),
            arrayOf("gerar", formatted, "--meses", "1", "--consultar", "--consultar", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--primeira", "--primeira", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--saida", "a.json", "--saida=b.json", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--apk", "a", "--apk", "b", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--metadata", "a", "--metadata=b", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--url", "https://a", "--url=https://b", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--anterior", "a", "--anterior=b", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--canal", "a", "--canal=b", "--pasta", dir.absolutePath),
            arrayOf("atualizacao-manifesto", "--chave-publica", "a", "--chave-publica=b", "--pasta", dir.absolutePath),
        )
        for (cmd in duplicates) {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val code = runCli(
                args = cmd,
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
            )
            assertEquals("esperava recusa para flag duplicada em ${cmd.joinToString(" ")}", 1, code)
            assertEquals("", out.toString(Charsets.UTF_8))
            assertTrue("mensagem esperada de duplicação: ${err.toString(Charsets.UTF_8)}", err.toString(Charsets.UTF_8).contains("mais de uma vez"))
        }
        assertFalse("nenhum registro deve ser criado", File(dir, KeyVault.REGISTER_FILE).exists())
    }

    @Test
    fun cli_unexpectedExceptionPrintsGenericMessageWithoutLeakingClassOrPath() {
        val secretFile = File(tempFolder.root, "caminho-secreto-cliente.txt").apply {
            writeText("nao-e-pasta", Charsets.UTF_8)
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("nova-chave", "bf-erro-io", "--pasta", secretFile.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
        )
        assertEquals(1, code)
        assertEquals("", out.toString(Charsets.UTF_8))
        val errText = err.toString(Charsets.UTF_8)
        assertEquals("Não foi possível acessar ou gravar o arquivo ou pasta informado.", errText.trim())
        assertFalse("não pode vazar nome de classe Java: $errText", errText.contains("FileAlreadyExistsException"))
        assertFalse("não pode vazar caminho/mensagem crua: $errText", errText.contains("caminho-secreto-cliente"))
    }

    /** Lê o CSV como o Excel lê: aspas duplas protegem vírgulas e quebras; "" é uma aspa; BOM é ignorado. */
    private fun readCsv(file: File): List<List<String>> {
        val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == ',' -> { row.add(cell.toString()); cell.clear() }
                !quoted && ch == '\n' -> { row.add(cell.toString()); cell.clear(); rows.add(row); row = mutableListOf() }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows
    }

    private fun assertPrivateMaterialAbsent(output: String, pkBytes: ByteArray, scalarHex: String) {
        assertFalse(output.contains(Base64.getEncoder().encodeToString(pkBytes)))
        assertFalse(output.contains(Base64.getUrlEncoder().withoutPadding().encodeToString(pkBytes)))
        assertFalse(output.contains(pkBytes.joinToString("") { "%02x".format(it) }, ignoreCase = true))
        assertFalse(output.contains(scalarHex, ignoreCase = true))
        assertFalse(output.contains(String(pkBytes, Charsets.ISO_8859_1)))
    }

    private fun createNtfsJunction(junction: Path, target: Path) {
        val process = ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals("mklink /J falhou ($junction -> $target): $output", 0, process.waitFor())
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
