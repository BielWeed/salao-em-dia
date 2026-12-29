package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Teste grátis no gerador do PC: emissão (`plan=trial`), vencimento no fim do dia em São Paulo, registro com
 * `tipo`/`vence`, aviso de teste repetido e a prova de que o código PERMANENTE continua idêntico.
 */
class TrialLicenseTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val keyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val privateKey = keyPair.private as ECPrivateKey
    private val publicKey = keyPair.public

    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val deviceA = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
    private val deviceB = DeviceCode.deviceIdFor("fedcba9876543210", "com.barberflow.app")
    private val kid = "bf-venda-test"
    private val noon = Instant.parse("2026-12-19T15:30:00Z") // sexta 12:30 em São Paulo

    private fun issuerAt(now: Instant) = ActivationIssuer(
        kid = kid,
        privateKey = privateKey,
        clock = { now },
        ids = { UUID.randomUUID() },
    )

    // ---------------------------------------------------------------- permanente: nada muda

    @Test
    fun issue_permanentIsByteForByteTheSameAsBeforeTheTrialFeature() {
        val goldenKid = "bf-venda-golden"
        val device = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val licenseId = UUID.fromString("30000000-0000-4000-8000-000000000001")
        val now = Instant.parse("2026-12-15T15:30:00Z")
        // Valor congelado a partir do código ANTERIOR ao teste grátis (base64url de cabeçalho e claims).
        val golden = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCIsImtpZCI6ImJmLXZlbmRhLWdvbGRlbiJ9." +
            "eyJ2ZXJzaW9uIjoxLCJsaWNlbnNlSWQiOiIzMDAwMDAwMC0wMDAwLTQwMDAtODAwMC0wMDAwMDAwMDAwMDEiLCJidXNpbmVzc0lkIjoiMTExMTExMTEtMjIyMi00MzMzLTg0NDQtNTU1NTU1NTU1NTU1IiwiZGV2aWNlSWQiOiIxMTExMTExMS0yMjIyLTQzMzMtODQ0NC01NTU1NTU1NTU1NTUiLCJwbGFuIjoibGlmZXRpbWUiLCJzdGF0dXMiOiJhY3RpdmUiLCJpc3N1ZWRBdCI6IjIwMjYtMTItMTVUMTU6MzA6MDBaIiwiZXhwaXJlc0F0IjpudWxsfQ"

        val token = ActivationIssuer(goldenKid, privateKey, clock = { now }, ids = { licenseId }).issue(device)

        val parts = token.split('.')
        assertEquals(3, parts.size)
        assertEquals(golden, "${parts[0]}.${parts[1]}")
        // E igual ao que a implementação antiga produzia (cópia literal do código antigo, abaixo).
        assertEquals(legacySigningInput(goldenKid, licenseId, device, now), "${parts[0]}.${parts[1]}")
        assertTrue(verifyEs256(publicKey, "${parts[0]}.${parts[1]}", Base64.getUrlDecoder().decode(parts[2])))
    }

    /** Cópia literal do corpo de `issue` ANTES do teste grátis (só a parte que vira o texto assinado). */
    private fun legacySigningInput(kid: String, licenseId: UUID, deviceId: UUID, now: Instant): String {
        val licenseText = licenseId.toString().lowercase()
        val deviceText = deviceId.toString().lowercase()
        val issuedAt = now.toString()
        val headerJson = """{"alg":"ES256","typ":"JWT","kid":"$kid"}"""
        val claimsJson = buildString {
            append("{\"version\":1")
            append(",\"licenseId\":\"").append(licenseText).append('"')
            append(",\"businessId\":\"").append(deviceText).append('"')
            append(",\"deviceId\":\"").append(deviceText).append('"')
            append(",\"plan\":\"lifetime\"")
            append(",\"status\":\"active\"")
            append(",\"issuedAt\":\"").append(issuedAt).append('"')
            append(",\"expiresAt\":null}")
        }
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return encoder.encodeToString(headerJson.toByteArray(Charsets.UTF_8)) + "." +
            encoder.encodeToString(claimsJson.toByteArray(Charsets.UTF_8))
    }

    // ---------------------------------------------------------------- emissão do teste

    @Test
    fun issueTrial_hasExactContractAndEndsAtEndOfDayInSaoPaulo() {
        val licenseId = UUID.fromString("30000000-0000-4000-8000-0000000000aa")
        val issuer = ActivationIssuer(kid, privateKey, clock = { noon }, ids = { licenseId })

        val trial = issuer.issueTrial(deviceA)

        // sexta 19/12 (SP) + 7 dias = sexta 26/12 às 23:59:59 SP = 27/12 02:59:59 UTC.
        assertEquals(Instant.parse("2026-12-27T02:59:59Z"), trial.expiresAt)
        assertEquals(noon, trial.issuedAt)
        val parts = trial.token.split('.')
        assertEquals(3, parts.size)
        assertTrue(trial.token.startsWith("eyJhbGciOiJFUzI1NiIs"))
        assertEquals(
            """{"alg":"ES256","typ":"JWT","kid":"$kid"}""",
            String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8),
        )
        assertEquals(
            """{"version":1,"licenseId":"$licenseId","businessId":"$deviceA","deviceId":"$deviceA","plan":"trial","status":"trialing","issuedAt":"2026-12-19T15:30:00Z","expiresAt":"2026-12-27T02:59:59Z"}""",
            String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8),
        )
        val signature = Base64.getUrlDecoder().decode(parts[2])
        assertEquals(64, signature.size)
        assertTrue(verifyEs256(publicKey, "${parts[0]}.${parts[1]}", signature))
        val canonical = Base64.getUrlEncoder().withoutPadding()
        for (segment in parts) {
            assertEquals(segment, canonical.encodeToString(Base64.getUrlDecoder().decode(segment)))
        }
    }

    @Test
    fun issueTrial_dayIsCountedInSaoPauloNotInUtc() {
        // 19/12 23:30 em SP já é 20/12 02:30 em UTC: o "dia da emissão" é 19/12.
        val lateEvening = Instant.parse("2026-12-20T02:30:00Z")
        assertEquals(
            Instant.parse("2026-12-27T02:59:59Z"),
            issuerAt(lateEvening).issueTrial(deviceA).expiresAt,
        )
        // 20/12 00:00 em SP (03:00 UTC) já é o dia 20: vence um dia depois.
        val midnight = Instant.parse("2026-12-20T03:00:00Z")
        assertEquals(
            Instant.parse("2026-12-28T02:59:59Z"),
            issuerAt(midnight).issueTrial(deviceA).expiresAt,
        )
        // E o vencimento cai sempre em 23:59:59 locais.
        val local = issuerAt(lateEvening).issueTrial(deviceA).expiresAt.atZone(saoPaulo)
        assertEquals(23, local.hour)
        assertEquals(59, local.minute)
        assertEquals(59, local.second)
    }

    @Test
    fun issueTrial_customDaysAndBounds() {
        assertEquals(
            Instant.parse("2026-12-21T02:59:59Z"),
            issuerAt(noon).issueTrial(deviceA, 1).expiresAt,
        )
        assertEquals(
            Instant.parse("2027-01-19T02:59:59Z"),
            issuerAt(noon).issueTrial(deviceA, 30).expiresAt,
        )
        for (bad in listOf(0, -1, 31, 365, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertThrows("dias=$bad deve ser recusado", IllegalArgumentException::class.java) {
                issuerAt(noon).issueTrial(deviceA, bad)
            }
        }
    }

    // ---------------------------------------------------------------- o app aceita / recusa

    @Test
    fun trialToken_passesAppVerifierBeforeExpiryAndFailsAfter() {
        val trial = issuerAt(noon).issueTrial(deviceA)

        assertTrue(appVerifierAccepts(trial.token, deviceA, noon))
        assertTrue(appVerifierAccepts(trial.token, deviceA, trial.expiresAt.minusSeconds(1)))
        // O verifier exige expiry.isAfter(now): no próprio instante do vencimento já falha.
        assertFalse(appVerifierAccepts(trial.token, deviceA, trial.expiresAt))
        assertFalse(appVerifierAccepts(trial.token, deviceA, trial.expiresAt.plusSeconds(1)))
        // Outro aparelho e outra chave nunca passam.
        assertFalse(appVerifierAccepts(trial.token, deviceB, noon))
        val otherKey = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public
        assertFalse(appVerifierAccepts(trial.token, deviceA, noon, key = otherKey))
    }

    @Test
    fun permanentToken_stillPassesAppVerifierForever() {
        val token = issuerAt(noon).issue(deviceA)
        assertTrue(appVerifierAccepts(token, deviceA, noon))
        assertTrue(appVerifierAccepts(token, deviceA, Instant.parse("2099-01-01T00:00:00Z")))
    }

    // ---------------------------------------------------------------- linha de comando

    @Test
    fun cli_gerarTeste_emitsOnlyTokenOnStdoutAndExpiryOnStderr() {
        val dir = newVault("cofre-teste")
        val run = cli(dir, "gerar", "--teste", "--cliente", "Adega do Zé", DeviceCode.format(deviceA))

        assertEquals(run.err, 0, run.code)
        val outLines = run.out.trim().lines()
        assertEquals("stdout é SÓ o token", 1, outLines.size)
        assertEquals(3, outLines[0].split('.').size)
        assertTrue("a linha de vencimento vai para stderr", run.err.contains("vence em 26/12/2026"))
        assertFalse("sem aviso de repetição no primeiro teste", run.err.contains("já fez teste"))

        val claims = claimsOf(outLines[0])
        assertEquals("trial", claims["plan"])
        assertEquals("trialing", claims["status"])
        assertEquals(deviceA.toString(), claims["deviceId"])
        assertEquals("2026-12-19T15:30:00Z", claims["issuedAt"])
        assertEquals("2026-12-27T02:59:59Z", claims["expiresAt"])
        assertTrue(appVerifierAccepts(outLines[0], deviceA, noon, key = vaultKeys.getValue(dir)))
        assertFalse(appVerifierAccepts(outLines[0], deviceA, Instant.parse("2026-12-27T02:59:59Z"), key = vaultKeys.getValue(dir)))

        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(listOf("data", "cliente", "codigo_aparelho", "license_id", "codigo_ativacao", "tipo", "vence"), rows[0])
        assertEquals(2, rows.size)
        assertEquals(7, rows[1].size)
        assertEquals("Adega do Zé", rows[1][1])
        assertEquals(DeviceCode.format(deviceA), rows[1][2])
        assertEquals(outLines[0], rows[1][4])
        assertEquals("teste", rows[1][5])
        assertEquals("vence sai do próprio expiresAt do token", claims["expiresAt"], rows[1][6])
    }

    @Test
    fun cli_gerarTeste_diasCustomAndAfterEqualsSyntax() {
        val dir = newVault("cofre-dias")
        val a = cli(dir, "gerar", "--teste", "--dias", "3", DeviceCode.format(deviceA))
        assertEquals(a.err, 0, a.code)
        assertEquals("2026-12-23T02:59:59Z", claimsOf(a.out.trim())["expiresAt"])

        val b = cli(dir, "gerar", "--teste", "--dias=30", DeviceCode.format(deviceB))
        assertEquals(b.err, 0, b.code)
        assertEquals("2027-01-19T02:59:59Z", claimsOf(b.out.trim())["expiresAt"])
    }

    @Test
    fun cli_gerarTeste_diasOutOfRangeOrInvalidIsRefusedAndWritesNothing() {
        val dir = newVault("cofre-dias-ruim")
        for (bad in listOf("0", "31", "-5", "abc", "7.5", "99999999999", "+7", "07", "007", " 7", "7 ", "７")) {
            val run = cli(dir, "gerar", "--teste", "--dias", bad, DeviceCode.format(deviceA))
            assertEquals("--dias $bad", 1, run.code)
            assertEquals("--dias $bad não pode emitir código", "", run.out)
            assertTrue("--dias $bad explica o erro", run.err.contains("--dias"))
        }
        assertFalse("nada foi registrado", File(dir, KeyVault.REGISTER_FILE).exists())
    }

    @Test
    fun cli_gerarDiasWithoutTesteRequiresTesteMessage() {
        val dir = newVault("cofre-dias-sem-teste")
        val run = cli(dir, "gerar", "--dias", "3", DeviceCode.format(deviceA))
        assertEquals(1, run.code)
        assertEquals("", run.out)
        assertEquals("A opção --dias no comando gerar só pode ser usada junto com --teste.", run.err.trim())
        assertFalse(File(dir, KeyVault.REGISTER_FILE).exists())
    }

    @Test
    fun cli_testeFlagOnOtherCommandsIsRefused() {
        val dir = newVault("cofre-teste-outros")
        assertEquals(1, cli(dir, "nova-chave", "outra", "--teste").code)
        assertEquals(1, cli(dir, "atualizacao-chaves", "--teste").code)
        assertEquals(
            1,
            cli(dir, "atualizacao-manifesto", "--teste", "--apk", "a", "--metadata", "b", "--url", "c", "--saida", "d").code,
        )
    }

    @Test
    fun cli_gerarPermanent_isUnchangedAndRecordsTipoPermanente() {
        val dir = newVault("cofre-perm")
        val run = cli(dir, "gerar", DeviceCode.format(deviceA))
        assertEquals(run.err, 0, run.code)
        assertEquals("permanente não escreve nada em stderr", "", run.err)
        val token = run.out.trim()
        val licenseId = claimsOf(token)["licenseId"] as String
        assertEquals(
            """{"version":1,"licenseId":"$licenseId","businessId":"$deviceA","deviceId":"$deviceA","plan":"lifetime","status":"active","issuedAt":"2026-12-19T15:30:00Z","expiresAt":null}""",
            String(Base64.getUrlDecoder().decode(token.split('.')[1]), Charsets.UTF_8),
        )
        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(7, rows[1].size)
        assertEquals("permanente", rows[1][5])
        assertEquals("", rows[1][6])
    }

    // ---------------------------------------------------------------- teste repetido

    @Test
    fun cli_gerarTeste_secondTrialOfSameDeviceWarnsOnStderrButStillIssues() {
        val dir = newVault("cofre-repetido")
        val first = cli(dir, "gerar", "--teste", DeviceCode.format(deviceA), now = Instant.parse("2026-12-10T12:00:00Z"))
        assertEquals(first.err, 0, first.code)
        assertFalse(first.err.contains("já fez teste"))

        // 23:30 em SP no dia 19 é dia 20 em UTC: a data do aviso é a de São Paulo.
        val second = cli(dir, "gerar", "--teste", DeviceCode.format(deviceA), now = Instant.parse("2026-12-20T02:30:00Z"))
        assertEquals(second.err, 0, second.code)
        assertTrue(second.err, second.err.contains("já fez teste em 10/12/2026"))
        assertEquals("stdout continua SÓ o token", 1, second.out.trim().lines().size)
        assertEquals(3, second.out.trim().split('.').size)
        assertFalse(second.out.contains("já fez teste"))
        assertEquals("gera mesmo assim: 3 linhas (cabeçalho + 2 testes)", 3, readCsv(File(dir, KeyVault.REGISTER_FILE)).size)

        val third = cli(dir, "gerar", "--teste", DeviceCode.format(deviceA), now = Instant.parse("2026-12-21T12:00:00Z"))
        assertEquals(0, third.code)
        assertTrue(third.err, third.err.contains("já fez teste 2 vezes"))
        assertTrue(third.err, third.err.contains("o último em 19/12/2026"))
    }

    @Test
    fun cli_gerarTeste_otherDeviceAndPermanentDoNotTriggerTheWarning() {
        val dir = newVault("cofre-repetido-outro")
        assertEquals(0, cli(dir, "gerar", "--teste", DeviceCode.format(deviceA)).code)

        val other = cli(dir, "gerar", "--teste", DeviceCode.format(deviceB))
        assertEquals(0, other.code)
        assertFalse(other.err, other.err.contains("já fez teste"))

        // Quem comprou depois do teste (permanente do mesmo aparelho) não leva aviso e não é barrado.
        val permanent = cli(dir, "gerar", DeviceCode.format(deviceA))
        assertEquals(0, permanent.code)
        assertEquals("", permanent.err)

        // Um permanente antigo do aparelho B NÃO conta como teste anterior.
        val dir2 = newVault("cofre-so-permanente")
        assertEquals(0, cli(dir2, "gerar", DeviceCode.format(deviceB)).code)
        val trialAfterSale = cli(dir2, "gerar", "--teste", DeviceCode.format(deviceB))
        assertEquals(0, trialAfterSale.code)
        assertFalse(trialAfterSale.err.contains("já fez teste"))
    }

    @Test
    fun cli_gerarTeste_unreadableRegisterSaysCouldNotCheckAndStillTriesTheRest() {
        val dir = newVault("cofre-registro-pasta")
        File(dir, KeyVault.REGISTER_FILE).mkdirs() // não dá para ler nem gravar
        val run = cli(dir, "gerar", "--teste", DeviceCode.format(deviceA))
        // Gravar falha (pasta no lugar do arquivo): nenhum código sai, e o motivo da conferência aparece.
        assertEquals(1, run.code)
        assertEquals("", run.out)
        assertTrue(run.err, run.err.contains("não consegui conferir", ignoreCase = true))
    }

    // ---------------------------------------------------------------- registro: colunas novas

    @Test
    fun record_oldFiveColumnFileKeepsItsHeaderAndKeepsReceivingRows() {
        val dir = File(tempFolder.root, "cofre-antigo")
        dir.mkdirs()
        val oldHeader = "data,cliente,codigo_aparelho,license_id,codigo_ativacao"
        val oldRow = "2026-12-01T10:00:00Z,Antigo,CODIGO-ANTIGO,lic-antiga,tok.antigo.sig"
        val oldBytes = ("\uFEFF$oldHeader\n$oldRow\n").toByteArray(Charsets.UTF_8)
        File(dir, KeyVault.REGISTER_FILE).writeBytes(oldBytes)

        val vault = KeyVault(dir)
        vault.record("CODIGO-NOVO", "lic-nova", "tok.novo.sig", cliente = "Novo", tipo = "teste", vence = "2026-12-27T02:59:59Z")
        vault.record("CODIGO-NOVO2", "lic-nova2", "tok.novo2.sig")

        val after = File(dir, KeyVault.REGISTER_FILE).readBytes()
        assertTrue("o conteúdo antigo fica intacto, byte a byte", after.copyOfRange(0, oldBytes.size).contentEquals(oldBytes))
        val text = String(after, Charsets.UTF_8)
        assertEquals("só um cabeçalho", 1, text.lines().count { it.contains("codigo_aparelho") })
        assertFalse("cabeçalho antigo não é reescrito para 7 colunas", text.contains("codigo_ativacao,tipo,vence"))
        assertEquals(1, text.count { it == '\uFEFF' })

        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(4, rows.size)
        assertEquals(5, rows[1].size)
        assertEquals(7, rows[2].size)
        assertEquals(listOf("teste", "2026-12-27T02:59:59Z"), rows[2].drop(5))
        assertEquals(listOf("permanente", ""), rows[3].drop(5))
    }

    @Test
    fun record_newFileGetsSevenColumnHeaderWithTipoAndVenceAtTheEnd() {
        assertEquals("data,cliente,codigo_aparelho,license_id,codigo_ativacao,tipo,vence", KeyVault.CSV_HEADER)
        val dir = File(tempFolder.root, "cofre-novo")
        KeyVault(dir).record("C", "l", "t")
        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(KeyVault.CSV_HEADER.split(','), rows[0])
        assertEquals(listOf("permanente", ""), rows[1].drop(5))
    }

    @Test
    fun record_rejectsUnknownTipo() {
        val dir = File(tempFolder.root, "cofre-tipo-ruim")
        assertThrows(IllegalArgumentException::class.java) {
            KeyVault(dir).record("C", "l", "t", tipo = "gratis")
        }
        assertFalse(File(dir, KeyVault.REGISTER_FILE).exists())
    }

    // ---------------------------------------------------------------- leitor do "teste repetido"

    private fun trialToken(device: UUID, now: Instant) = issuerAt(now).issueTrial(device).token
    private fun registerFile(name: String) = File(File(tempFolder.root, name).also { it.mkdirs() }, KeyVault.REGISTER_FILE)
    private fun vaultOf(file: File) = KeyVault(file.parentFile)

    private val jan = Instant.parse("2026-12-10T12:00:00Z")

    @Test
    fun reader_findsTokenWhateverTheSeparatorHeaderBomOrLineEnding() {
        val token = trialToken(deviceA, jan)
        val layouts = mapOf(
            "ponto-e-virgula" to "\uFEFFdata;cliente;codigo;lic;token\r\n2026-12-10;Zé;COD;lic;$token\r\n",
            "tab-sem-cabecalho" to "x\t$token\ty\n",
            "so-CR" to "lixo\r$token\rmais lixo\r",
            "aspas" to "a,\"$token\",b\n",
            "sem-quebra-no-fim" to "a,b,$token",
            "espacos" to "   $token   \n",
        )
        for ((name, content) in layouts) {
            val file = registerFile("leitor-$name")
            file.writeBytes(content.toByteArray(Charsets.UTF_8))
            val found = vaultOf(file).previousTrials(deviceA)
            assertEquals(name, TrialHistory.Found(latestIssuedAt = jan, count = 1), found)
        }
    }

    @Test
    fun reader_prefixIsTheSameOneTheAppAnchorsOn() {
        assertEquals("eyJhbGciOiJFUzI1NiIs", TrialRegisterReader.TOKEN_PREFIX)
        assertTrue(issuerAt(jan).issueTrial(deviceA).token.startsWith(TrialRegisterReader.TOKEN_PREFIX))
    }

    @Test
    fun reader_findsTokenInUtf16FileSavedByExcel() {
        val token = trialToken(deviceA, jan)
        val text = "data\tcliente\ttoken\r\n2026-12-10\tJosé\t$token\r\n"
        for ((name, bytes) in mapOf(
            "utf16le" to byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE),
            "utf16be" to byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE),
            "latin1" to ("Zé;" + token).toByteArray(Charsets.ISO_8859_1),
        )) {
            val file = registerFile("leitor-$name")
            file.writeBytes(bytes)
            assertEquals(name, TrialHistory.Found(jan, 1), vaultOf(file).previousTrials(deviceA))
        }
    }

    @Test
    fun reader_ignoresOtherDevicePermanentAndGarbageButKeepsReadingAfterThem() {
        val good = trialToken(deviceA, jan)
        val goodLater = trialToken(deviceA, Instant.parse("2026-12-12T12:00:00Z"))
        val other = trialToken(deviceB, jan)
        val permanent = issuerAt(jan).issue(deviceA)
        val truncated = good.substring(0, good.lastIndexOf('.'))
        val brokenPayload = good.split('.').let { "${it[0]}.@@@${it[1]}.${it[2]}" }
        val notJsonPayload = "eyJhbGciOiJFUzI1NiIs.${Base64.getUrlEncoder().withoutPadding().encodeToString("nada".toByteArray())}.AAAA"
        val file = registerFile("leitor-lixo")
        file.writeText(
            "\uFEFFcabecalho qualquer\n" +
                "x,$other\n" +
                "x,$permanent\n" +
                "x,$truncated\n" +
                "x,$brokenPayload\n" +
                "x,$notJsonPayload\n" +
                "x,eyJhbGciOiJFUzI1NiIs\n" +
                "x,$good\n" +
                "linha com $goodLater e $other juntos\n",
            Charsets.UTF_8,
        )
        assertEquals(
            TrialHistory.Found(latestIssuedAt = Instant.parse("2026-12-12T12:00:00Z"), count = 2),
            vaultOf(file).previousTrials(deviceA),
        )
        assertEquals(TrialHistory.Found(jan, 1), vaultOf(file).previousTrials(deviceB))
        assertEquals(TrialHistory.None, vaultOf(file).previousTrials(UUID.randomUUID()))
    }

    @Test
    fun reader_missingEmptyAndBinaryFilesAreNoneNotErrors() {
        val dir = File(tempFolder.root, "leitor-vazio").also { it.mkdirs() }
        assertEquals(TrialHistory.None, KeyVault(dir).previousTrials(deviceA)) // arquivo não existe
        File(dir, KeyVault.REGISTER_FILE).writeBytes(ByteArray(0))
        assertEquals(TrialHistory.None, KeyVault(dir).previousTrials(deviceA))
        File(dir, KeyVault.REGISTER_FILE).writeBytes(ByteArray(5_000) { (it * 31).toByte() })
        assertEquals(TrialHistory.None, KeyVault(dir).previousTrials(deviceA))
    }

    @Test
    fun reader_cannotReadMeansUnknownNeverNone() {
        val file = registerFile("leitor-ilegivel")
        file.mkdirs() // diretório no lugar do arquivo: leitura falha
        assertEquals(TrialHistory.Unknown, vaultOf(file).previousTrials(deviceA))
    }

    @Test
    fun reader_hugeLineIsCappedAndHugeFileIsUnknown() {
        val good = trialToken(deviceA, jan)
        val huge = "A".repeat(2_000_000)
        val withGood = registerFile("leitor-linha-enorme")
        withGood.writeText("x,$huge\nx,$good\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Found(jan, 1), vaultOf(withGood).previousTrials(deviceA))

        val onlyHuge = registerFile("leitor-so-linha-enorme")
        onlyHuge.writeText("x,$huge\n", Charsets.UTF_8)
        assertEquals("não deu para conferir tudo", TrialHistory.Unknown, vaultOf(onlyHuge).previousTrials(deviceA))

        val hugeFile = registerFile("leitor-arquivo-enorme")
        RandomAccessFile(hugeFile, "rw").use { it.setLength(40L * 1024 * 1024) }
        assertEquals(TrialHistory.Unknown, vaultOf(hugeFile).previousTrials(deviceA))

        // UTF-16BE sem quebra de linha final (streaming descarta NULs sem boxing e processa EOF).
        val utf16Be = registerFile("leitor-utf16be-eof")
        val content = "cab;Zé\rsem-quebra;$good"
        utf16Be.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + content.toByteArray(Charsets.UTF_16BE))
        assertEquals(TrialHistory.Found(jan, 1), vaultOf(utf16Be).previousTrials(deviceA))
    }

    @Test
    fun reader_ignoresForgedTrialTokenInClienteColumnAcrossFormatsAndQuotes() {
        val forged = trialToken(deviceA, Instant.parse("2026-12-18T12:00:00Z"))
        val forgedMultiline = trialToken(deviceA, Instant.parse("2026-12-19T12:00:00Z"))
        val real = trialToken(deviceA, jan)

        val file7 = registerFile("leitor-forjado-7col")
        file7.writeText(
            "\uFEFF${KeyVault.CSV_HEADER}\n" +
                "2026-12-10T12:00:00Z,$forged,COD,lic-1,,teste,\n" +
                "2026-12-10T12:00:00Z,\"Zé, $forged \"\"vip\"\"\",COD,lic-2,$real,teste,\n" +
                "2026-12-10T12:00:00Z,\"Zé\n2026-12-19,fake,COD,lic-3,$forgedMultiline,teste,\r\n\",COD,lic-4,,teste,\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(file7).previousTrials(deviceA))

        val fileSemi = registerFile("leitor-forjado-semi")
        fileSemi.writeText("data;cliente;token\r\n2026-12-10;\"$forged; lixo\";$real\r\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(fileSemi).previousTrials(deviceA))

        val fileTab = registerFile("leitor-forjado-tab")
        fileTab.writeText("data\tcliente\ttoken\n2026-12-10\t$forged\t\n", Charsets.UTF_8)
        assertEquals(TrialHistory.None, vaultOf(fileTab).previousTrials(deviceA))

        val fileNoHeader5 = registerFile("leitor-forjado-5col")
        fileNoHeader5.writeText("2026-12-10,\"Cliente, $forged\",COD,lic-1,$real\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(fileNoHeader5).previousTrials(deviceA))
    }

    @Test
    fun reader_rejectsAmbiguousHeaderAndUnclosedQuote() {
        val good = trialToken(deviceA, jan)
        val dupHeader = registerFile("leitor-dup-cab")
        dupHeader.writeText("data,cliente,codigo_ativacao,lic,codigo_ativacao\n2026-12-10,Zé,$good,l,\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Unknown, vaultOf(dupHeader).previousTrials(deviceA))

        val unclosed = registerFile("leitor-aspa-aberta")
        unclosed.writeText("${KeyVault.CSV_HEADER}\n2026-12-10,\"Zé,COD,lic,$good,teste,\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Unknown, vaultOf(unclosed).previousTrials(deviceA))
    }

    @Test
    fun reader_respectsSepDirectiveAndRejectsUnclosedQuoteInHeaderless() {
        val forged = trialToken(deviceA, Instant.parse("2026-12-18T12:00:00Z"))
        val real = trialToken(deviceA, jan)

        val sepComma = registerFile("leitor-sep-comma")
        sepComma.writeText(
            "sep=,\r\n${KeyVault.CSV_HEADER}\r\n" +
                "2026-12-10T12:00:00Z,$forged,COD,lic-1,$real,teste,\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(sepComma).previousTrials(deviceA))

        val sepSemi = registerFile("leitor-sep-semi")
        sepSemi.writeText(
            "\uFEFFsep=;\r\ndata;cliente;token\r\n2026-12-10;\"$forged\";$real\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(sepSemi).previousTrials(deviceA))

        val sepTab = registerFile("leitor-sep-tab")
        sepTab.writeText(
            "SEP=\t\r\ndata\tcliente\ttoken\r\n2026-12-10\t$forged\t\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.None, vaultOf(sepTab).previousTrials(deviceA))

        val sepSemiWinsTie = registerFile("leitor-sep-semi-tie")
        sepSemiWinsTie.writeText(
            "sep=;\r\ndata;cliente,obs,extra;token\r\n2026-12-10;$forged;$real\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(sepSemiWinsTie).previousTrials(deviceA))

        val sepSemiBlankThenHeader = registerFile("leitor-sep-semi-blank")
        sepSemiBlankThenHeader.writeText(
            "\r\n\uFEFFsep=;\r\n\r\ndata;cliente,obs,extra;token\r\n2026-12-10;$forged;\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.None, vaultOf(sepSemiBlankThenHeader).previousTrials(deviceA))

        val sepConflict = registerFile("leitor-sep-conflict")
        sepConflict.writeText(
            "sep=;\r\nsep=,\r\ndata;cliente;token\r\n2026-12-10;$forged;$real\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.Unknown, vaultOf(sepConflict).previousTrials(deviceA))

        val headerlessUnclosed = registerFile("leitor-hl-aspa")
        headerlessUnclosed.writeText("a,b\n2026-12-10,\"sem-fechar,c\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Unknown, vaultOf(headerlessUnclosed).previousTrials(deviceA))

        val headerlessTrailingQuote = registerFile("leitor-hl-aspa-dupla")
        headerlessTrailingQuote.writeText("a,b\n2026-12-10,\"sem-fechar\"\"\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Unknown, vaultOf(headerlessTrailingQuote).previousTrials(deviceA))

        val headerlessClosedAtEol = registerFile("leitor-hl-aspa-fechada")
        headerlessClosedAtEol.writeText("a,b\n\"$real\",\"ok\"\n", Charsets.UTF_8)
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(headerlessClosedAtEol).previousTrials(deviceA))
    }

    @Test
    fun reader_skipsWhitespaceOnlyLeadingLinesBeforeHeader() {
        val forged = trialToken(deviceA, Instant.parse("2026-12-18T12:00:00Z"))
        val real = trialToken(deviceA, jan)

        val bomSpaces = registerFile("leitor-bom-espacos")
        bomSpaces.writeText(
            "\uFEFF   \r\n" +
                "${KeyVault.CSV_HEADER}\r\n" +
                "2026-12-10T12:00:00Z,$forged,COD,lic-1,,teste,\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.None, vaultOf(bomSpaces).previousTrials(deviceA))

        val spaceThenHeader = registerFile("leitor-espaco-antes-cab")
        spaceThenHeader.writeText(
            " \n\t \r\n" +
                "${KeyVault.CSV_HEADER}\r\n" +
                "2026-12-10T12:00:00Z,$forged,COD,lic-1,$real,teste,\r\n",
            Charsets.UTF_8,
        )
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(spaceThenHeader).previousTrials(deviceA))
    }

    @Test
    fun reader_decodesUtf16ProperlyWithoutLowByteQuoteConfusionAndRejectsCorruptUtf16() {
        val forged = trialToken(deviceA, Instant.parse("2026-12-18T12:00:00Z"))
        val real = trialToken(deviceA, jan)
        val csv = "${KeyVault.CSV_HEADER}\r\n" +
            "2026-12-10T12:00:00Z,\"Salão™, Centro\",COD,lic-1,$real,teste,\r\n" +
            "2026-12-10T12:00:00Z,Salão™ $forged • Centro,COD,lic-2,,teste,\r\n"

        val utf16Le = registerFile("leitor-utf16le-tm")
        utf16Le.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + csv.toByteArray(Charsets.UTF_16LE))
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(utf16Le).previousTrials(deviceA))

        val utf16Be = registerFile("leitor-utf16be-tm")
        utf16Be.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + csv.toByteArray(Charsets.UTF_16BE))
        assertEquals(TrialHistory.Found(latestIssuedAt = jan, count = 1), vaultOf(utf16Be).previousTrials(deviceA))

        val oddLe = registerFile("leitor-utf16le-impar")
        oddLe.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + csv.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0x41))
        assertEquals(TrialHistory.Unknown, vaultOf(oddLe).previousTrials(deviceA))

        val oddBe = registerFile("leitor-utf16be-impar")
        oddBe.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + csv.toByteArray(Charsets.UTF_16BE) + byteArrayOf(0x41))
        assertEquals(TrialHistory.Unknown, vaultOf(oddBe).previousTrials(deviceA))

        val badSurrogate = registerFile("leitor-utf16le-surrogate")
        badSurrogate.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte(), 0x61, 0x00))
        assertEquals(TrialHistory.Unknown, vaultOf(badSurrogate).previousTrials(deviceA))

        // UTF-32LE (FF FE 00 00) e UTF-32BE (00 00 FE FF) não são suportados: falham fechados (Unknown).
        val utf32Le = registerFile("leitor-utf32le")
        utf32Le.writeBytes(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00) +
                csv.toByteArray(java.nio.charset.Charset.forName("UTF-32LE")),
        )
        assertEquals(TrialHistory.Unknown, vaultOf(utf32Le).previousTrials(deviceA))

        val utf32Be = registerFile("leitor-utf32be")
        utf32Be.writeBytes(
            byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte()) +
                csv.toByteArray(java.nio.charset.Charset.forName("UTF-32BE")),
        )
        assertEquals(TrialHistory.Unknown, vaultOf(utf32Be).previousTrials(deviceA))
    }

    // ---------------------------------------------------------------- apoio

    private class Run(val code: Int, val out: String, val err: String)

    private val vaultKeys = mutableMapOf<File, PublicKey>()

    private fun newVault(name: String): File = File(tempFolder.root, name).also {
        val spki = KeyVault(it).create(kid)
        vaultKeys[it] = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spki)))
    }

    private fun cli(dir: File, vararg args: String, now: Instant = noon): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(
            args = arrayOf(*args, "--pasta", dir.absolutePath),
            out = PrintStream(out, true, Charsets.UTF_8),
            err = PrintStream(err, true, Charsets.UTF_8),
            clock = { now },
        )
        return Run(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun claimsOf(token: String): Map<String, Any?> =
        SimpleJson.parseObject(String(Base64.getUrlDecoder().decode(token.split('.')[1]), Charsets.UTF_8))

    private fun verifyEs256(key: PublicKey, signingInput: String, signature: ByteArray): Boolean =
        Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(key)
            update(signingInput.toByteArray(Charsets.US_ASCII))
            verify(signature)
        }

    /**
     * Réplica das regras de `LicenseVerifier.verify` do app (android-app, não visível daqui porque usa org.json):
     * cabeçalho/claims com exatamente as chaves esperadas, ES256 com a chave fixada pelo kid, aparelho igual,
     * plano trial/monthly/lifetime, emissão não no futuro (+300 s) e, fora do vitalício, `expiresAt` depois de
     * `now` e da emissão.
     */
    private fun appVerifierAccepts(
        token: String,
        device: UUID,
        now: Instant,
        key: PublicKey = publicKey,
    ): Boolean = try {
        val parts = token.split('.')
        require(parts.size == 3)
        val decoder = Base64.getUrlDecoder()
        val header = SimpleJson.parseObject(String(decoder.decode(parts[0]), Charsets.UTF_8))
        require(header.keys == setOf("alg", "typ", "kid"))
        require(header["alg"] == "ES256" && header["typ"] == "JWT" && header["kid"] == kid)
        val signature = decoder.decode(parts[2])
        require(signature.size == 64)
        require(verifyEs256(key, "${parts[0]}.${parts[1]}", signature))
        val claims = SimpleJson.parseObject(String(decoder.decode(parts[1]), Charsets.UTF_8))
        require(
            claims.keys == setOf("version", "licenseId", "businessId", "deviceId", "plan", "status", "issuedAt", "expiresAt"),
        )
        require((claims["version"] as? Number)?.toInt() == 1)
        require(UUID.fromString(claims["businessId"] as String) == device)
        require(UUID.fromString(claims["deviceId"] as String) == device)
        val plan = claims["plan"] as String
        val status = claims["status"] as String
        require(plan in setOf("trial", "monthly", "lifetime"))
        require(status in setOf("trialing", "active", "past_due"))
        val issued = Instant.parse(claims["issuedAt"] as String)
        require(!issued.isAfter(now.plusSeconds(300)))
        val expiry = (claims["expiresAt"] as String?)?.let(Instant::parse)
        if (plan == "lifetime") {
            require(status == "active" && expiry == null)
        } else {
            require(expiry != null && expiry.isAfter(now) && expiry.isAfter(issued))
        }
        true
    } catch (_: Exception) {
        false
    }

    /** Lê o CSV como o Excel lê: aspas protegem vírgulas e quebras; "" é uma aspa; BOM é ignorado. */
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
}
