package com.barberflow.licensetool

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.Instant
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

class BatKeyVaultHardening05101Test {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val fixedNow: Instant = Instant.parse("2026-12-28T04:00:00Z")

    @Test(timeout = 30_000)
    fun vault_recordNeutralizesUnicodeLineBreaksAndControlChars() {
        val dir = File(tempFolder.root, "cofre-ctrl-unicode")
        val vault = KeyVault(dir)

        vault.record(
            deviceCode = "COD-1",
            licenseId = "lic-1",
            token = "tok.1.sig",
            cliente = "Um\u0085Dois\u2028Tres\u2029Quatro\u000BCinco\u000CSeis",
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = "COD-2",
            licenseId = "lic-2",
            token = "tok.2.sig",
            cliente = "A\u0000B\u0007C\u001FD\u007FE\u009BF",
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = "\u0000=CMD",
            licenseId = "lic-3",
            token = "tok.3.sig",
            cliente = "Normal",
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = "\u0085=CMD",
            licenseId = "lic-4",
            token = "tok.4.sig",
            cliente = "Normal",
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = "\u2028=CMD",
            licenseId = "lic-5",
            token = "tok.5.sig",
            cliente = "Normal",
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = "\u2029=CMD",
            licenseId = "lic-6",
            token = "tok.6.sig",
            cliente = "Normal",
            emitidoEm = fixedNow,
        )
        vault.record(
            deviceCode = "\t=CMD",
            licenseId = "lic-7",
            token = "tok.7.sig",
            cliente = "Normal",
            emitidoEm = fixedNow,
        )

        val register = File(dir, KeyVault.REGISTER_FILE)
        val raw = register.readText(Charsets.UTF_8)
        for (forbidden in charArrayOf('\u0000', '\u0007', '\u000B', '\u000C', '\u001F', '\u007F', '\u0085', '\u009B', '\u2028', '\u2029')) {
            assertFalse("caractere U+%04X não pode sobreviver no CSV".format(forbidden.code), raw.contains(forbidden))
        }

        val rows = readCsv(register)
        assertEquals("cabeçalho + 7 registros, uma linha física cada", 8, rows.size)
        for (row in rows) assertEquals(7, row.size)
        assertEquals("Um Dois Tres Quatro Cinco Seis", rows[1][1])
        assertEquals("ABCDEF", rows[2][1])
        assertEquals("'=CMD", rows[3][2])
        assertEquals("' =CMD", rows[4][2])
        assertEquals("' =CMD", rows[5][2])
        assertEquals("' =CMD", rows[6][2])
        assertEquals("'\t=CMD", rows[7][2])
    }

    @Test(timeout = 30_000)
    fun vault_recordNeutralizesFormulaInjectionAfterUnicodeSpacesBomAndInvisibleMarks() {
        val dir = File(tempFolder.root, "cofre-formula-unicode")
        val vault = KeyVault(dir)

        vault.record("\u00A0=CMD", "lic-1", "tok.1.sig", cliente = "\u00A0=CMD|'/C calc'!A0", emitidoEm = fixedNow)
        vault.record("\u2007+1+1", "lic-2", "tok.2.sig", cliente = "\u2007+1+1", emitidoEm = fixedNow)
        vault.record("\u202F-2+3", "lic-3", "tok.3.sig", cliente = "\u202F-2+3", emitidoEm = fixedNow)
        vault.record("\u00A0COD-4", "lic-4", "tok.4.sig", cliente = "\uFEFF=1+1", emitidoEm = fixedNow)
        vault.record("COD-5", "lic-5", "tok.5.sig", cliente = "\u200B@SUM(1,2)", emitidoEm = fixedNow)
        vault.record("COD-6", "lic-6", "tok.6.sig", cliente = "\u200E\u2060\u00A0=1\"2", emitidoEm = fixedNow)
        vault.record(" \u00A0\uFEFF\u200B=CMD", "lic-7", "tok.7.sig", cliente = " \u00A0\uFEFF\u200B=CMD", emitidoEm = fixedNow)
        vault.record("   =CMD", "lic-8", "tok.8.sig", cliente = "\u00A0Maria", emitidoEm = fixedNow)

        val register = File(dir, KeyVault.REGISTER_FILE)
        val raw = register.readText(Charsets.UTF_8)
        assertTrue(raw.contains(",\"'\u200B@SUM(1,2)\","))
        assertTrue(raw.contains(",\"'\u200E\u2060\u00A0=1\"\"2\","))

        val rows = readCsv(register)
        assertEquals(9, rows.size)
        for (row in rows) assertEquals(7, row.size)
        assertEquals("'=CMD|'/C calc'!A0", rows[1][1])
        assertEquals("'\u00A0=CMD", rows[1][2])
        assertEquals("'+1+1", rows[2][1])
        assertEquals("'\u2007+1+1", rows[2][2])
        assertEquals("'-2+3", rows[3][1])
        assertEquals("'\u202F-2+3", rows[3][2])
        assertEquals("'\uFEFF=1+1", rows[4][1])
        assertEquals("\u00A0COD-4", rows[4][2])
        assertEquals("'\u200B@SUM(1,2)", rows[5][1])
        assertEquals("'\u200E\u2060\u00A0=1\"2", rows[6][1])
        assertEquals("'\uFEFF\u200B=CMD", rows[7][1])
        assertEquals("' \u00A0\uFEFF\u200B=CMD", rows[7][2])
        assertEquals("'   =CMD", rows[8][2])
        assertEquals("Maria", rows[8][1])
    }

