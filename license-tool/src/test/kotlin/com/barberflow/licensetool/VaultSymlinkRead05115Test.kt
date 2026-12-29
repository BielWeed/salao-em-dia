package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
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

class VaultSymlinkRead05115Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-19T15:30:00Z")
    private val deviceA: UUID = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val formattedDeviceA: String = DeviceCode.format(deviceA)
    private val paidUnreadableMessage = "Nao consegui ler o registro de vendas. Feche o Excel e tente de novo."

    @Test
    fun registerCsv_symlinkToValidFileIsUnreadableInPaidHistoryTrialHistoryAndCliConsultar() {
        val dir = File(tempFolder.root, "cofre-csv-symlink")
        val vault = KeyVault(dir)
        vault.create("bf-sym-csv")
        val (kid, privateKey) = vault.load()
        val issuer = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow })
        val paid = issuer.issuePaid(deviceA, months = 1)
        val trial = issuer.issueTrial(deviceA, days = 7)

        val targetDir = File(tempFolder.root, "alvo-csv-externo").apply { mkdirs() }
        val target = File(targetDir, "alvo-registro.csv")
        val targetBytes = buildString {
            append('\uFEFF')
            append(KeyVault.CSV_HEADER)
            append('\n')
            append("2026-12-19T15:30:00Z,Alvo,$formattedDeviceA,lic-p,${paid.token},${KeyVault.TYPE_MONTHLY},${paid.expiresAt}\n")
            append("2026-12-19T15:30:00Z,Alvo,$formattedDeviceA,lic-t,${trial.token},${KeyVault.TYPE_TRIAL},${trial.expiresAt}\n")
        }.toByteArray(Charsets.UTF_8)
        target.writeBytes(targetBytes)

        val registerPath = File(dir, KeyVault.REGISTER_FILE).toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(registerPath, target.toPath()))
        try {
            var scannedTokens = 0
            val scanOutcome = RegisterCsvReader.scanTokens(
                file = registerPath,
                failOnLongLine = true,
                failOnOversizedToken = true,
            ) {
                scannedTokens++
            }
            assertEquals(RegisterCsvReader.ScanOutcome.Unreadable, scanOutcome)
            assertEquals("não deve ler nenhum token do arquivo-alvo", 0, scannedTokens)
            assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(registerPath, deviceA))
            assertEquals(PaidHistory.Unreadable, vault.paidHistory(deviceA))
            assertEquals(TrialHistory.Unknown, TrialRegisterReader.read(registerPath, deviceA))
            assertEquals(TrialHistory.Unknown, vault.previousTrials(deviceA))

            val consultOut = ByteArrayOutputStream()
            val consultErr = ByteArrayOutputStream()
            val consultCode = runCli(
                args = arrayOf("gerar", "--meses", "1", "--consultar", formattedDeviceA, "--pasta", dir.absolutePath),
                out = PrintStream(consultOut, true, Charsets.UTF_8),
                err = PrintStream(consultErr, true, Charsets.UTF_8),
                clock = { fixedNow },
            )
            assertEquals(1, consultCode)
            assertEquals("", consultOut.toString(Charsets.UTF_8))
            assertEquals(paidUnreadableMessage, consultErr.toString(Charsets.UTF_8).trim())

            val genOut = ByteArrayOutputStream()
            val genErr = ByteArrayOutputStream()
            val genCode = runCli(
                args = arrayOf("gerar", "--meses", "1", formattedDeviceA, "--pasta", dir.absolutePath),
                out = PrintStream(genOut, true, Charsets.UTF_8),
                err = PrintStream(genErr, true, Charsets.UTF_8),
                clock = { fixedNow },
            )
            assertEquals(1, genCode)
            assertEquals("", genOut.toString(Charsets.UTF_8))
            assertEquals(paidUnreadableMessage, genErr.toString(Charsets.UTF_8).trim())
            assertTrue(Files.isSymbolicLink(registerPath))
            assertArrayEquals(targetBytes, target.readBytes())
        } finally {
            Files.deleteIfExists(registerPath)
        }
    }

    @Test
    fun registerCsv_brokenSymlinkIsUnreadableNotMissing() {
        val dir = File(tempFolder.root, "cofre-csv-symlink-quebrado")
        val vault = KeyVault(dir)
        vault.create("bf-sym-csv-broken")
        val registerPath = File(dir, KeyVault.REGISTER_FILE).toPath()
        val missingTarget = File(tempFolder.root, "inexistente-alvo.csv").toPath()

        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(registerPath, missingTarget))
        try {
            assertEquals(
                RegisterCsvReader.ScanOutcome.Unreadable,
                RegisterCsvReader.scanTokens(registerPath, failOnLongLine = true, failOnOversizedToken = true) {},
            )
            assertEquals(PaidHistory.Unreadable, vault.paidHistory(deviceA))
            assertEquals(TrialHistory.Unknown, vault.previousTrials(deviceA))

            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val code = runCli(
                args = arrayOf("gerar", "--meses", "1", "--consultar", formattedDeviceA, "--pasta", dir.absolutePath),
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(err, true, Charsets.UTF_8),
                clock = { fixedNow },
            )
            assertEquals(1, code)
            assertEquals("", out.toString(Charsets.UTF_8))
            assertEquals(paidUnreadableMessage, err.toString(Charsets.UTF_8).trim())
        } finally {
            Files.deleteIfExists(registerPath)
        }
    }

    @Test
    fun registerCsv_directoryIsUnreadableNotMissing() {
        val dir = File(tempFolder.root, "cofre-csv-dir")
        val vault = KeyVault(dir)
        vault.create("bf-dir-csv")
        val registerDir = File(dir, KeyVault.REGISTER_FILE).apply { mkdirs() }
        val registerPath = registerDir.toPath()

        var scannedTokens = 0
        assertEquals(
            RegisterCsvReader.ScanOutcome.Unreadable,
            RegisterCsvReader.scanTokens(registerPath, failOnLongLine = true, failOnOversizedToken = true) {
                scannedTokens++
            },
        )
        assertEquals(0, scannedTokens)
        assertEquals(PaidHistory.Unreadable, vault.paidHistory(deviceA))
        assertEquals(TrialHistory.Unknown, vault.previousTrials(deviceA))

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", "--meses", "1", "--consultar", formattedDeviceA, "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, code)
        assertEquals("", out.toString(Charsets.UTF_8))
        assertEquals(paidUnreadableMessage, err.toString(Charsets.UTF_8).trim())
    }

    @Test
    fun keyVault_loadRefusesSymbolicLinkKidAndPrivateKey() {
        val originDir = File(tempFolder.root, "cofre-origem-kv")
        KeyVault(originDir).create("bf-origem-kv")
        val originKid = File(originDir, KeyVault.KID_FILE).toPath()
        val originPk = File(originDir, KeyVault.PRIVATE_KEY_FILE).toPath()
        val originKidBytes = Files.readAllBytes(originKid)
        val originPkBytes = Files.readAllBytes(originPk)

        // Caso A: .pk8 real + .kid symlink válido para outro cofre.
        val kidLinkDir = File(tempFolder.root, "cofre-kid-link").apply { mkdirs() }
        Files.write(File(kidLinkDir, KeyVault.PRIVATE_KEY_FILE).toPath(), originPkBytes)
        val kidLinkPath = File(kidLinkDir, KeyVault.KID_FILE).toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(kidLinkPath, originKid))
        try {
            val err = assertThrows(IllegalStateException::class.java) { KeyVault(kidLinkDir).load() }
            assertSymlinkError(err, KeyVault.KID_FILE, "cofre-origem-kv")
        } finally {
            Files.deleteIfExists(kidLinkPath)
        }

        // Caso B: .kid real + .pk8 symlink válido para outro cofre + recusa pela CLI.
        val pkLinkDir = File(tempFolder.root, "cofre-pk-link").apply { mkdirs() }
        Files.write(File(pkLinkDir, KeyVault.KID_FILE).toPath(), originKidBytes)
        val pkLinkPath = File(pkLinkDir, KeyVault.PRIVATE_KEY_FILE).toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(pkLinkPath, originPk))
        try {
            val err = assertThrows(IllegalStateException::class.java) { KeyVault(pkLinkDir).load() }
            assertSymlinkError(err, KeyVault.PRIVATE_KEY_FILE, "cofre-origem-kv")

            val out = ByteArrayOutputStream()
            val cliErr = ByteArrayOutputStream()
            val code = runCli(
                args = arrayOf("gerar", formattedDeviceA, "--pasta", pkLinkDir.absolutePath),
                out = PrintStream(out, true, Charsets.UTF_8),
                err = PrintStream(cliErr, true, Charsets.UTF_8),
            )
            assertEquals(1, code)
            assertEquals("", out.toString(Charsets.UTF_8))
            val errText = cliErr.toString(Charsets.UTF_8)
            assertTrue("CLI deve citar link simbólico: $errText", errText.contains("link simbólico"))
            assertTrue("CLI deve citar ${KeyVault.PRIVATE_KEY_FILE}: $errText", errText.contains(KeyVault.PRIVATE_KEY_FILE))
            assertFalse("CLI não deve vazar origem: $errText", errText.contains("cofre-origem-kv"))
        } finally {
            Files.deleteIfExists(pkLinkPath)
        }

        // Caso C: .kid symlink quebrado com .pk8 real.
        val brokenKidDir = File(tempFolder.root, "cofre-kid-broken").apply { mkdirs() }
        Files.write(File(brokenKidDir, KeyVault.PRIVATE_KEY_FILE).toPath(), originPkBytes)
        val brokenKidLink = File(brokenKidDir, KeyVault.KID_FILE).toPath()
        val missingKidTarget = File(tempFolder.root, "ausente.kid").toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(brokenKidLink, missingKidTarget))
        try {
            val err = assertThrows(IllegalStateException::class.java) { KeyVault(brokenKidDir).load() }
            assertSymlinkError(err, KeyVault.KID_FILE, "ausente.kid")
            assertFalse("não pode mascarar como ausente: ${err.message}", err.message!!.contains("não foi encontrada"))
        } finally {
            Files.deleteIfExists(brokenKidLink)
        }

        // Caso D: .pk8 symlink quebrado com .kid real e Caso E: com .kid ausente.
        val brokenPkDir = File(tempFolder.root, "cofre-pk-broken").apply { mkdirs() }
        val brokenPkKid = File(brokenPkDir, KeyVault.KID_FILE).toPath()
        Files.write(brokenPkKid, originKidBytes)
        val brokenPkLink = File(brokenPkDir, KeyVault.PRIVATE_KEY_FILE).toPath()
        val missingPkTarget = File(tempFolder.root, "ausente.pk8").toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(brokenPkLink, missingPkTarget))
        try {
            val errWithKid = assertThrows(IllegalStateException::class.java) { KeyVault(brokenPkDir).load() }
            assertSymlinkError(errWithKid, KeyVault.PRIVATE_KEY_FILE, "ausente.pk8")
            assertFalse("não pode mascarar como ausente: ${errWithKid.message}", errWithKid.message!!.contains("não foi encontrada"))

            Files.delete(brokenPkKid)
            val errWithoutKid = assertThrows(IllegalStateException::class.java) { KeyVault(brokenPkDir).load() }
            assertSymlinkError(errWithoutKid, KeyVault.PRIVATE_KEY_FILE, "ausente.pk8")
            assertFalse("não pode mascarar como ausente: ${errWithoutKid.message}", errWithoutKid.message!!.contains("não foi encontrada"))
        } finally {
            Files.deleteIfExists(brokenPkLink)
        }
    }

    @Test
    fun updateKeyVault_loadRefusesSymbolicLinkPrivateAndPublicKeys() {
        val originDir = File(tempFolder.root, "upd-origem")
        val originVault = UpdateKeyVault(originDir)
        originVault.create()
        val originPk = File(originDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath()
        val originPub = File(originDir, UpdateKeyVault.PUBLIC_KEY_FILE).toPath()
        val originPkBytes = Files.readAllBytes(originPk)
        val originPubBytes = Files.readAllBytes(originPub)

        // Caso A: .pk8 symlink válido para outro cofre (com .pub real formando par válido).
        val pkLinkDir = File(tempFolder.root, "upd-pk-link").apply { mkdirs() }
        Files.write(File(pkLinkDir, UpdateKeyVault.PUBLIC_KEY_FILE).toPath(), originPubBytes)
        val pkLinkPath = File(pkLinkDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(pkLinkPath, originPk))
        try {
            val pkErr = assertThrows(IllegalStateException::class.java) { UpdateKeyVault(pkLinkDir).loadPrivateKey() }
            assertSymlinkError(pkErr, UpdateKeyVault.PRIVATE_KEY_FILE, "upd-origem")
            val pubErr = assertThrows(IllegalStateException::class.java) { UpdateKeyVault(pkLinkDir).loadPublicKey() }
            assertSymlinkError(pubErr, UpdateKeyVault.PRIVATE_KEY_FILE, "upd-origem")
        } finally {
            Files.deleteIfExists(pkLinkPath)
        }

        // Caso B: .pk8 symlink quebrado.
        val brokenPkDir = File(tempFolder.root, "upd-pk-broken").apply { mkdirs() }
        val brokenPkLink = File(brokenPkDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath()
        val missingPkTarget = File(tempFolder.root, "upd-ausente.pk8").toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(brokenPkLink, missingPkTarget))
        try {
            val err = assertThrows(IllegalStateException::class.java) { UpdateKeyVault(brokenPkDir).loadPrivateKey() }
            assertSymlinkError(err, UpdateKeyVault.PRIVATE_KEY_FILE, "upd-ausente.pk8")
            assertFalse("não pode mascarar como ausente: ${err.message}", err.message!!.contains("não foi encontrada"))
        } finally {
            Files.deleteIfExists(brokenPkLink)
        }

        // Caso C: .pub symlink válido para outro cofre (com .pk8 real formando par válido).
        val pubLinkDir = File(tempFolder.root, "upd-pub-link").apply { mkdirs() }
        Files.write(File(pubLinkDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath(), originPkBytes)
        val pubLinkPath = File(pubLinkDir, UpdateKeyVault.PUBLIC_KEY_FILE).toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(pubLinkPath, originPub))
        try {
            val vault = UpdateKeyVault(pubLinkDir)
            val privateKey = vault.loadPrivateKey()
            val errWithKey = assertThrows(IllegalStateException::class.java) { vault.loadPublicKey(privateKey) }
            assertSymlinkError(errWithKey, UpdateKeyVault.PUBLIC_KEY_FILE, "upd-origem")
            val errDirect = assertThrows(IllegalStateException::class.java) { vault.loadPublicKey() }
            assertSymlinkError(errDirect, UpdateKeyVault.PUBLIC_KEY_FILE, "upd-origem")
        } finally {
            Files.deleteIfExists(pubLinkPath)
        }

        // Caso D: .pub symlink quebrado.
        val brokenPubDir = File(tempFolder.root, "upd-pub-broken").apply { mkdirs() }
        Files.write(File(brokenPubDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath(), originPkBytes)
        val brokenPubLink = File(brokenPubDir, UpdateKeyVault.PUBLIC_KEY_FILE).toPath()
        val missingPubTarget = File(tempFolder.root, "upd-ausente.pub").toPath()
        Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(brokenPubLink, missingPubTarget))
        try {
            val vault = UpdateKeyVault(brokenPubDir)
            val privateKey = vault.loadPrivateKey()
            val err = assertThrows(IllegalStateException::class.java) { vault.loadPublicKey(privateKey) }
            assertSymlinkError(err, UpdateKeyVault.PUBLIC_KEY_FILE, "upd-ausente.pub")
            assertFalse("não pode mascarar como ausente: ${err.message}", err.message!!.contains("não foi encontrada"))
        } finally {
            Files.deleteIfExists(brokenPubLink)
        }
    }

    @Test
    fun vaultFileSecurity_readAndOpenRegularNoFollowHandleMissingDirectoryAndSizeLimit() {
        val missing = File(tempFolder.root, "nao-existe.bin").toPath()
        val dir = File(tempFolder.root, "pasta-como-arquivo").apply { mkdirs() }.toPath()
        val empty = File(tempFolder.root, "vazio.bin").apply { writeBytes(ByteArray(0)) }.toPath()
        val exact = File(tempFolder.root, "exato.bin").apply { writeBytes("12345678".toByteArray(Charsets.UTF_8)) }.toPath()
        val tooBig = File(tempFolder.root, "maior.bin").apply { writeBytes("123456789".toByteArray(Charsets.UTF_8)) }.toPath()

        assertEquals(RegularFileReadResult.Missing, VaultFileSecurity.readRegularFileBytesNoFollow(missing, 8L))
        assertEquals(RegularFileReadResult.NotRegular, VaultFileSecurity.readRegularFileBytesNoFollow(dir, 8L))
        assertEquals(RegularFileReadResult.TooLarge, VaultFileSecurity.readRegularFileBytesNoFollow(tooBig, 8L))

        val emptyRes = VaultFileSecurity.readRegularFileBytesNoFollow(empty, 8L)
        assertTrue(emptyRes is RegularFileReadResult.Ok)
        assertEquals(0, (emptyRes as RegularFileReadResult.Ok).bytes.size)

        val exactRes = VaultFileSecurity.readRegularFileBytesNoFollow(exact, 8L)
        assertTrue(exactRes is RegularFileReadResult.Ok)
        assertArrayEquals("12345678".toByteArray(Charsets.UTF_8), (exactRes as RegularFileReadResult.Ok).bytes)

        assertEquals(RegularFileOpenResult.Missing, VaultFileSecurity.openRegularFileNoFollow(missing, 8L))
        assertEquals(RegularFileOpenResult.NotRegular, VaultFileSecurity.openRegularFileNoFollow(dir, 8L))
        assertEquals(RegularFileOpenResult.TooLarge, VaultFileSecurity.openRegularFileNoFollow(tooBig, 8L))

        val opened = VaultFileSecurity.openRegularFileNoFollow(exact, 8L)
        assertTrue(opened is RegularFileOpenResult.Opened)
        val buf = ByteBuffer.allocate(16)
        (opened as RegularFileOpenResult.Opened).channel.use { ch ->
            while (buf.hasRemaining() && ch.read(buf) != -1) {
                // Lê até EOF para não depender de leitura única.
            }
        }
        buf.flip()
        val readBytes = ByteArray(buf.remaining())
        buf.get(readBytes)
        assertArrayEquals("12345678".toByteArray(Charsets.UTF_8), readBytes)
    }

    @Test
    fun registerCsv_andVaultLoad_windowsNtfsJunctionRefused() {
        Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val targetDir = File(tempFolder.root, "junction-alvo").apply { mkdirs() }
        val sentinel = File(targetDir, "intacto.txt").apply { writeText("ok", Charsets.UTF_8) }

        val dir = File(tempFolder.root, "cofre-junction").apply { mkdirs() }
        val csvJunction = File(dir, KeyVault.REGISTER_FILE).toPath()
        createNtfsJunction(csvJunction, targetDir.toPath())
        try {
            assertEquals(
                RegisterCsvReader.ScanOutcome.Unreadable,
                RegisterCsvReader.scanTokens(csvJunction, failOnLongLine = true, failOnOversizedToken = true) {},
            )
            assertEquals(PaidHistory.Unreadable, KeyVault(dir).paidHistory(deviceA))
        } finally {
            Files.deleteIfExists(csvJunction)
        }

        val originDir = File(tempFolder.root, "cofre-junction-origem")
        KeyVault(originDir).create("bf-junc-orig")
        val kidJuncDir = File(tempFolder.root, "cofre-kid-junction").apply { mkdirs() }
        Files.copy(File(originDir, KeyVault.PRIVATE_KEY_FILE).toPath(), File(kidJuncDir, KeyVault.PRIVATE_KEY_FILE).toPath())
        val kidJunction = File(kidJuncDir, KeyVault.KID_FILE).toPath()
        createNtfsJunction(kidJunction, targetDir.toPath())
        try {
            val err = assertThrows(IllegalStateException::class.java) { KeyVault(kidJuncDir).load() }
            assertTrue("erro inesperado para junction em .kid: ${err.message}", err.message!!.contains("vazio ou inválido"))
            assertFalse("erro não deve vazar alvo da junction: ${err.message}", err.message!!.contains("junction-alvo"))
        } finally {
            Files.deleteIfExists(kidJunction)
        }

        val pkJuncDir = File(tempFolder.root, "cofre-pk-junction").apply { mkdirs() }
        Files.copy(File(originDir, KeyVault.KID_FILE).toPath(), File(pkJuncDir, KeyVault.KID_FILE).toPath())
        val pkJunction = File(pkJuncDir, KeyVault.PRIVATE_KEY_FILE).toPath()
        createNtfsJunction(pkJunction, targetDir.toPath())
        try {
            val err = assertThrows(IllegalStateException::class.java) { KeyVault(pkJuncDir).load() }
            assertTrue("erro inesperado para junction em .pk8: ${err.message}", err.message!!.contains("Não foi possível ler a chave de venda"))
            assertFalse("erro não deve vazar alvo da junction: ${err.message}", err.message!!.contains("junction-alvo"))
        } finally {
            Files.deleteIfExists(pkJunction)
        }

        val updOriginDir = File(tempFolder.root, "upd-junction-origem")
        UpdateKeyVault(updOriginDir).create()
        val updPkJuncDir = File(tempFolder.root, "upd-pk-junction").apply { mkdirs() }
        val updPkJunction = File(updPkJuncDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath()
        createNtfsJunction(updPkJunction, targetDir.toPath())
        try {
            val err = assertThrows(IllegalStateException::class.java) { UpdateKeyVault(updPkJuncDir).loadPrivateKey() }
            assertTrue("erro inesperado para junction em upd .pk8: ${err.message}", err.message!!.contains("Não foi possível ler a chave de atualização"))
            assertFalse("erro não deve vazar alvo da junction: ${err.message}", err.message!!.contains("junction-alvo"))
        } finally {
            Files.deleteIfExists(updPkJunction)
        }

        val updPubJuncDir = File(tempFolder.root, "upd-pub-junction").apply { mkdirs() }
        Files.copy(
            File(updOriginDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath(),
            File(updPubJuncDir, UpdateKeyVault.PRIVATE_KEY_FILE).toPath(),
        )
        val updPubJunction = File(updPubJuncDir, UpdateKeyVault.PUBLIC_KEY_FILE).toPath()
        createNtfsJunction(updPubJunction, targetDir.toPath())
        try {
            val vault = UpdateKeyVault(updPubJuncDir)
            val err = assertThrows(IllegalStateException::class.java) { vault.loadPublicKey(vault.loadPrivateKey()) }
            assertTrue("erro inesperado para junction em upd .pub: ${err.message}", err.message!!.contains("Não foi possível ler a chave pública de atualização"))
            assertFalse("erro não deve vazar alvo da junction: ${err.message}", err.message!!.contains("junction-alvo"))
        } finally {
            Files.deleteIfExists(updPubJunction)
        }

        assertEquals("ok", sentinel.readText(Charsets.UTF_8))
    }

    @Test
    fun keyVault_updateKeyVault_andConsultar_regularFilesStillWork() {
        val dir = File(tempFolder.root, "cofre-regular-ok")
        val vault = KeyVault(dir)
        vault.create("bf-reg-ok")
        val (kid, privateKey) = vault.load()
        assertEquals("bf-reg-ok", kid)

        val paid = ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow }).issuePaid(deviceA, months = 1)
        vault.record(
            deviceCode = formattedDeviceA,
            licenseId = "lic-reg-1",
            token = paid.token,
            cliente = "Salao Regular",
            tipo = KeyVault.TYPE_MONTHLY,
            vence = paid.expiresAt.toString(),
            emitidoEm = paid.issuedAt,
        )

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf("gerar", "--meses", "1", "--consultar", formattedDeviceA, "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(err.toString(Charsets.UTF_8), 0, code)
        assertEquals(listOf("ATE=19/01/2027", "NOVO=19/02/2027"), out.toString(Charsets.UTF_8).trim().lines())

        val updDir = File(tempFolder.root, "upd-regular-ok")
        val updVault = UpdateKeyVault(updDir)
        val expectedPub = updVault.create()
        assertEquals(expectedPub, Base64.getEncoder().encodeToString(updVault.loadPublicKey().encoded))
    }

    private fun assertSymlinkError(err: Throwable, expectedFileName: String, forbiddenTargetFragment: String) {
        val msg = err.message.orEmpty()
        assertTrue("erro deve citar link simbólico: $msg", msg.contains("link simbólico"))
        assertTrue("erro deve citar $expectedFileName: $msg", msg.contains(expectedFileName))
        assertFalse("erro não pode vazar destino ($forbiddenTargetFragment): $msg", msg.contains(forbiddenTargetFragment))
    }

    private fun createNtfsJunction(junction: Path, target: Path) {
        val process = ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals("mklink /J falhou ($junction -> $target): $output", 0, process.waitFor())
    }

    private fun tryCreateSymbolicLink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: FileSystemException) {
        false
    }
}
