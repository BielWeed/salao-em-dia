package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * O `Gerar-Codigo-Salao-em-Dia.bat`: forma do arquivo (CRLF, sem acento, `DisableDelayedExpansion`, menu 1 a 5,
 * limite de 30 tentativas, `--do-zero`, aviso do app 0.5.19) e, no Windows, o fluxo de verdade rodado por
 * `cmd.exe` contra um cofre falso (USERPROFILE temporário, área de transferência falsa).
 */
class PaidBatScriptTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val batFile: File = locateBat()
    private val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val deviceCode = DeviceCode.format(device)

    // ---------------------------------------------------------------- forma do arquivo

    @Test
    fun bat_isCrlfAsciiOnlyAndKeepsDelayedExpansionOff() {
        val bytes = batFile.readBytes()
        assertTrue("arquivo vazio", bytes.isNotEmpty())
        assertTrue("sem acento: só ASCII", bytes.all { it.toInt() in 0..127 })
        val text = String(bytes, Charsets.US_ASCII)
        assertFalse("nenhuma quebra de linha solta (LF sem CR)", Regex("(?<!\r)\n").containsMatchIn(text))
        assertFalse("nenhum CR solto", Regex("\r(?!\n)").containsMatchIn(text))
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
    }

    @Test
    fun bat_menuHasFiveOptionsWithoutDefaultAndTheThirtyTriesLimit() {
        val text = batText()
        for (line in listOf(
            "echo   1 - Permanente (venda)",
            "echo   2 - Teste gratis (7 dias)",
            "echo   3 - Mensal (1 mes)",
            "echo   4 - Trimestral (3 meses)",
            "echo   5 - Semestral (6 meses)",
        )) {
            assertTrue("falta a linha do menu: $line", text.lines().any { it.trim() == line })
        }
        assertTrue(text.contains("if \"%TIPO%\"==\"3\""))
        assertTrue(text.contains("if \"%TIPO%\"==\"4\""))
        assertTrue(text.contains("if \"%TIPO%\"==\"5\""))
        // Sem opção padrão: o menu não tem atalho para quando o Enter vem vazio.
        assertFalse(text.contains("if not defined TIPO set \"TIPO="))
        assertTrue("limite de 30 no menu", text.contains("if %TIPO_TRIES% GEQ 30"))
        assertTrue("limite de 30 no S/N", Regex("if %[A-Z_]*TRIES% GEQ 30").findAll(text).count() >= 2)
    }

    @Test
    fun bat_paidFlowConsultsBeforeGeneratingAndNGeneratesWithDoZero() {
        val text = batText()
        assertTrue(text.contains("--meses \"%MESES%\" --consultar"))
        assertTrue(text.contains("--do-zero"))
        assertTrue(text.contains("0.5.19 ou mais nova"))
        assertTrue(text.contains("Este aparelho ja tem plano ate"))
        assertTrue(text.contains("Confirma? (S/N)"))
        // O texto de "PRONTO" usa o nome do plano (no teste ele não aparece: sem PowerShell o .bat mostra o código na tela).
        assertTrue(text.contains("echo   PRONTO! O codigo %PLAN_LABEL% foi COPIADO."))
        for (label in listOf("MENSAL (1 mes)", "TRIMESTRAL (3 meses)", "SEMESTRAL (6 meses)")) {
            assertTrue("falta o nome do plano $label", text.contains("set \"PLAN_LABEL=$label\""))
        }
        assertTrue(text.contains("set \"MESES=1\"") && text.contains("set \"MESES=3\"") && text.contains("set \"MESES=6\""))
    }

    @Test
    fun bat_passesDoubleDashBeforeDeviceCodeAndRejectsLeadingDash() {
        val text = batText()
        assertTrue("deve validar prefixo '-' em DEVICE_CODE", text.contains("if \"%DEVICE_CODE:~0,1%\"==\"-\" goto :invalid_code_flag"))
        val invocations = text.lines().filter { it.contains("com.barberflow.licensetool.MainKt gerar") }
        assertEquals("esperava as 7 chamadas MainKt gerar", 7, invocations.size)
        for (line in invocations) {
            assertTrue("faltou -- antes de DEVICE_CODE: $line", line.contains(" -- \"%DEVICE_CODE%\""))
            if (line.contains("--cliente")) {
                assertTrue(
                    "--cliente precisa vir antes de --: $line",
                    line.indexOf("--cliente") < line.indexOf(" -- \"%DEVICE_CODE%\""),
                )
            }
        }
    }

    // ---------------------------------------------------------------- o fluxo de verdade (só Windows)

    @Test
    fun run_monthlyForNewDeviceDoesNotAskAndEmitsATokenThatVencesInOneCalendarMonth() {
        val env = windowsEnv()
        val before = Instant.now()
        val result = env.run("3", deviceCode, "")
        val after = Instant.now()

        assertEquals(result.output, 0, result.exit)
        assertFalse("sem plano anterior não pergunta S/N", result.output.contains("Confirma? (S/N)"))
        assertTrue("avisa a versão do app", result.output.contains("0.5.19 ou mais nova"))
        val token = result.token()
        assertEquals("monthly", claimsOf(token)["plan"])
        val expected = setOf(paidExpiry(before, 1, null), paidExpiry(after, 1, null))
        assertTrue("vence em 1 mês de calendário: ${claimsOf(token)["expiresAt"]}", Instant.parse(claimsOf(token)["expiresAt"] as String) in expected)
        assertEquals(listOf("mensal"), env.registerRows().map { it[5] })
    }

    @Test
    fun run_withActivePlanAsksSimNaoAndSIMSumsFromTheOldExpiry() {
        val env = windowsEnv()
        val previous = env.seedPaid(device, 6) // vence daqui a 6 meses
        val before = Instant.now()
        // "x" e vazio não são resposta: pergunta de novo. "s" minúsculo vale.
        val result = env.run("4", deviceCode, "", "x", "", "s")
        val after = Instant.now()

        assertEquals(result.output, 0, result.exit)
        assertTrue(result.output, result.output.contains("Este aparelho ja tem plano ate"))
        assertTrue(result.output.contains("Confirma? (S/N)"))
        assertTrue("outra resposta pergunta de novo", result.output.contains("Nao entendi"))
        val token = result.token()
        val expiresAt = Instant.parse(claimsOf(token)["expiresAt"] as String)
        assertTrue(
            "soma 3 meses a partir do vencimento anterior",
            expiresAt in setOf(paidExpiry(before, 3, previous), paidExpiry(after, 3, previous)),
        )
        assertEquals("a consulta não gravou nada: só o código semeado e o novo", listOf("mensal", "trimestral"), env.registerRows().map { it[5] })
    }

    @Test
    fun run_withActivePlanAnsweringNGeneratesWithDoZeroFromToday() {
        val env = windowsEnv()
        val previous = env.seedPaid(device, 6)
        val before = Instant.now()
        val result = env.run("5", deviceCode, "Cliente de Teste", "N")
        val after = Instant.now()

        assertEquals(result.output, 0, result.exit)
        val token = result.token()
        val expiresAt = Instant.parse(claimsOf(token)["expiresAt"] as String)
        val fromToday = setOf(paidExpiry(before, 6, null), paidExpiry(after, 6, null))
        assertTrue("N conta de hoje: $expiresAt", expiresAt in fromToday)
        assertNotEquals("e não soma ao anterior", paidExpiry(before, 6, previous), expiresAt)
        val rows = env.registerRows()
        assertEquals(listOf("mensal", "semestral"), rows.map { it[5] })
        assertEquals("Cliente de Teste", rows[1][1])
    }

    @Test
    fun run_menuGivesUpAfterThirtyInvalidAnswersAndGeneratesNothing() {
        val env = windowsEnv()
        val result = env.run(*Array(40) { "9" })
        assertEquals(result.output, 2, result.exit)
        assertTrue(result.output, result.output.contains("Nenhuma opcao valida foi escolhida"))
        // Desiste na 30a resposta ruim: 30 perguntas, 29 "Nao entendi" (e não mais: o limite é o que está sendo provado).
        assertEquals(30, Regex("Digite 1, 2, 3, 4 ou 5 e aperte Enter: ").findAll(result.output).count())
        assertEquals(29, Regex("Nao entendi").findAll(result.output).count())
        assertFalse("nenhum código foi mostrado", result.hasToken())
        assertFalse(env.registerFile.exists())
    }

    @Test
    fun run_sNGivesUpAfterThirtyInvalidAnswersAndGeneratesNothing() {
        val env = windowsEnv()
        env.seedPaid(device, 6)
        val rowsBefore = env.registerRows().size
        val result = env.run("3", deviceCode, "", *Array(40) { "talvez" })
        assertEquals(result.output, 2, result.exit)
        assertFalse("nenhum código foi mostrado", result.hasToken())
        assertEquals("nenhuma linha nova", rowsBefore, env.registerRows().size)
        assertEquals(30, Regex("Digite S ou N e aperte Enter: ").findAll(result.output).count())
        assertEquals(29, Regex("Nao entendi").findAll(result.output).count())
    }

    @Test
    fun run_unreadableRegisterStopsBeforeAskingAndGeneratesNothing() {
        val env = windowsEnv()
        env.registerFile.mkdirs() // pasta no lugar do registro: ilegível
        val result = env.run("3", deviceCode, "")
        assertNotEquals(result.output, 0, result.exit)
        assertTrue(result.output, result.output.contains("Nao consegui ler o registro de vendas"))
        assertFalse(result.output.contains("Confirma? (S/N)"))
        assertFalse("nenhum código foi mostrado", result.hasToken())
    }

    @Test
    fun run_permanentAndTrialOptionsStillWork() {
        val env = windowsEnv()
        val perm = env.run("1", deviceCode, "")
        assertEquals(perm.output, 0, perm.exit)
        assertEquals("lifetime", claimsOf(perm.token())["plan"])
        assertFalse("permanente não pede a versão 0.5.19", perm.output.contains("0.5.19"))
        val trial = env.run("2", deviceCode, "")
        assertEquals(trial.output, 0, trial.exit)
        assertEquals("trial", claimsOf(trial.token())["plan"])
        assertTrue(trial.output, trial.output.contains("0.5.17 ou mais nova"))
        assertEquals(listOf("permanente", "teste"), env.registerRows().map { it[5] })
    }

    @Test
    fun run_pastingRevisorFlagAsDeviceCodeNeverGeneratesReviewToken() {
        val env = windowsEnv()
        for (option in listOf("1", "2", "3")) {
            val direct = env.run(option, "--revisor", "")
            assertEquals("opção $option com --revisor deve falhar com 2", 2, direct.exit)
            assertFalse("nunca pode gerar token do revisor: ${direct.output}", direct.hasToken())

            val withLeadingSpace = env.run(option, " --revisor", "")
            assertEquals("opção $option com ' --revisor' deve falhar com 2", 2, withLeadingSpace.exit)
            assertFalse("nunca pode gerar token com espaço antes de --revisor: ${withLeadingSpace.output}", withLeadingSpace.hasToken())
        }
        assertFalse(env.registerFile.exists())
    }

    @Test
    fun run_quotesOnlyAsDeviceCodeAreRejectedWithoutCallingTool() {
        val env = windowsEnv()
        for (option in listOf("1", "2", "3")) {
            for (input in listOf("\"\"", "\"")) {
                val result = env.run(option, input)
                assertEquals("opção $option com '$input' deve falhar com 2", 2, result.exit)
                assertTrue(
                    "opção $option com '$input' deve cair em :invalid_code: ${result.output}",
                    result.output.contains("Nao recebi nenhum codigo"),
                )
                assertFalse("opção $option com '$input' nunca pode gerar token: ${result.output}", result.hasToken())
            }
        }
        assertFalse(env.registerFile.exists())
    }

    @Test(timeout = 30_000)
    fun run_userProfileWithCmdMetacharactersPrintsVaultPathAndPreservesBangInClientName() {
        val env = windowsEnv(homeName = "home & ^ ! (test)")
        val result = env.run("1", deviceCode, "Salao ! Top")

        assertEquals(result.output, 0, result.exit)
        val expectedVaultLine = "Fica anotado em: ${env.registerFile.absolutePath}"
        assertTrue(
            "esperava linha '$expectedVaultLine' na saída:\n${result.output}",
            result.output.lines().any { it.trimEnd('\r') == expectedVaultLine },
        )
        val rows = env.registerRows()
        assertEquals(1, rows.size)
        assertEquals("Salao ! Top", rows[0][1])
    }

    // ---------------------------------------------------------------- apoio

    private fun batText(): String = String(batFile.readBytes(), Charsets.US_ASCII)

    private fun claimsOf(token: String): Map<String, Any?> =
        SimpleJson.parseObject(String(java.util.Base64.getUrlDecoder().decode(token.split('.')[1]), Charsets.UTF_8))

    /** Vencimento esperado (mesma função do gerador): [months] meses de calendário em SP, sobre [previous] se houver. */
    private fun paidExpiry(now: Instant, months: Int, previous: Instant?): Instant = paidExpiresAt(now, months, previous)

    private fun locateBat(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "Gerar-Codigo-Salao-em-Dia.bat")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Gerar-Codigo-Salao-em-Dia.bat não encontrado a partir de ${System.getProperty("user.dir")}")
    }

    private class BatRun(val exit: Int, val output: String) {
        /** O código de ativação impresso na tela (a cópia para a área de transferência não existe no teste). */
        fun token(): String = output.lines().map { it.trim() }.single { it.startsWith(TrialRegisterReader.TOKEN_PREFIX) }

        fun hasToken(): Boolean = output.lines().any { it.trim().startsWith(TrialRegisterReader.TOKEN_PREFIX) }
    }

    /**
     * Cofre falso + cópia do .bat + jars da ferramenta. O PATH do teste NÃO tem o PowerShell, para a cópia à área de
     * transferência falhar e o .bat mostrar o código na tela (caminho `clip_fail`): assim o teste nunca mexe na área
     * de transferência de quem roda, e lê o código impresso.
     */
    private inner class WindowsEnv(val root: File, homeName: String = "home") {
        val home = File(root, homeName)
        val vaultDir = File(home, "Documents\\SalaoEmDia-Licencas")
        val lib = File(vaultDir, "bin\\lib")
        val work = File(root, "work")
        val registerFile = File(vaultDir, KeyVault.REGISTER_FILE)
        private val privateKeyAndKid = KeyVault(vaultDir).also { it.create("bf-venda-test") }.load()

        init {
            lib.mkdirs()
            work.mkdirs()
            batFile.copyTo(File(work, batFile.name))
            packClasspathInto(lib)
        }

        /** Põe no registro um código PAGO deste aparelho (como se vendido hoje), e devolve o vencimento dele. */
        fun seedPaid(deviceId: UUID, months: Int): Instant {
            val issuer = ActivationIssuer(privateKeyAndKid.first, privateKeyAndKid.second)
            val paid = issuer.issuePaid(deviceId, months)
            KeyVault(vaultDir).record(
                deviceCode = DeviceCode.format(deviceId),
                licenseId = "semeado",
                token = paid.token,
                tipo = KeyVault.TYPE_MONTHLY,
                vence = paid.expiresAt.toString(),
                emitidoEm = paid.issuedAt,
            )
            return paid.expiresAt
        }

        /**
         * Roda o .bat e responde UMA pergunta por vez, só depois de ver o texto dela na tela. Não dá para
         * mandar tudo de uma vez: o `set /p` do cmd lê o bloco inteiro do cano e joga fora as linhas seguintes.
         */
        fun run(vararg answers: String): BatRun {
            val builder = ProcessBuilder("cmd.exe", "/c", File(work, batFile.name).absolutePath)
                .directory(work)
                .redirectErrorStream(true)
            val e = builder.environment()
            e["USERPROFILE"] = home.absolutePath
            e["JAVA_HOME"] = System.getProperty("java.home")
            val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
            e["PATH"] = "$systemRoot\\System32;$systemRoot" // sem WindowsPowerShell: a cópia para a área de transferência falha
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

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150)
            fun timedOut(): Boolean = System.nanoTime() > deadline
            fun promptShown(since: Int): Boolean {
                val fresh = text.substring(since)
                return fresh.endsWith("Enter: ") || fresh.endsWith("Enter): ")
            }
            // O `pause` do fim ("Pressione qualquer tecla..." / "Press any key...") quer uma tecla, não uma resposta:
            // quando ele aparece o .bat já acabou de perguntar, e as respostas que sobraram não servem mais.
            fun pauseShown(): Boolean = Regex("(Pressione qualquer tecla|Press any key)").containsMatchIn(text)
            var mark = 0
            try {
                for (answer in answers) {
                    while (!promptShown(mark) && !pauseShown() && process.isAlive && !timedOut()) Thread.sleep(20)
                    if (pauseShown() || !process.isAlive || timedOut()) break
                    process.outputStream.write((answer + "\r\n").toByteArray(Charsets.US_ASCII))
                    process.outputStream.flush()
                    mark = text.length
                }
            } catch (_: java.io.IOException) {
                // O .bat já terminou e fechou o cano: as respostas que sobraram não eram mais necessárias.
            }
            runCatching { process.outputStream.close() }
            if (!process.waitFor(150, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                reader.join(5_000)
                error("o .bat travou; saída até aqui:\n$text")
            }
            reader.join(5_000)
            return BatRun(process.exitValue(), text.toString())
        }

        fun registerRows(): List<List<String>> {
            if (!registerFile.isFile) return emptyList()
            return registerFile.readText(Charsets.UTF_8).removePrefix("\uFEFF").lines().drop(1).filter { it.isNotBlank() }
                .map { it.split(',') }
        }
    }

    private fun windowsEnv(homeName: String = "home"): WindowsEnv {
        Assume.assumeTrue("o fluxo do .bat só roda no Windows", System.getProperty("os.name").startsWith("Windows"))
        return WindowsEnv(File(tempFolder.root, "env-${UUID.randomUUID()}"), homeName = homeName)
    }

    /** Copia os jars do classpath do teste e empacota as pastas de classes, para o `-cp "lib\*"` do .bat achar tudo. */
    private fun packClasspathInto(lib: File) {
        var index = 0
        for (entry in System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotBlank() }) {
            val source = File(entry)
            if (source.isFile && source.name.endsWith(".jar")) {
                source.copyTo(File(lib, "${index++}-${source.name}"), overwrite = true)
            } else if (source.isDirectory) {
                val name = if (File(source, "com/barberflow/licensetool/MainKt.class").isFile) "license-tool.jar" else "${index++}-classes.jar"
                JarOutputStream(File(lib, name).outputStream().buffered()).use { jar ->
                    source.walkTopDown().filter { it.isFile }.forEach { file ->
                        jar.putNextEntry(JarEntry(file.relativeTo(source).path.replace('\\', '/')))
                        file.inputStream().use { it.copyTo(jar) }
                        jar.closeEntry()
                    }
                }
            }
        }
        check(File(lib, "license-tool.jar").isFile) { "não achei as classes do gerador no classpath do teste" }
    }
}