    @Test(timeout = 30_000)
    fun vaultFileSecurityAndPublisher_writeAndSyncPersistExactBytesWithoutLeftoverTemp() {
        val secDir = File(tempFolder.root, "sec-fsync").apply { mkdirs() }
        val nonEmptyPath = File(secDir, "chave.bin").toPath()
        val payload = byteArrayOf(1, 2, 3, 4, 5, 42, 127)
        VaultFileSecurity.writeRestrictedNewFile(nonEmptyPath, payload)
        assertArrayEquals(payload, Files.readAllBytes(nonEmptyPath))
        assertThrows(FileAlreadyExistsException::class.java) {
            VaultFileSecurity.writeRestrictedNewFile(nonEmptyPath, byteArrayOf(9))
        }
        assertArrayEquals(payload, Files.readAllBytes(nonEmptyPath))

        val emptyPath = File(secDir, "vazio.bin").toPath()
        VaultFileSecurity.writeRestrictedNewFile(emptyPath, ByteArray(0))
        assertEquals(0L, Files.size(emptyPath))

        val vaultDir = File(tempFolder.root, "upd-fsync")
        val updateVault = UpdateKeyVault(vaultDir)
        val publicBase64 = updateVault.create()
        val releaseDir = File(tempFolder.root, "release-fsync").apply { mkdirs() }
        val apk = File(releaseDir, "android-app-release.apk").apply {
            writeBytes("fake-apk-05101".toByteArray(Charsets.UTF_8))
        }
        val metadata = File(releaseDir, "output-metadata.json").apply {
            writeText(
                """{"applicationId":"${UpdateManifestPublisher.SALAO_PACKAGE_NAME}","elements":[{"outputFile":"android-app-release.apk","versionCode":105,"versionName":"0.5.101"}]}""",
                Charsets.UTF_8,
            )
        }
        val outManifest = File(releaseDir, "manifest.json")

        val published = UpdateManifestPublisher(updateVault, clock = { fixedNow }).publish(
            UpdateManifestRequest(
                apkFile = apk,
                metadataFile = metadata,
                downloadUrl = "https://updates.example.test/salao-0.5.101.apk",
                outputFile = outManifest,
                firstPublication = true,
            ),
        )

        assertTrue(outManifest.isFile)
        val verified = UpdateManifestValidator.verifyEnvelope(
            envelope = outManifest.readText(Charsets.UTF_8),
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
            publicKeyBase64 = publicBase64,
            nowMs = fixedNow.toEpochMilli(),
        )
        assertEquals(published.payload, verified)
        val leftovers = releaseDir.listFiles { _, name -> name.startsWith("manifest-") && name.endsWith(".tmp") }
        assertEquals("nenhum temporário de manifesto pode sobrar", 0, leftovers?.size ?: 0)
    }

