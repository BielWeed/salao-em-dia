package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import com.sun.nio.file.ExtendedOpenOption
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipalNotFoundException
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

class LicenseToolHardening0595Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-27T15:00:00Z")
    private val releaseUrl = "https://github.com/BielWeed/salao-em-dia/releases/download/v0.5.95/android-app-release.apk"
    private val deviceId: UUID = UUID.fromString("10000000-0000-4000-8000-000000000595")
    private val deviceCode: String = DeviceCode.format(deviceId)

    private fun writeAgpMetadata(
        file: File,
        applicationId: String,
        versionCode: Int = 99,
        versionName: String = "0.5.95",
        outputFile: String = "android-app-release.apk",
    ): File {
        file.writeText(
            """
            {
              "version": 3,
              "artifactType": { "type": "APK", "kind": "Directory" },
              "applicationId": "$applicationId",
              "variantName": "release",
              "elements": [
                {
                  "type": "SINGLE",
                  "filters": [],
                  "attributes": [],
                  "versionCode": $versionCode,
                  "versionName": "$versionName",
                  "outputFile": "$outputFile"
                }
              ],
              "elementType": "File"
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        return file
    }

    @Test
    fun updateManifest_expectedPackageRejectsOtherAppBeforeLoadingPrivateKeyAndAcceptsSalao() {
        val emptyVaultDir = File(tempFolder.root, "cofre-vazio-pkg")
        val releaseDir = File(tempFolder.root, "release-pkg").apply { mkdirs() }
        val apk = File(releaseDir, "android-app-release.apk").apply {
            writeBytes("fake-apk-0595".toByteArray(Charsets.UTF_8))
        }
        val otherMeta = writeAgpMetadata(
            File(releaseDir, "output-metadata.json"),
            applicationId = "com.barberflow.app",
        )
        val outManifest = File(tempFolder.root, "manifest-recusado.json")

        // Publisher recusa com.barberflow.app ANTES de carregar chave-atualizacao.pk8.
        val publisherErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestPublisher(UpdateKeyVault(emptyVaultDir), clock = { fixedNow }).publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = otherMeta,
                    downloadUrl = releaseUrl,
                    outputFile = outManifest,
                    firstPublication = true,
                    expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
                ),
            )
        }
        assertTrue(publisherErr.message!!.contains("com.barberflow.app"))
        assertTrue(publisherErr.message!!.contains(UpdateManifestPublisher.SALAO_PACKAGE_NAME))
        assertFalse(publisherErr.message!!.contains(UpdateKeyVault.PRIVATE_KEY_FILE))
        assertFalse(outManifest.exists())

        // expectedPackageName em branco também é recusado antes de assinar.
        val blankErr = assertThrows(IllegalArgumentException::class.java) {
            UpdateManifestPublisher(UpdateKeyVault(emptyVaultDir), clock = { fixedNow }).publish(
                UpdateManifestRequest(
                    apkFile = apk,
                    metadataFile = otherMeta,
                    downloadUrl = releaseUrl,
                    outputFile = outManifest,
                    firstPublication = true,
                    expectedPackageName = "   ",
                ),
            )
        }
        assertTrue(blankErr.message!!.contains("pacote esperado"))
        assertFalse(outManifest.exists())

        // CLI impõe com.salaoemdia.app e recusa com.barberflow.app mesmo com cofre vazio.
        val cliOut = ByteArrayOutputStream()
        val cliErr = ByteArrayOutputStream()
        val badExit = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", otherMeta.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", outManifest.absolutePath,
                "--pasta", emptyVaultDir.absolutePath,
            ),
            out = PrintStream(cliOut, true, Charsets.UTF_8),
            err = PrintStream(cliErr, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(1, badExit)
        assertEquals("", cliOut.toString(Charsets.UTF_8))
        val badErrText = cliErr.toString(Charsets.UTF_8)
        assertTrue(badErrText.contains("com.barberflow.app"))
        assertTrue(badErrText.contains(UpdateManifestPublisher.SALAO_PACKAGE_NAME))
        assertFalse(badErrText.contains(UpdateKeyVault.PRIVATE_KEY_FILE))
        assertFalse(outManifest.exists())

        // Com com.salaoemdia.app e cofre válido, CLI gera e auto-confere com sucesso.
        val validVaultDir = File(tempFolder.root, "cofre-valido-pkg")
        val publicBase64 = UpdateKeyVault(validVaultDir).create()
        val salaoMeta = writeAgpMetadata(
            File(releaseDir, "output-metadata-salao.json"),
            applicationId = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
        )
        val okManifest = File(tempFolder.root, "manifest-salao.json")
        val okErr = ByteArrayOutputStream()
        val okExit = runCli(
            args = arrayOf(
                "atualizacao-manifesto",
                "--apk", apk.absolutePath,
                "--metadata", salaoMeta.absolutePath,
                "--url", releaseUrl,
                "--primeira",
                "--saida", okManifest.absolutePath,
                "--pasta", validVaultDir.absolutePath,
            ),
            out = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8),
            err = PrintStream(okErr, true, Charsets.UTF_8),
            clock = { fixedNow },
        )
        assertEquals(okErr.toString(Charsets.UTF_8), 0, okExit)
        val verified = UpdateManifestValidator.verifyEnvelope(
            envelope = Files.readString(okManifest.toPath(), Charsets.UTF_8),
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = fixedNow.toEpochMilli(),
        )
        assertEquals(UpdateManifestPublisher.SALAO_PACKAGE_NAME, verified.packageName)

        // Controle: chamada direta com expectedPackageName = null mantém compatibilidade.
        val legacyOut = File(tempFolder.root, "manifest-legado.json")
        val legacyPublished = UpdateManifestPublisher(UpdateKeyVault(validVaultDir), clock = { fixedNow }).publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = otherMeta,
                downloadUrl = releaseUrl,
                outputFile = legacyOut,
                firstPublication = true,
            ),
        )
        assertEquals("com.barberflow.app", legacyPublished.payload.packageName)
        assertTrue(legacyOut.isFile)
    }

    @Test
    fun vault_recordPreservesSemicolonDelimiterInUtf8BomAndQuotesFields() {
        val (issuer, _, _) = createIssuer("chaves-semi")
        val paid = issuer.issuePaid(deviceId, months = 1)
        val trial = issuer.issueTrial(deviceId, days = 7)

        val dir = File(tempFolder.root, "reg-semi-utf8-bom").apply { mkdirs() }
        val register = File(dir, KeyVault.REGISTER_FILE)
        val initial = "\uFEFFdata;cliente;codigo_aparelho;license_id;codigo_ativacao;tipo;vence\r\n" +
            "2026-12-27T12:00:00Z;Inicial;COD-0;lic-0;tok.0.sig;permanente;"
        register.writeBytes(initial.toByteArray(Charsets.UTF_8))

        val vault = KeyVault(dir)
        vault.record(
            deviceCode = deviceCode,
            licenseId = "lic-paid",
            token = paid.token,
            cliente = "Salão; \"VIP\", Centro",
            tipo = KeyVault.TYPE_MONTHLY,
            vence = paid.expiresAt.toString(),
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = deviceCode,
            licenseId = "lic-trial",
            token = trial.token,
            cliente = "=1;2",
            tipo = KeyVault.TYPE_TRIAL,
            vence = trial.expiresAt.toString(),
            emitidoEm = fixedNow,
        )

        val bytes = register.readBytes()
        assertArrayEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), bytes.copyOfRange(0, 3))
        val text = decodeStrict(bytes, Charsets.UTF_8)
        assertEquals(1, text.count { it == '\uFEFF' })
        val lines = text.removePrefix("\uFEFF").trimEnd('\n').split(Regex("\r\n|\r|\n"))
        assertEquals(4, lines.size)
        assertTrue(lines[2].contains(";\"Salão; \"\"VIP\"\", Centro\";"))
        assertTrue(lines[3].contains(";\"'=1;2\";"))

        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
            PaidRegisterReader.read(register.toPath(), deviceId),
        )
        assertEquals(
            TrialHistory.Found(latestIssuedAt = fixedNow, count = 1),
            TrialRegisterReader.read(register.toPath(), deviceId),
        )
    }

    @Test
    fun vault_recordPreservesTabDelimiterInUtf16LeAndUtf16Be() {
        val (issuer, _, _) = createIssuer("chaves-tab-utf16")
        val paid = issuer.issuePaid(deviceId, months = 1)
        val trial = issuer.issueTrial(deviceId, days = 7)

        val encodings = listOf(
            Triple("utf16le-tab", byteArrayOf(0xFF.toByte(), 0xFE.toByte()), Charsets.UTF_16LE),
            Triple("utf16be-tab", byteArrayOf(0xFE.toByte(), 0xFF.toByte()), Charsets.UTF_16BE),
        )

        for ((name, bom, charset) in encodings) {
            val dir = File(tempFolder.root, name).apply { mkdirs() }
            val register = File(dir, KeyVault.REGISTER_FILE)
            val initial = "data\tcliente\tcodigo_aparelho\tlicense_id\tcodigo_ativacao\ttipo\tvence\r\n" +
                "2026-12-27T12:00:00Z\tSalão™\tCOD-0\tlic-0\ttok.0.sig\tpermanente\t"
            register.writeBytes(bom + initial.toByteArray(charset))

            val vault = KeyVault(dir)
            vault.record(
                deviceCode = deviceCode,
                licenseId = "lic-paid",
                token = paid.token,
                cliente = "Ana\t\"VIP\"",
                tipo = KeyVault.TYPE_MONTHLY,
                vence = paid.expiresAt.toString(),
                emitidoEm = fixedNow,
            )
            vault.record(
                deviceCode = deviceCode,
                licenseId = "lic-trial",
                token = trial.token,
                cliente = "=1\t2",
                tipo = KeyVault.TYPE_TRIAL,
                vence = trial.expiresAt.toString(),
                emitidoEm = fixedNow,
            )

            val bytes = register.readBytes()
            assertEquals("$name: byte 0 do BOM", bom[0], bytes[0])
            assertEquals("$name: byte 1 do BOM", bom[1], bytes[1])
            assertEquals("$name: tamanho par", 0, bytes.size % 2)
            val body = decodeStrict(bytes.copyOfRange(2, bytes.size), charset)
            assertFalse("$name: não pode duplicar BOM", body.contains('\uFEFF'))
            val lines = body.trimEnd('\n').split(Regex("\r\n|\r|\n"))
            assertEquals("$name: 4 linhas", 4, lines.size)
            assertTrue("$name: escaping de tab e aspas", lines[2].contains("\t\"Ana\t\"\"VIP\"\"\"\t"))
            assertTrue("$name: fórmula com tab", lines[3].contains("\t\"'=1\t2\"\t"))

            assertEquals(
                "$name: PaidRegisterReader deve reler o token",
                PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
                PaidRegisterReader.read(register.toPath(), deviceId),
            )
            assertEquals(
                "$name: TrialRegisterReader deve reler o token",
                TrialHistory.Found(latestIssuedAt = fixedNow, count = 1),
                TrialRegisterReader.read(register.toPath(), deviceId),
            )
        }
    }

    @Test
    fun vault_recordRespectsSepDirectiveAndRejectsConflictingSepOrBadUtf16() {
        val (issuer, _, _) = createIssuer("chaves-sep")
        val paid = issuer.issuePaid(deviceId, months = 1)
        val trial = issuer.issueTrial(deviceId, days = 7)

        // sep=; vence mesmo quando o cabeçalho contém mais vírgulas do que ponto e vírgula.
        val sepSemiDir = File(tempFolder.root, "reg-sep-semi").apply { mkdirs() }
        val sepSemi = File(sepSemiDir, KeyVault.REGISTER_FILE)
        sepSemi.writeBytes(
            ("\uFEFFsep=;\r\ndata;cliente,obs,extra;codigo_aparelho;license_id;codigo_ativacao;tipo;vence\r\n")
                .toByteArray(Charsets.UTF_8),
        )
        KeyVault(sepSemiDir).record(
            deviceCode = deviceCode,
            licenseId = "lic-paid",
            token = paid.token,
            cliente = "Salão; Centro",
            tipo = KeyVault.TYPE_MONTHLY,
            vence = paid.expiresAt.toString(),
            emitidoEm = fixedNow,
        )
        KeyVault(sepSemiDir).record(
            deviceCode = deviceCode,
            licenseId = "lic-trial",
            token = trial.token,
            cliente = "Teste",
            tipo = KeyVault.TYPE_TRIAL,
            vence = trial.expiresAt.toString(),
            emitidoEm = fixedNow,
        )
        assertTrue(sepSemi.readText(Charsets.UTF_8).contains(";\"Salão; Centro\";"))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
            PaidRegisterReader.read(sepSemi.toPath(), deviceId),
        )
        assertEquals(
            TrialHistory.Found(latestIssuedAt = fixedNow, count = 1),
            TrialRegisterReader.read(sepSemi.toPath(), deviceId),
        )

        // SEP=\t (maiúsculo, sem trim remover '\t').
        val sepTabDir = File(tempFolder.root, "reg-sep-tab").apply { mkdirs() }
        val sepTab = File(sepTabDir, KeyVault.REGISTER_FILE)
        sepTab.writeBytes(
            ("\uFEFFSEP=\t\r\ndata\tcliente\tcodigo_aparelho\tlicense_id\tcodigo_ativacao\ttipo\tvence\r\n")
                .toByteArray(Charsets.UTF_8),
        )
        KeyVault(sepTabDir).record(
            deviceCode = deviceCode,
            licenseId = "lic-paid",
            token = paid.token,
            cliente = "Salão Tab",
            tipo = KeyVault.TYPE_MONTHLY,
            vence = paid.expiresAt.toString(),
            emitidoEm = fixedNow,
        )
        assertTrue(sepTab.readText(Charsets.UTF_8).contains("\tSalão Tab\t"))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
            PaidRegisterReader.read(sepTab.toPath(), deviceId),
        )

        // Conflito entre diretivas sep= recusa sem alterar registro.csv e sem criar .bak.
        val conflictDir = File(tempFolder.root, "reg-sep-conflito").apply { mkdirs() }
        val conflictBytes = "sep=;\r\nsep=,\r\ndata;cliente;codigo_ativacao\r\n".toByteArray(Charsets.UTF_8)
        val conflictFile = File(conflictDir, KeyVault.REGISTER_FILE).apply { writeBytes(conflictBytes) }
        val conflictErr = assertThrows(IllegalStateException::class.java) {
            KeyVault(conflictDir).record(deviceCode, "lic-bad", paid.token, emitidoEm = fixedNow)
        }
        assertTrue(conflictErr.message!!.contains("sep="))
        assertArrayEquals(conflictBytes, conflictFile.readBytes())
        assertFalse(File(conflictDir, KeyVault.REGISTER_BACKUP_FILE).exists())

        // UTF-16LE com surrogate inválido na primeira linha (tamanho par) recusa sem alterar nem criar .bak.
        val badUtf16Dir = File(tempFolder.root, "reg-utf16-invalido").apply { mkdirs() }
        val badUtf16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte(), 0x61, 0x00, 0x0A, 0x00)
        val badUtf16File = File(badUtf16Dir, KeyVault.REGISTER_FILE).apply { writeBytes(badUtf16Bytes) }
        val utf16Err = assertThrows(IllegalStateException::class.java) {
            KeyVault(badUtf16Dir).record(deviceCode, "lic-bad", paid.token, emitidoEm = fixedNow)
        }
        assertTrue(utf16Err.message!!.contains("inválidos"))
        assertArrayEquals(badUtf16Bytes, badUtf16File.readBytes())
        assertFalse(File(badUtf16Dir, KeyVault.REGISTER_BACKUP_FILE).exists())

        // Arquivo apenas com BOM UTF-8 ou UTF-16LE usa ',' e cabeçalho padrão e preserva .bak pré-existente.
        val bomCases = listOf(
            "bom-utf8-bak" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            "bom-utf16le-bak" to byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
        )
        for ((name, bom) in bomCases) {
            val dir = File(tempFolder.root, name).apply { mkdirs() }
            val reg = File(dir, KeyVault.REGISTER_FILE).apply { writeBytes(bom) }
            val preservedBakBytes = "backup-antigo-intacto".toByteArray(Charsets.UTF_8)
            val bak = File(dir, KeyVault.REGISTER_BACKUP_FILE).apply { writeBytes(preservedBakBytes) }

            KeyVault(dir).record(deviceCode, "lic-1", paid.token, tipo = KeyVault.TYPE_MONTHLY, vence = paid.expiresAt.toString(), emitidoEm = fixedNow)

            assertArrayEquals("$name: não pode sobrescrever .bak com arquivo só-BOM", preservedBakBytes, bak.readBytes())
            val charset = if (bom.size == 2) Charsets.UTF_16LE else Charsets.UTF_8
            val decoded = decodeStrict(reg.readBytes().copyOfRange(bom.size, reg.readBytes().size), charset)
            assertTrue("$name: cabeçalho padrão com vírgula", decoded.startsWith("${KeyVault.CSV_HEADER}\n"))
            assertEquals(
                PaidHistory.Loaded(latestPaidExpiresAt = paid.expiresAt, hasLifetime = false),
                PaidRegisterReader.read(reg.toPath(), deviceId),
            )
        }
    }

    @Test
    fun vault_recordCreatesRestrictedBackupAndRollsBackPartialWriteAndBackupFailure() {
        val dir = File(tempFolder.root, "reg-backup")
        val vault = KeyVault(dir)
        val register = File(dir, KeyVault.REGISTER_FILE)
        val backup = File(dir, KeyVault.REGISTER_BACKUP_FILE)

        // 1ª gravação (arquivo não existia): não cria .bak.
        vault.record(deviceCode, "lic-1", "tok.1.sig", cliente = "Um", emitidoEm = fixedNow)
        assertTrue(register.isFile)
        assertFalse(backup.exists())
        val afterFirst = register.readBytes()

        // 2ª gravação: cria .bak restrito igual ao estado após a 1ª gravação.
        vault.record(deviceCode, "lic-2", "tok.2.sig", cliente = "Dois", emitidoEm = fixedNow)
        assertTrue(backup.isFile)
        assertArrayEquals(afterFirst, backup.readBytes())
        assertRestrictedFileIfSupported(backup)
        val afterSecond = register.readBytes()

        // 3ª gravação: atualiza .bak para o estado após a 2ª gravação.
        vault.record(deviceCode, "lic-3", "tok.3.sig", cliente = "Três", emitidoEm = fixedNow)
        assertArrayEquals(afterSecond, backup.readBytes())
        assertRestrictedFileIfSupported(backup)
        val afterThird = register.readBytes()

        // Falha no meio do write: rollback restaura registro.csv byte a byte e mantém .bak íntegro.
        val partialErr = assertThrows(IOException::class.java) {
            vault.recordWithWriter(
                deviceCode = deviceCode,
                licenseId = "lic-parcial",
                token = "tok.parcial.sig",
                cliente = "Parcial",
                emitidoEm = fixedNow,
            ) { channel, buffer ->
                val slice = buffer.slice()
                slice.limit(minOf(10, slice.remaining()))
                while (slice.hasRemaining()) {
                    channel.write(slice)
                }
                throw IOException("disco cheio simulado")
            }
        }
        assertEquals("disco cheio simulado", partialErr.message)
        assertArrayEquals(afterThird, register.readBytes())
        assertArrayEquals(afterThird, backup.readBytes())
        assertTrue(
            "não pode sobrar arquivo .tmp após falha no write",
            dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
        )

        // Falha ao atualizar backup (.bak é diretório): registro.csv permanece intacto e sem .tmp.
        val failBakDir = File(tempFolder.root, "reg-backup-dir").apply { mkdirs() }
        val failBakReg = File(failBakDir, KeyVault.REGISTER_FILE)
        val initialBytes = "\uFEFF${KeyVault.CSV_HEADER}\n2026-12-27T12:00:00Z,Ok,COD,lic-ok,tok.ok.sig,permanente,\n"
            .toByteArray(Charsets.UTF_8)
        failBakReg.writeBytes(initialBytes)
        File(failBakDir, KeyVault.REGISTER_BACKUP_FILE).mkdirs()

        assertThrows(IOException::class.java) {
            KeyVault(failBakDir).record(deviceCode, "lic-novo", "tok.novo.sig", emitidoEm = fixedNow)
        }
        assertArrayEquals(initialBytes, failBakReg.readBytes())
        assertTrue(
            "não pode sobrar arquivo .tmp após falha no backup",
            failBakDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun cli_gerarTeste_doesNotPrintAlreadyGeneratedWarningWhenRecordFails() {
        // Caso multiplataforma: backup bloqueado (pasta no lugar de registro.csv.bak) faz record() falhar
        // DEPOIS de previousTrials() retornar TrialHistory.Found.
        val dir = File(tempFolder.root, "cofre-teste-aviso")
        KeyVault(dir).create("sed-aviso-0595")
        val firstOut = ByteArrayOutputStream()
        val firstErr = ByteArrayOutputStream()
        assertEquals(
            0,
            runCli(
                args = arrayOf("gerar", "--teste", deviceCode, "--pasta", dir.absolutePath),
                out = PrintStream(firstOut, true, Charsets.UTF_8),
                err = PrintStream(firstErr, true, Charsets.UTF_8),
                clock = { fixedNow },
            ),
        )
        val register = File(dir, KeyVault.REGISTER_FILE)
        val snapshotAfterFirst = register.readBytes()

        val bakDir = File(dir, KeyVault.REGISTER_BACKUP_FILE)
        assertTrue(bakDir.mkdirs())

        val failOut = ByteArrayOutputStream()
        val failErr = ByteArrayOutputStream()
        val failCode = runCli(
            args = arrayOf("gerar", "--teste", deviceCode, "--pasta", dir.absolutePath),
            out = PrintStream(failOut, true, Charsets.UTF_8),
            err = PrintStream(failErr, true, Charsets.UTF_8),
            clock = { fixedNow.plusSeconds(60) },
        )
        assertEquals(1, failCode)
        assertEquals("", failOut.toString(Charsets.UTF_8))
        val failErrText = failErr.toString(Charsets.UTF_8)
        assertFalse("não pode dizer que o código foi gerado quando record() falha: $failErrText", failErrText.contains("O código foi gerado mesmo assim."))
        assertFalse("não pode imprimir aviso de teste repetido antes de gravar: $failErrText", failErrText.contains("Atenção: este aparelho"))
        assertFalse("não pode imprimir vencimento quando record() falha: $failErrText", failErrText.contains("Teste grátis vence em"))
        assertArrayEquals(snapshotAfterFirst, register.readBytes())

        // Remove a pasta .bak e confirma que, quando record() passa, o aviso sai corretamente em stderr.
        assertTrue(bakDir.delete())
        val okOut = ByteArrayOutputStream()
        val okErr = ByteArrayOutputStream()
        val okCode = runCli(
            args = arrayOf("gerar", "--teste", deviceCode, "--pasta", dir.absolutePath),
            out = PrintStream(okOut, true, Charsets.UTF_8),
            err = PrintStream(okErr, true, Charsets.UTF_8),
            clock = { fixedNow.plusSeconds(120) },
        )
        assertEquals(okErr.toString(Charsets.UTF_8), 0, okCode)
        assertEquals(3, okOut.toString(Charsets.UTF_8).trim().split('.').size)
        val okErrText = okErr.toString(Charsets.UTF_8)
        assertTrue(okErrText, okErrText.contains("Atenção: este aparelho já fez teste em 27/12/2026. O código foi gerado mesmo assim."))
        assertTrue(okErrText, okErrText.contains("Teste grátis vence em"))

        // Windows: trava real com NOSHARE_WRITE (simulando Excel aberto).
        Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val snapshotAfterSecond = register.readBytes()
        val lockedOut = ByteArrayOutputStream()
        val lockedErr = ByteArrayOutputStream()
        val lockedCode = Files.newByteChannel(
            register.toPath(),
            StandardOpenOption.READ,
            ExtendedOpenOption.NOSHARE_WRITE,
        ).use {
            runCli(
                args = arrayOf("gerar", "--teste", deviceCode, "--pasta", dir.absolutePath),
                out = PrintStream(lockedOut, true, Charsets.UTF_8),
                err = PrintStream(lockedErr, true, Charsets.UTF_8),
                clock = { fixedNow.plusSeconds(180) },
            )
        }
        assertEquals(1, lockedCode)
        assertEquals("", lockedOut.toString(Charsets.UTF_8))
        val lockedErrText = lockedErr.toString(Charsets.UTF_8)
        assertTrue(lockedErrText, lockedErrText.contains("Excel"))
        assertFalse(lockedErrText, lockedErrText.contains("O código foi gerado mesmo assim."))
        assertFalse(lockedErrText, lockedErrText.contains("Atenção: este aparelho"))
        assertArrayEquals(snapshotAfterSecond, register.readBytes())
    }

    private fun createIssuer(name: String): Triple<ActivationIssuer, KeyVault, File> {
        val keyDir = File(tempFolder.root, name)
        val keyVault = KeyVault(keyDir)
        keyVault.create("sed-hardening-0595")
        val (kid, privateKey) = keyVault.load()
        return Triple(ActivationIssuer(kid = kid, privateKey = privateKey, clock = { fixedNow }), keyVault, keyDir)
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String =
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    private fun assertRestrictedFileIfSupported(file: File) {
        val views = file.toPath().fileSystem.supportedFileAttributeViews()
        if ("posix" in views) {
            val perms = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java)
                ?.readAttributes()?.permissions()
            assertEquals("rw-------", PosixFilePermissions.toString(perms))
        } else if (System.getProperty("os.name").startsWith("Windows") && "acl" in views) {
            val view = Files.getFileAttributeView(file.toPath(), AclFileAttributeView::class.java)
            val currentUser = System.getProperty("user.name")?.takeIf { it.isNotBlank() }?.let {
                try {
                    file.toPath().fileSystem.userPrincipalLookupService.lookupPrincipalByName(it)
                } catch (_: UserPrincipalNotFoundException) {
                    null
                }
            }
            val allowed = setOfNotNull(view.owner, currentUser)
            assertTrue("ACL do backup não pode ficar vazia", view.acl.isNotEmpty())
            assertTrue(
                "ACL do backup só pode listar owner/usuário corrente: ${view.acl}",
                view.acl.all { it.principal() in allowed && AclEntryPermission.DELETE in it.permissions() },
            )
        }
    }
}