    @Test(timeout = 30_000)
    fun bat_hasRebuildTriggersObsoleteCleanupAndCoreJarComparison() {
        val bytes = locateBat().readBytes()
        assertTrue("sem acento: só ASCII", bytes.all { it.toInt() in 0..127 })
        val text = String(bytes, Charsets.US_ASCII)
        assertFalse("nenhum LF solto", Regex("(?<!\r)\n").containsMatchIn(text))
        assertTrue(text.contains("setlocal EnableExtensions DisableDelayedExpansion"))
        val isolatedDelayedBlock =
            "setlocal EnableDelayedExpansion\r\necho Fica anotado em: !VAULT!\\registro.csv\r\nendlocal"
        assertEquals(
            "EnableDelayedExpansion deve aparecer apenas nos 2 blocos isolados de echo !VAULT!",
            2,
            text.split(isolatedDelayedBlock).size - 1,
        )
        assertEquals(
            "EnableDelayedExpansion não pode aparecer fora dos 2 blocos isolados",
            2,
            Regex("EnableDelayedExpansion", RegexOption.IGNORE_CASE).findAll(text).count(),
        )
        assertFalse(text.contains("echo Fica anotado em: %VAULT%"))
        assertTrue(text.contains("fc /b \"%REPO_TOOL%\\lib\\license-tool.jar\" \"%TOOL_LIB%\\license-tool.jar\""))
        assertTrue(text.contains("fc /b \"%REPO_TOOL%\\lib\\licensing-core.jar\" \"%TOOL_LIB%\\licensing-core.jar\""))
        assertTrue(text.contains("if exist \"%TOOL_LIB%\" rmdir /s /q \"%TOOL_LIB%\""))
        assertTrue(text.contains("if exist \"%TOOL_LIB%\" goto :tool_fail"))
        assertTrue(text.contains("pushd \"%ROOT%\" || goto :tool_fail"))
        assertTrue(text.contains("call \".\\gradlew.bat\" --no-daemon -q :license-tool:installDist"))
        assertFalse(text.contains("call \"%ROOT%gradlew.bat\""))
        for (watched in listOf(
            "license-tool\\src\\main",
            "license-tool\\build.gradle.kts",
            "licensing-core\\src\\main",
            "licensing-core\\build.gradle.kts",
        )) {
            assertTrue("deve monitorar $watched", text.contains(watched))
        }
        assertFalse("não deve monitorar src\\test (causaria loop de rebuild)", text.contains("'license-tool\\src'"))
        assertFalse("não deve monitorar src\\test de core", text.contains("'licensing-core\\src'"))
        assertFalse("não deve mais referenciar salao-app", text.contains("salao-app"))
    }

    @Test(timeout = 30_000)
    fun bat_withFakeGradlewRebuildsWhenSourceIsNewerAndCleansObsoleteJar() {
        Assume.assumeTrue("teste cmd.exe só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        val sandbox = File(tempFolder.root, "bat-rebuild-src").apply { mkdirs() }
        val home = File(sandbox, "home")
        val toolLib = File(home, "Documents\\SalaoEmDia-Licencas\\bin\\lib").apply { mkdirs() }
        val project = File(sandbox, "proj (salao)").apply { mkdirs() }
        val fakeJava = createFakeJava(sandbox)

        locateBat().copyTo(File(project, "Gerar-Codigo-Salao-em-Dia.bat"))
        val srcFile = File(project, "license-tool\\src\\main\\kotlin\\Dummy.kt").apply {
            parentFile.mkdirs()
            writeText("// newer", Charsets.US_ASCII)
        }
        val distLib = File(project, "license-tool\\build\\install\\license-tool\\lib").apply { mkdirs() }
        val oldDistJar = File(distLib, "license-tool.jar").apply {
            writeText("old-dist", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        srcFile.setLastModified(System.currentTimeMillis())

        File(toolLib, "license-tool.jar").writeText("old-tool", Charsets.US_ASCII)
        File(toolLib, "licensing-core.jar").writeText("old-core", Charsets.US_ASCII)
        val obsoleteJar = File(toolLib, "obsoleto-velho.jar").apply { writeText("stale", Charsets.US_ASCII) }
        writeFakeSuccessGradlew(project, "new-tool", "new-core")

        val result = runBat(project, home, fakeJava, "1", "")

        assertEquals(result.output, 2, result.exit)
        assertTrue("deve reconstruir quando fonte é mais novo: ${result.output}", result.output.contains("Reconstruindo a ferramenta"))
        val calledFile = File(project, "gradle-called.txt")
        assertTrue("gradlew.bat simulado deve ter sido chamado", calledFile.isFile)
        assertTrue(calledFile.readText(Charsets.US_ASCII).contains(":license-tool:installDist"))
        assertEquals("new-tool", File(toolLib, "license-tool.jar").readText(Charsets.US_ASCII).trim())
        assertEquals("new-core", File(toolLib, "licensing-core.jar").readText(Charsets.US_ASCII).trim())
        assertFalse("jar obsoleto precisa ser removido antes da cópia", obsoleteJar.exists())
        assertTrue(oldDistJar.readText(Charsets.US_ASCII).trim() == "new-tool")
    }

    @Test(timeout = 30_000)
    fun bat_withFakeGradlewFailingStopsAtToolFailWithoutUsingStaleJar() {
        Assume.assumeTrue("teste cmd.exe só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        val sandbox = File(tempFolder.root, "bat-rebuild-fail").apply { mkdirs() }
        val home = File(sandbox, "home")
        val toolLib = File(home, "Documents\\SalaoEmDia-Licencas\\bin\\lib").apply { mkdirs() }
        val project = File(sandbox, "proj").apply { mkdirs() }
        val fakeJava = createFakeJava(sandbox)

        locateBat().copyTo(File(project, "Gerar-Codigo-Salao-em-Dia.bat"))
        val srcFile = File(project, "licensing-core\\src\\main\\Core.kt").apply {
            parentFile.mkdirs()
            writeText("// newer core", Charsets.US_ASCII)
        }
        val distLib = File(project, "license-tool\\build\\install\\license-tool\\lib").apply { mkdirs() }
        File(distLib, "license-tool.jar").apply {
            writeText("old-dist", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        srcFile.setLastModified(System.currentTimeMillis())

        val installedTool = File(toolLib, "license-tool.jar").apply { writeText("old-tool", Charsets.US_ASCII) }
        File(project, "gradlew.bat").writeText("@echo off\r\nexit /b 7\r\n", Charsets.US_ASCII)

        val result = runBat(project, home, fakeJava)

        assertEquals(result.output, 1, result.exit)
        assertTrue(result.output, result.output.contains("Nao consegui preparar a ferramenta de ativacao"))
        assertFalse("não pode abrir o menu com jar velho quando gradlew falha: ${result.output}", result.output.contains("Que tipo de codigo voce quer gerar?"))
        assertEquals("old-tool", installedTool.readText(Charsets.US_ASCII).trim())
    }

    @Test(timeout = 30_000)
    fun bat_withUpToDateSourcesUpdatesCoreJarDiffAndCleansObsoleteWithoutRebuilding() {
        Assume.assumeTrue("teste cmd.exe só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        val sandbox = File(tempFolder.root, "bat-core-diff").apply { mkdirs() }
        val home = File(sandbox, "home")
        val toolLib = File(home, "Documents\\SalaoEmDia-Licencas\\bin\\lib").apply { mkdirs() }
        val project = File(sandbox, "proj").apply { mkdirs() }
        val fakeJava = createFakeJava(sandbox)

        locateBat().copyTo(File(project, "Gerar-Codigo-Salao-em-Dia.bat"))
        val srcFile = File(project, "license-tool\\src\\main\\Old.kt").apply {
            parentFile.mkdirs()
            writeText("// old", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis() - 300_000L)
        }
        val distLib = File(project, "license-tool\\build\\install\\license-tool\\lib").apply { mkdirs() }
        val distTool = File(distLib, "license-tool.jar").apply { writeText("same-tool", Charsets.US_ASCII) }
        File(distLib, "licensing-core.jar").writeText("new-core-v2", Charsets.US_ASCII)
        distTool.setLastModified(System.currentTimeMillis())
        assertTrue(srcFile.lastModified() < distTool.lastModified())

        File(toolLib, "license-tool.jar").writeText("same-tool", Charsets.US_ASCII)
        File(toolLib, "licensing-core.jar").writeText("old-core-v1", Charsets.US_ASCII)
        val obsoleteJar = File(toolLib, "obsoleto-velho.jar").apply { writeText("stale", Charsets.US_ASCII) }
        writeFakeSuccessGradlew(project, "rebuilt-tool", "rebuilt-core")

        val result = runBat(project, home, fakeJava, "1", "")

        assertEquals(result.output, 2, result.exit)
        assertFalse("não deve rodar gradlew quando fontes são mais antigos que o dist", File(project, "gradle-called.txt").exists())
        assertTrue("deve atualizar ao detectar diferença em licensing-core.jar: ${result.output}", result.output.contains("Atualizando a ferramenta"))
        assertEquals("new-core-v2", File(toolLib, "licensing-core.jar").readText(Charsets.US_ASCII).trim())
        assertFalse("jar obsoleto precisa ser limpo em :tool_update", obsoleteJar.exists())
    }

    @Test(timeout = 30_000)
    fun bat_withNewerFileOnlyInSrcTestDoesNotTriggerRebuild() {
        Assume.assumeTrue("teste cmd.exe só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        val sandbox = File(tempFolder.root, "bat-src-test-only").apply { mkdirs() }
        val home = File(sandbox, "home")
        val toolLib = File(home, "Documents\\SalaoEmDia-Licencas\\bin\\lib").apply { mkdirs() }
        val project = File(sandbox, "proj").apply { mkdirs() }
        val fakeJava = createFakeJava(sandbox)

        locateBat().copyTo(File(project, "Gerar-Codigo-Salao-em-Dia.bat"))
        val oldMain = File(project, "license-tool\\src\\main\\kotlin\\Main.kt").apply {
            parentFile.mkdirs()
            writeText("// old main", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis() - 300_000L)
        }
        val distLib = File(project, "license-tool\\build\\install\\license-tool\\lib").apply { mkdirs() }
        val distTool = File(distLib, "license-tool.jar").apply {
            writeText("same-tool", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        File(distLib, "licensing-core.jar").writeText("same-core", Charsets.US_ASCII)
        val newerToolTest = File(project, "license-tool\\src\\test\\kotlin\\NewTest.kt").apply {
            parentFile.mkdirs()
            writeText("// newer test", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis())
        }
        val newerCoreTest = File(project, "licensing-core\\src\\test\\kotlin\\CoreTest.kt").apply {
            parentFile.mkdirs()
            writeText("// newer core test", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis())
        }
        assertTrue(oldMain.lastModified() < distTool.lastModified())
        assertTrue(newerToolTest.lastModified() > distTool.lastModified())
        assertTrue(newerCoreTest.lastModified() > distTool.lastModified())

        File(toolLib, "license-tool.jar").writeText("same-tool", Charsets.US_ASCII)
        File(toolLib, "licensing-core.jar").writeText("same-core", Charsets.US_ASCII)
        writeFakeSuccessGradlew(project, "rebuilt-tool", "rebuilt-core")

        val result = runBat(project, home, fakeJava, "1", "")

        assertEquals(result.output, 2, result.exit)
        assertFalse("arquivo mais novo só em src\\test nunca deve disparar gradlew", File(project, "gradle-called.txt").exists())
        assertFalse("não deve reconstruir quando só src\\test mudou: ${result.output}", result.output.contains("Reconstruindo a ferramenta"))
        assertEquals("same-tool", File(toolLib, "license-tool.jar").readText(Charsets.US_ASCII).trim())
    }

    @Test(timeout = 30_000)
    fun bat_rebuildsWhenProjectPathHasCmdMetacharactersAndPercentVar() {
        Assume.assumeTrue("teste cmd.exe só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        val sandbox = File(tempFolder.root, "bat-special-root").apply { mkdirs() }
        val home = File(sandbox, "home")
        val toolLib = File(home, "Documents\\SalaoEmDia-Licencas\\bin\\lib").apply { mkdirs() }
        val project = File(sandbox, "proj ^ %TEMP% ! & dir").apply { mkdirs() }
        val fakeJava = createFakeJava(sandbox)

        locateBat().copyTo(File(project, "Gerar-Codigo-Salao-em-Dia.bat"))
        val srcFile = File(project, "license-tool\\src\\main\\kotlin\\Dummy.kt").apply {
            parentFile.mkdirs()
            writeText("// newer", Charsets.US_ASCII)
        }
        val distLib = File(project, "license-tool\\build\\install\\license-tool\\lib").apply { mkdirs() }
        File(distLib, "license-tool.jar").apply {
            writeText("old-dist", Charsets.US_ASCII)
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        srcFile.setLastModified(System.currentTimeMillis())

        File(toolLib, "license-tool.jar").writeText("old-tool", Charsets.US_ASCII)
        File(toolLib, "licensing-core.jar").writeText("old-core", Charsets.US_ASCII)
        writeFakeSuccessGradlew(project, "new-tool", "new-core")

        val builder = ProcessBuilder("cmd.exe", "/d", "/c", "Gerar-Codigo-Salao-em-Dia.bat")
            .directory(project)
            .redirectErrorStream(true)
        val result = runBatProcess(builder, home, fakeJava, "1", "")

        assertEquals(result.output, 2, result.exit)
        assertTrue("deve reconstruir em pasta com metacaracteres: ${result.output}", result.output.contains("Reconstruindo a ferramenta"))
        val calledFile = File(project, "gradle-called.txt")
        assertTrue("gradlew.bat simulado deve ter sido chamado", calledFile.isFile)
        assertTrue(calledFile.readText(Charsets.US_ASCII).contains(":license-tool:installDist"))
        assertEquals("new-tool", File(toolLib, "license-tool.jar").readText(Charsets.US_ASCII).trim())
        assertEquals("new-core", File(toolLib, "licensing-core.jar").readText(Charsets.US_ASCII).trim())
    }

    private fun createFakeJava(sandbox: File): File {
        val javaHome = File(sandbox, "fake-java")
        File(javaHome, "bin\\java.exe").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(0))
        }
        return javaHome
    }

    private fun writeFakeSuccessGradlew(project: File, toolContent: String, coreContent: String) {
        val script = buildString {
            append("@echo off\r\n")
            append("echo %* > \"%~dp0gradle-called.txt\"\r\n")
            append("if not exist \"%~dp0license-tool\\build\\install\\license-tool\\lib\" mkdir \"%~dp0license-tool\\build\\install\\license-tool\\lib\"\r\n")
            append("echo $toolContent> \"%~dp0license-tool\\build\\install\\license-tool\\lib\\license-tool.jar\"\r\n")
            append("echo $coreContent> \"%~dp0license-tool\\build\\install\\license-tool\\lib\\licensing-core.jar\"\r\n")
            append("exit /b 0\r\n")
        }
        File(project, "gradlew.bat").writeText(script, Charsets.US_ASCII)
    }

    private class BatOutput(val exit: Int, val output: String)

    private fun runBat(project: File, home: File, fakeJava: File, vararg answers: String): BatOutput {
        val bat = File(project, "Gerar-Codigo-Salao-em-Dia.bat")
        val builder = ProcessBuilder("cmd.exe", "/c", bat.absolutePath)
            .directory(project)
            .redirectErrorStream(true)
        return runBatProcess(builder, home, fakeJava, *answers)
    }

    private fun runBatProcess(
        builder: ProcessBuilder,
        home: File,
        fakeJava: File,
        vararg answers: String,
    ): BatOutput {
        val env = builder.environment()
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        env["USERPROFILE"] = home.absolutePath
        env["JAVA_HOME"] = fakeJava.absolutePath
        env["SystemRoot"] = systemRoot
        env["PATH"] = "$systemRoot\\System32;$systemRoot"
        env.putIfAbsent("TEMP", tempFolder.root.absolutePath)

        val process = builder.start()
        val text = StringBuffer()
        val reader = Thread {
            val input = process.inputStream
            while (true) {
                val b = input.read()
                if (b < 0) break
                text.append(b.toChar())
            }
        }.apply { isDaemon = true; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        fun timedOut(): Boolean = System.nanoTime() > deadline
        fun promptShown(since: Int): Boolean {
            val fresh = text.substring(since)
            return fresh.endsWith("Enter: ") || fresh.endsWith("Enter): ")
        }
        fun pauseShown(): Boolean = Regex("(Pressione qualquer tecla|Press any key)").containsMatchIn(text)

        var mark = 0
        try {
            for (answer in answers) {
                while (!promptShown(mark) && !pauseShown() && process.isAlive && !timedOut()) {
                    Thread.sleep(20)
                }
                if (pauseShown() || !process.isAlive || timedOut()) break
                process.outputStream.write((answer + "\r\n").toByteArray(Charsets.US_ASCII))
                process.outputStream.flush()
                mark = text.length
            }
        } catch (_: java.io.IOException) {
            // O .bat terminou e fechou o cano antes de consumir todas as respostas.
        }
        runCatching { process.outputStream.close() }
        if (!process.waitFor(25, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(5_000)
            error("o .bat travou; saída até aqui:\n$text")
        }
        reader.join(5_000)
        return BatOutput(process.exitValue(), text.toString())
    }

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

    private fun locateBat(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "Gerar-Codigo-Salao-em-Dia.bat")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Gerar-Codigo-Salao-em-Dia.bat não encontrado a partir de ${System.getProperty("user.dir")}")
    }
}
