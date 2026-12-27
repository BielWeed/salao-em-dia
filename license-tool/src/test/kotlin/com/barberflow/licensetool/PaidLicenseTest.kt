package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import com.sun.nio.file.ExtendedOpenOption
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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

/**
 * Códigos PAGOS com prazo (`gerar --meses 1|3|6`): vencimento por mês de calendário em São Paulo, renovação
 * que SOMA a partir de pago válido, registro ilegível que IMPEDE gerar, `--do-zero`, `--consultar` que não grava,
 * aviso de aparelho permanente, regras do LicenseVerifier do app e a prova de que permanente e teste não mudaram.
 */
class PaidLicenseTest {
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
    private val noon = Instant.parse("2026-12-19T15:30:00Z") // 12:30 em São Paulo, 19/12/2026
    private val unreadableMessage = "Nao consegui ler o registro de vendas. Feche o Excel e tente de novo."

    private fun issuerAt(now: Instant, ids: () -> UUID = UUID::randomUUID) = ActivationIssuer(
        kid = kid,
        privateKey = privateKey,
        clock = { now },
        ids = ids,
    )

    // ---------------------------------------------------------------- permanente e teste: byte-idênticos

    @Test
    fun issue_permanentAndTrialRemainByteForByteIdentical() {
        val goldenKid = "bf-venda-golden"
        val device = UUID.fromString("11111111-2222-4333-8444-555555555555")
        val licenseId = UUID.fromString("30000000-0000-4000-8000-000000000001")
        val now = Instant.parse("2026-12-15T15:30:00Z")
        val issuer = ActivationIssuer(goldenKid, privateKey, clock = { now }, ids = { licenseId })

        // Valor congelado do código permanente ANTERIOR ao teste grátis (mesmo do TrialLicenseTest).
        val goldenPermanent = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpXVCIsImtpZCI6ImJmLXZlbmRhLWdvbGRlbiJ9." +
            "eyJ2ZXJzaW9uIjoxLCJsaWNlbnNlSWQiOiIzMDAwMDAwMC0wMDAwLTQwMDAtODAwMC0wMDAwMDAwMDAwMDEiLCJidXNpbmVzc0lkIjoiMTExMTExMTEtMjIyMi00MzMzLTg0NDQtNTU1NTU1NTU1NTU1IiwiZGV2aWNlSWQiOiIxMTExMTExMS0yMjIyLTQzMzMtODQ0NC01NTU1NTU1NTU1NTUiLCJwbGFuIjoibGlmZXRpbWUiLCJzdGF0dXMiOiJhY3RpdmUiLCJpc3N1ZWRBdCI6IjIwMjYtMTItMTVUMTU6MzA6MDBaIiwiZXhwaXJlc0F0IjpudWxsfQ"
        val permanentParts = issuer.issue(device).split('.')
        assertEquals(3, permanentParts.size)
        assertEquals(goldenPermanent, "${permanentParts[0]}.${permanentParts[1]}")
        assertTrue(verifyEs256(publicKey, "${permanentParts[0]}.${permanentParts[1]}", Base64.getUrlDecoder().decode(permanentParts[2])))

        // Teste: cabeçalho e claims literais (corpo assinado byte a byte), como no commit do teste grátis.
        val trial = issuer.issueTrial(device)
        val trialParts = trial.token.split('.')
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val expectedHeader = """{"alg":"ES256","typ":"JWT","kid":"$goldenKid"}"""
        val expectedClaims =
            """{"version":1,"licenseId":"$licenseId","businessId":"$device","deviceId":"$device","plan":"trial","status":"trialing","issuedAt":"2026-12-15T15:30:00Z","expiresAt":"2026-12-23T02:59:59Z"}"""
        assertEquals(
            encoder.encodeToString(expectedHeader.toByteArray(Charsets.UTF_8)) + "." +
                encoder.encodeToString(expectedClaims.toByteArray(Charsets.UTF_8)),
            "${trialParts[0]}.${trialParts[1]}",
        )
        assertTrue(verifyEs256(publicKey, "${trialParts[0]}.${trialParts[1]}", Base64.getUrlDecoder().decode(trialParts[2])))
    }

    // ---------------------------------------------------------------- emissão paga e calendário

    @Test
    fun issuePaid_hasExactContractSameKeyKidAndFieldOrder() {
        val licenseId = UUID.fromString("30000000-0000-4000-8000-0000000000bb")
        val paid = issuerAt(noon, ids = { licenseId }).issuePaid(deviceA, months = 1)

        // 19/12/2026 + 1 mês = 19/01/2027 às 23:59:59 SP = 20/01/2027 02:59:59 UTC.
        assertEquals(noon, paid.issuedAt)
        assertEquals(Instant.parse("2027-01-20T02:59:59Z"), paid.expiresAt)

        val parts = paid.token.split('.')
        assertEquals(3, parts.size)
        assertTrue(paid.token.startsWith("eyJhbGciOiJFUzI1NiIs"))
        assertEquals(
            """{"alg":"ES256","typ":"JWT","kid":"$kid"}""",
            String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8),
        )
        assertEquals(
            """{"version":1,"licenseId":"$licenseId","businessId":"$deviceA","deviceId":"$deviceA","plan":"monthly","status":"active","issuedAt":"2026-12-19T15:30:00Z","expiresAt":"2027-01-20T02:59:59Z"}""",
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
    fun paidToken_followsTheAppVerifierRules() {
        val paid = issuerAt(noon).issuePaid(deviceA, 1)

        assertTrue(appVerifierAccepts(paid.token, deviceA, noon))
        // Até 1 segundo antes do vencimento ainda vale.
        assertTrue(appVerifierAccepts(paid.token, deviceA, paid.expiresAt.minusSeconds(1)))
        // No instante do vencimento (expiry.isAfter(now)) e depois, não.
        assertFalse(appVerifierAccepts(paid.token, deviceA, paid.expiresAt))
        assertFalse(appVerifierAccepts(paid.token, deviceA, paid.expiresAt.plusSeconds(1)))
        // Outro aparelho e outra chave nunca passam.
        assertFalse(appVerifierAccepts(paid.token, deviceB, noon))
        val otherKey = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public
        assertFalse(appVerifierAccepts(paid.token, deviceA, noon, key = otherKey))
        // App ANTIGO (0.2.5/0.2.6): fixa o relógio em 9999-01-01, então plano com vencimento é recusado ali;
        // o permanente continua passando com esse mesmo relógio (é por isso que o .bat avisa a versão 0.2.7).
        val oldAppClock = Instant.parse("9999-01-01T00:00:00Z")
        assertFalse(appVerifierAccepts(paid.token, deviceA, oldAppClock))
        assertTrue(appVerifierAccepts(issuerAt(noon).issue(deviceA), deviceA, oldAppClock))
    }

    @Test
    fun issuePaid_calendarMonths_1_3_6_includingEndOfMonthLeapYearAndYearRollover() {
        // 1, 3 e 6 meses com virada de ano (19/12/2026).
        assertEquals(Instant.parse("2027-01-20T02:59:59Z"), issuerAt(noon).issuePaid(deviceA, 1).expiresAt)
        assertEquals(Instant.parse("2027-03-20T02:59:59Z"), issuerAt(noon).issuePaid(deviceA, 3).expiresAt)
        assertEquals(Instant.parse("2027-06-20T02:59:59Z"), issuerAt(noon).issuePaid(deviceA, 6).expiresAt)

        // 31/01/2027 + 1 mês = 28/02/2027 às 23:59:59 SP (2027 não é bissexto): mês de CALENDÁRIO, não 30 dias.
        val jan31 = Instant.parse("2027-01-31T15:00:00Z")
        val feb28 = issuerAt(jan31).issuePaid(deviceA, 1).expiresAt
        assertEquals(Instant.parse("2027-03-01T02:59:59Z"), feb28)
        val local = feb28.atZone(saoPaulo)
        assertEquals(LocalDate.of(2027, 2, 28), local.toLocalDate())
        assertEquals(23, local.hour)
        assertEquals(59, local.minute)
        assertEquals(59, local.second)

        // 31/01/2028 + 1 mês = 29/02/2028 (bissexto).
        assertEquals(
            Instant.parse("2028-03-01T02:59:59Z"),
            issuerAt(Instant.parse("2028-01-31T15:00:00Z")).issuePaid(deviceA, 1).expiresAt,
        )
        // 30/11/2026 + 3 meses (virada de ano + mês curto) = 28/02/2027.
        assertEquals(
            Instant.parse("2027-03-01T02:59:59Z"),
            issuerAt(Instant.parse("2026-11-30T15:00:00Z")).issuePaid(deviceA, 3).expiresAt,
        )
        // 31/08/2026 + 6 meses = 28/02/2027.
        assertEquals(
            Instant.parse("2027-03-01T02:59:59Z"),
            issuerAt(Instant.parse("2026-08-31T15:00:00Z")).issuePaid(deviceA, 6).expiresAt,
        )
        // O "hoje" conta em São Paulo, não em UTC: 31/01 23:30 SP já é 01/02 02:30 UTC, mas o dia-base é 31/01.
        assertEquals(
            Instant.parse("2027-03-01T02:59:59Z"),
            issuerAt(Instant.parse("2027-02-01T02:30:00Z")).issuePaid(deviceA, 1).expiresAt,
        )
        // 01/02 00:00 SP (03:00 UTC) já é dia 01/02: vence 01/03.
        assertEquals(
            Instant.parse("2027-03-02T02:59:59Z"),
            issuerAt(Instant.parse("2027-02-01T03:00:00Z")).issuePaid(deviceA, 1).expiresAt,
        )
    }

    @Test
    fun paidExpiry_usesTheSameEndOfDayFunctionAsTheTrial() {
        val ref = Instant.parse("2027-01-31T15:00:00Z")
        val day = ref.atZone(saoPaulo).toLocalDate()
        // Teste: dia + N dias; pago: dia + N meses. As duas passam por endOfBusinessDay (23:59:59 em SP).
        assertEquals(endOfBusinessDay(day.plusDays(7)), trialExpiresAt(ref, 7))
        assertEquals(endOfBusinessDay(day.plusMonths(1)), paidExpiresAt(ref, 1))
        assertEquals(endOfBusinessDay(LocalDate.of(2027, 2, 28)), paidExpiresAt(ref, 1))
        // 19/12/2026 + 31 dias e + 1 mês caem no mesmo dia 19/01: as funções concordam no fim do dia.
        assertEquals(trialExpiresAt(noon, 31), paidExpiresAt(noon, 1))
        // Base com vencimento anterior: usa a DATA LOCAL do vencimento (02:59:59Z de 20/01 é 19/01 em SP).
        assertEquals(
            endOfBusinessDay(LocalDate.of(2027, 2, 19)),
            paidExpiresAt(noon, 1, previousValidExpiresAt = Instant.parse("2027-01-20T02:59:59Z")),
        )
    }

    @Test
    fun issuePaid_rejectsDisallowedMonths() {
        for (bad in listOf(0, -1, 2, 4, 5, 7, 12, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertThrows("meses=$bad deve ser recusado", IllegalArgumentException::class.java) {
                issuerAt(noon).issuePaid(deviceA, bad)
            }
        }
    }

    // ---------------------------------------------------------------- CLI: 1/3/6 meses e registro.csv

    @Test
    fun cli_gerarMeses_1_3_6_recordsTipoVenceAndPrintsOnlyTokenOnStdout() {
        val dir1 = newVault("cofre-mensal")
        val r1 = cli(dir1, "gerar", "--meses", "1", "--cliente", "Adega do Zé", DeviceCode.format(deviceA))
        assertEquals(r1.err, 0, r1.code)
        val tok1 = r1.out.trim()
        assertEquals("stdout é SÓ o token", 1, r1.out.trim().lines().size)
        assertEquals("stdout tem o token e a quebra de linha, nada mais", tok1 + System.lineSeparator(), r1.out)
        assertEquals("Plano pago vence em 19/01/2027 as 23:59", r1.err.trim())
        val claims1 = claimsOf(tok1)
        assertEquals("monthly", claims1["plan"])
        assertEquals("active", claims1["status"])
        assertEquals("2027-01-20T02:59:59Z", claims1["expiresAt"])
        assertTrue(appVerifierAccepts(tok1, deviceA, noon, key = vaultKeys.getValue(dir1)))
        assertFalse(appVerifierAccepts(tok1, deviceA, Instant.parse("2027-01-20T02:59:59Z"), key = vaultKeys.getValue(dir1)))

        val rows1 = readCsv(File(dir1, KeyVault.REGISTER_FILE))
        assertEquals(listOf("data", "cliente", "codigo_aparelho", "license_id", "codigo_ativacao", "tipo", "vence"), rows1[0])
        assertEquals(2, rows1.size)
        assertEquals("Adega do Zé", rows1[1][1])
        assertEquals(DeviceCode.format(deviceA), rows1[1][2])
        assertEquals(tok1, rows1[1][4])
        assertEquals("mensal", rows1[1][5])
        assertEquals("vence sai do próprio expiresAt do token", claims1["expiresAt"], rows1[1][6])

        val dir3 = newVault("cofre-trimestral")
        val r3 = cli(dir3, "gerar", "--meses", "3", DeviceCode.format(deviceA))
        assertEquals(r3.err, 0, r3.code)
        assertEquals("Plano pago vence em 19/03/2027 as 23:59", r3.err.trim())
        val rows3 = readCsv(File(dir3, KeyVault.REGISTER_FILE))
        assertEquals("trimestral", rows3[1][5])
        assertEquals("2027-03-20T02:59:59Z", rows3[1][6])
        assertTrue(appVerifierAccepts(r3.out.trim(), deviceA, noon, key = vaultKeys.getValue(dir3)))

        val dir6 = newVault("cofre-semestral")
        val r6 = cli(dir6, "gerar", "--meses=6", DeviceCode.format(deviceA))
        assertEquals(r6.err, 0, r6.code)
        assertEquals("Plano pago vence em 19/06/2027 as 23:59", r6.err.trim())
        val rows6 = readCsv(File(dir6, KeyVault.REGISTER_FILE))
        assertEquals("semestral", rows6[1][5])
        assertEquals("2027-06-20T02:59:59Z", rows6[1][6])
        assertTrue(appVerifierAccepts(r6.out.trim(), deviceA, noon, key = vaultKeys.getValue(dir6)))
    }

    @Test
    fun cli_permanentAndTrialStillWorkAndStaySilentOrWarnAsBefore() {
        val dir = newVault("cofre-regressao")
        val perm = cli(dir, "gerar", DeviceCode.format(deviceA))
        assertEquals(perm.err, 0, perm.code)
        assertEquals("permanente não escreve nada em stderr", "", perm.err)
        assertEquals("lifetime", claimsOf(perm.out.trim())["plan"])
        val trial = cli(dir, "gerar", "--teste", DeviceCode.format(deviceB))
        assertEquals(trial.err, 0, trial.code)
        assertTrue(trial.err.contains("Teste grátis vence em 26/12/2026"))
        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(listOf("permanente", ""), rows[1].drop(5))
        assertEquals(listOf("teste", "2026-12-27T02:59:59Z"), rows[2].drop(5))
    }

    @Test
    fun record_acceptsPaidTiposAndRejectsOthers_oldFiveColumnHeaderUntouched() {
        val dir = File(tempFolder.root, "cofre-antigo-pago").apply { mkdirs() }
        val oldHeader = "data,cliente,codigo_aparelho,license_id,codigo_ativacao"
        val oldRow = "2026-12-01T10:00:00Z,Antigo,CODIGO-ANTIGO,lic-antiga,tok.antigo.sig"
        val oldBytes = ("\uFEFF$oldHeader\n$oldRow\n").toByteArray(Charsets.UTF_8)
        File(dir, KeyVault.REGISTER_FILE).writeBytes(oldBytes)

        val vault = KeyVault(dir)
        vault.record("COD-1", "lic-1", "tok.1.sig", tipo = KeyVault.TYPE_MONTHLY, vence = "2027-01-20T02:59:59Z")
        vault.record("COD-3", "lic-3", "tok.3.sig", tipo = KeyVault.TYPE_QUARTERLY, vence = "2027-03-20T02:59:59Z")
        vault.record("COD-6", "lic-6", "tok.6.sig", tipo = KeyVault.TYPE_SEMIANNUAL, vence = "2027-06-20T02:59:59Z")
        assertEquals(listOf("mensal", "trimestral", "semestral"), listOf(KeyVault.TYPE_MONTHLY, KeyVault.TYPE_QUARTERLY, KeyVault.TYPE_SEMIANNUAL))

        val after = File(dir, KeyVault.REGISTER_FILE).readBytes()
        assertTrue("o conteúdo antigo fica intacto, byte a byte", after.copyOfRange(0, oldBytes.size).contentEquals(oldBytes))
        val rows = readCsv(File(dir, KeyVault.REGISTER_FILE))
        assertEquals(5, rows.size)
        assertEquals(listOf("mensal", "2027-01-20T02:59:59Z"), rows[2].drop(5))
        assertEquals(listOf("trimestral", "2027-03-20T02:59:59Z"), rows[3].drop(5))
        assertEquals(listOf("semestral", "2027-06-20T02:59:59Z"), rows[4].drop(5))

        assertThrows(IllegalArgumentException::class.java) { vault.record("C", "l", "t", tipo = "anual") }
        assertEquals("tipo ruim não grava nada", 5, readCsv(File(dir, KeyVault.REGISTER_FILE)).size)
    }

    // ---------------------------------------------------------------- renovação soma, vencido e sobra de teste

    @Test
    fun cli_gerarMeses_renewsByAddingToLatestValidPaidExpiryAndIgnoresOtherDevice() {
        val dir = newVault("cofre-soma")
        // 19/12/2026: emite 1 mês -> vence 19/01/2027.
        val first = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon)
        assertEquals(first.err, 0, first.code)
        assertEquals("2027-01-20T02:59:59Z", claimsOf(first.out.trim())["expiresAt"])

        // Outro aparelho com plano longo (6 meses) não interfere na base de deviceA.
        val other = cli(dir, "gerar", "--meses", "6", DeviceCode.format(deviceB), now = noon)
        assertEquals(other.err, 0, other.code)

        // 05/01/2027 (antes de vencer): renova 1 mês -> base 19/01/2027 -> vence 19/02/2027.
        val jan5 = Instant.parse("2027-01-05T15:00:00Z")
        val second = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = jan5)
        assertEquals(second.err, 0, second.code)
        assertEquals("2027-02-20T02:59:59Z", claimsOf(second.out.trim())["expiresAt"])
        assertEquals("Plano pago vence em 19/02/2027 as 23:59", second.err.trim())
        assertTrue(appVerifierAccepts(second.out.trim(), deviceA, jan5, key = vaultKeys.getValue(dir)))

        // 10/01/2027: renova 3 meses -> base é o MAIOR vencimento (19/02/2027) -> vence 19/05/2027.
        val jan10 = Instant.parse("2027-01-10T15:00:00Z")
        val third = cli(dir, "gerar", "--meses", "3", DeviceCode.format(deviceA), now = jan10)
        assertEquals(third.err, 0, third.code)
        assertEquals("2027-05-20T02:59:59Z", claimsOf(third.out.trim())["expiresAt"])
        assertEquals("Plano pago vence em 19/05/2027 as 23:59", third.err.trim())
    }

    @Test
    fun cli_gerarMeses_renewalOnTheLastDayCountsFromThatDay() {
        val dir = newVault("cofre-ultimo-dia")
        assertEquals(0, cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon).code)
        // Vence 19/01/2027 23:59:59. Em 19/01 às 10:00 ainda vale, e hoje == dia do vencimento: base 19/01.
        val lastDay = Instant.parse("2027-01-19T13:00:00Z")
        val renewed = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = lastDay)
        assertEquals(renewed.err, 0, renewed.code)
        assertEquals("2027-02-20T02:59:59Z", claimsOf(renewed.out.trim())["expiresAt"])
    }

    @Test
    fun cli_gerarMeses_expiredPaidStartsFromToday() {
        val dir = newVault("cofre-vencido")
        assertEquals(0, cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon).code)

        // 25/01/2027 (já vencido em 19/01): conta de hoje -> vence 25/02/2027.
        val jan25 = Instant.parse("2027-01-25T15:00:00Z")
        val renewed = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = jan25)
        assertEquals(renewed.err, 0, renewed.code)
        assertEquals("2027-02-26T02:59:59Z", claimsOf(renewed.out.trim())["expiresAt"])
        assertEquals("Plano pago vence em 25/02/2027 as 23:59", renewed.err.trim())

        // No instante exato do vencimento o código antigo já é recusado pelo app: também conta de hoje.
        val dir2 = newVault("cofre-vencido-exato")
        assertEquals(0, cli(dir2, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon).code)
        val exact = Instant.parse("2027-01-20T02:59:59Z") // = 19/01 23:59:59 em SP
        val atBoundary = cli(dir2, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = exact)
        assertEquals("2027-02-20T02:59:59Z", claimsOf(atBoundary.out.trim())["expiresAt"])
    }

    @Test
    fun cli_gerarMeses_activeTrialRemainderDoesNotAdd() {
        val dir = newVault("cofre-sobra-teste")
        val trial = cli(dir, "gerar", "--teste", DeviceCode.format(deviceA), now = noon)
        assertEquals(trial.err, 0, trial.code)
        assertEquals("2026-12-27T02:59:59Z", claimsOf(trial.out.trim())["expiresAt"])

        // 20/12/2026 (ainda restam 6 dias de teste): 1 mês pago NÃO soma a sobra -> vence 20/01/2027.
        val dec20 = Instant.parse("2026-12-20T15:00:00Z")
        val paid = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = dec20)
        assertEquals(paid.err, 0, paid.code)
        assertEquals("2027-01-21T02:59:59Z", claimsOf(paid.out.trim())["expiresAt"])
        assertEquals("Plano pago vence em 20/01/2027 as 23:59", paid.err.trim())
    }

    @Test
    fun cli_gerarMeses_corruptTokenInRegisterIsIgnoredAndReadingGoesOn() {
        val dir = newVault("cofre-lixo")
        val good = issuerAt(noon).issuePaid(deviceA, 6)
        val broken = good.token.split('.').let { "${it[0]}.@@@${it[1]}.${it[2]}" }
        File(dir, KeyVault.REGISTER_FILE).writeText(
            "\uFEFFdata,cliente,codigo_aparelho,license_id,codigo_ativacao,tipo,vence\n" +
                "x,y,z,w,$broken,mensal,\n" +
                "x,y,z,w,${good.token},semestral,${good.expiresAt}\n",
            Charsets.UTF_8,
        )
        val jan5 = Instant.parse("2027-01-05T15:00:00Z")
        val run = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = jan5)
        assertEquals(run.err, 0, run.code)
        // base = 19/06/2027 (o semestral bom) + 1 mês = 19/07/2027.
        assertEquals("2027-07-20T02:59:59Z", claimsOf(run.out.trim())["expiresAt"])
    }

    // ---------------------------------------------------------------- registro antigo (5 e 7 colunas)

    @Test
    fun cli_gerarMeses_oldFiveColumnRegisterIsAcceptedKeepsItsHeaderAndStillSums() {
        val dir = newVault("cofre-5-colunas")
        val permanentOfB = issuerAt(noon).issue(deviceB)
        val oldBytes = (
            "\uFEFFdata,cliente,codigo_aparelho,license_id,codigo_ativacao\n" +
                "2026-12-01T10:00:00Z,Antigo,CODIGO-ANTIGO,lic-antiga,$permanentOfB\n"
            ).toByteArray(Charsets.UTF_8)
        val register = File(dir, KeyVault.REGISTER_FILE)
        register.writeBytes(oldBytes)

        val first = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon)
        assertEquals(first.err, 0, first.code)
        assertEquals("aparelho A não é o permanente do B: sem aviso de permanente", "Plano pago vence em 19/01/2027 as 23:59", first.err.trim())
        val afterFirst = register.readBytes()
        assertTrue("conteúdo antigo intacto, byte a byte", afterFirst.copyOfRange(0, oldBytes.size).contentEquals(oldBytes))
        assertFalse("cabeçalho antigo não é reescrito", String(afterFirst, Charsets.UTF_8).contains("codigo_ativacao,tipo,vence"))

        // A linha de 7 colunas anexada ao arquivo de 5 já vale para a soma da renovação seguinte.
        val jan5 = Instant.parse("2027-01-05T15:00:00Z")
        val second = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = jan5)
        assertEquals(second.err, 0, second.code)
        assertEquals("2027-02-20T02:59:59Z", claimsOf(second.out.trim())["expiresAt"])

        // E o permanente que estava só na linha de 5 colunas é achado: aviso para o aparelho B.
        val forB = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceB), now = noon)
        assertEquals(forB.err, 0, forB.code)
        assertTrue(forB.err, forB.err.contains("Este aparelho ja e permanente; o app vai recusar este codigo."))
    }

    @Test
    fun cli_gerarMeses_sevenColumnRegisterWithTrialAndPermanentRowsIsAccepted() {
        val dir = newVault("cofre-7-colunas")
        // Registro feito pelo gerador do teste (7 colunas): teste + permanente do mesmo aparelho.
        assertEquals(0, cli(dir, "gerar", "--teste", DeviceCode.format(deviceA), now = noon).code)
        assertEquals(0, cli(dir, "gerar", DeviceCode.format(deviceA), now = noon).code)
        val run = cli(dir, "gerar", "--meses", "3", DeviceCode.format(deviceA), now = noon)
        assertEquals(run.err, 0, run.code)
        assertTrue(run.err.contains("Este aparelho ja e permanente; o app vai recusar este codigo."))
        assertTrue(run.err.contains("Plano pago vence em 19/03/2027 as 23:59"))
        assertEquals(4, readCsv(File(dir, KeyVault.REGISTER_FILE)).size)
    }

    // ---------------------------------------------------------------- --do-zero e --consultar

    @Test
    fun cli_gerarMeses_doZeroIgnoresValidPaidExpiry() {
        val dir = newVault("cofre-do-zero")
        assertEquals(0, cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon).code)

        // 05/01/2027 com --do-zero: ignora 19/01/2027 e conta de hoje -> vence 05/02/2027.
        val jan5 = Instant.parse("2027-01-05T15:00:00Z")
        val fresh = cli(dir, "gerar", "--meses", "1", "--do-zero", DeviceCode.format(deviceA), now = jan5)
        assertEquals(fresh.err, 0, fresh.code)
        assertEquals("2027-02-06T02:59:59Z", claimsOf(fresh.out.trim())["expiresAt"])
        assertEquals("Plano pago vence em 05/02/2027 as 23:59", fresh.err.trim())

        // Controle: no mesmo cenário SEM --do-zero o pedido soma (a opção é o que muda o resultado).
        val control = newVault("cofre-do-zero-controle")
        assertEquals(0, cli(control, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon).code)
        val summed = cli(control, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = jan5)
        assertEquals("2027-02-20T02:59:59Z", claimsOf(summed.out.trim())["expiresAt"])
    }

    @Test
    fun cli_gerarMeses_consultarDoesNotWriteAndReportsAteAndNovo() {
        val dir = newVault("cofre-consultar")
        val register = File(dir, KeyVault.REGISTER_FILE)

        // Sem registro ainda: ATE vazio, NOVO de hoje, e o registro NÃO é criado.
        val emptyConsult = cli(dir, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceA), now = noon)
        assertEquals(emptyConsult.err, 0, emptyConsult.code)
        assertEquals("", emptyConsult.err)
        assertEquals(listOf("ATE=", "NOVO=19/01/2027"), emptyConsult.out.trim().lines())
        assertFalse("--consultar não pode criar registro.csv", register.exists())

        // Só teste ativo no registro: ATE continua vazio (sobra de teste não soma).
        assertEquals(0, cli(dir, "gerar", "--teste", DeviceCode.format(deviceA), now = noon).code)
        val afterTrialBytes = register.readBytes()
        val dec20 = Instant.parse("2026-12-20T15:00:00Z")
        val trialConsult = cli(dir, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceA), now = dec20)
        assertEquals(trialConsult.err, 0, trialConsult.code)
        assertEquals("", trialConsult.err)
        assertEquals(listOf("ATE=", "NOVO=20/01/2027"), trialConsult.out.trim().lines())
        assertArrayEquals("--consultar não pode alterar registro.csv", afterTrialBytes, register.readBytes())

        // Com pago válido até 19/01/2027, consultado em 05/01/2027 com --meses 3: ATE=19/01/2027, NOVO=19/04/2027.
        assertEquals(0, cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon).code)
        val afterPaidBytes = register.readBytes()
        val jan5 = Instant.parse("2027-01-05T15:00:00Z")
        val activeConsult = cli(dir, "gerar", "--meses", "3", "--consultar", DeviceCode.format(deviceA), now = jan5)
        assertEquals(activeConsult.err, 0, activeConsult.code)
        assertEquals("", activeConsult.err)
        assertEquals(listOf("ATE=19/01/2027", "NOVO=19/04/2027"), activeConsult.out.trim().lines())
        assertArrayEquals("--consultar não pode gravar no registro.csv", afterPaidBytes, register.readBytes())

        // Pago já vencido: ATE vazio, NOVO de hoje. No instante exato do vencimento também.
        val jan25 = Instant.parse("2027-01-25T15:00:00Z")
        val expiredConsult = cli(dir, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceA), now = jan25)
        assertEquals(listOf("ATE=", "NOVO=25/02/2027"), expiredConsult.out.trim().lines())
        val exact = Instant.parse("2027-01-20T02:59:59Z")
        val boundary = cli(dir, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceA), now = exact)
        assertEquals(listOf("ATE=", "NOVO=19/02/2027"), boundary.out.trim().lines())
        assertArrayEquals(afterPaidBytes, register.readBytes())

        // Outro aparelho não enxerga o plano do A.
        val other = cli(dir, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceB), now = jan5)
        assertEquals(listOf("ATE=", "NOVO=05/02/2027"), other.out.trim().lines())

        // Aparelho já permanente: --consultar avisa em stderr mantendo stdout limpo só com ATE=/NOVO=.
        assertEquals(0, cli(dir, "gerar", DeviceCode.format(deviceB), now = jan5).code)
        val afterPermanentBytes = register.readBytes()
        val permanentConsult = cli(dir, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceB), now = jan5)
        assertEquals(permanentConsult.err, 0, permanentConsult.code)
        assertEquals(listOf("ATE=", "NOVO=05/02/2027"), permanentConsult.out.trim().lines())
        assertTrue(
            "aviso de permanente deve ir para stderr em --consultar, veio: ${permanentConsult.err}",
            permanentConsult.err.contains("Este aparelho ja e permanente; o app vai recusar este codigo."),
        )
        assertArrayEquals("--consultar não pode alterar registro.csv", afterPermanentBytes, register.readBytes())
    }

    // ---------------------------------------------------------------- aviso de permanente

    @Test
    fun cli_gerarMeses_warnsWhenDeviceIsAlreadyPermanentButStillIssues() {
        val dir = newVault("cofre-ja-permanente")
        assertEquals(0, cli(dir, "gerar", DeviceCode.format(deviceA), now = noon).code)

        val run = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA), now = noon)
        assertEquals(run.err, 0, run.code)
        assertTrue(
            "aviso de permanente vai para stderr, veio: ${run.err}",
            run.err.contains("Este aparelho ja e permanente; o app vai recusar este codigo."),
        )
        assertTrue(run.err.contains("Plano pago vence em 19/01/2027 as 23:59"))
        val token = run.out.trim()
        assertEquals("stdout continua SÓ o token", token + System.lineSeparator(), run.out)
        assertEquals("monthly", claimsOf(token)["plan"])
        assertEquals("gera mesmo assim: cabeçalho + permanente + pago", 3, readCsv(File(dir, KeyVault.REGISTER_FILE)).size)

        // O permanente do A não dispara aviso ao gerar pago para o B.
        val other = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceB), now = noon)
        assertEquals(other.err, 0, other.code)
        assertFalse(other.err.contains("permanente"))
    }

    // ---------------------------------------------------------------- registro ilegível / trancado

    @Test
    fun cli_gerarMeses_unreadableRegisterRefusesToGenerateAndWritesNothing() {
        // 1. Pasta no lugar do arquivo: leitura falha.
        val dirFolder = newVault("cofre-ilegivel-pasta")
        File(dirFolder, KeyVault.REGISTER_FILE).mkdirs()
        val runFolder = cli(dirFolder, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(1, runFolder.code)
        assertEquals("", runFolder.out)
        assertEquals(unreadableMessage, runFolder.err.trim())

        // --consultar também recusa: o .bat não pode seguir sem saber.
        val consultFolder = cli(dirFolder, "gerar", "--meses", "1", "--consultar", DeviceCode.format(deviceA))
        assertEquals(1, consultFolder.code)
        assertEquals("", consultFolder.out)
        assertEquals(unreadableMessage, consultFolder.err.trim())

        // 2. Arquivo grande demais (> 16 MiB).
        val dirHuge = newVault("cofre-ilegivel-enorme")
        val hugeFile = File(dirHuge, KeyVault.REGISTER_FILE)
        RandomAccessFile(hugeFile, "rw").use { it.setLength(40L * 1024 * 1024) }
        val runHuge = cli(dirHuge, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(1, runHuge.code)
        assertEquals("", runHuge.out)
        assertEquals(unreadableMessage, runHuge.err.trim())
        assertEquals("nada foi gravado", 40L * 1024 * 1024, hugeFile.length())

        // 3. Linha acima do teto (200.000 caracteres): pode esconder um código, então não gera.
        val dirLongLine = newVault("cofre-ilegivel-linha")
        val longFile = File(dirLongLine, KeyVault.REGISTER_FILE)
        val validToken = issuerAt(noon).issuePaid(deviceA, 1).token
        longFile.writeText("x,$validToken\nx,${"A".repeat(250_000)}\n", Charsets.UTF_8)
        val beforeLong = longFile.readBytes()
        val runLong = cli(dirLongLine, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(1, runLong.code)
        assertEquals("", runLong.out)
        assertEquals(unreadableMessage, runLong.err.trim())
        assertArrayEquals(beforeLong, longFile.readBytes())

        // Já o permanente e o teste seguem como antes: o registro ilegível só barra o plano pago.
        val perm = cli(dirFolder, "gerar", DeviceCode.format(deviceA))
        assertEquals("permanente continua falhando só por não conseguir GRAVAR", 1, perm.code)
        assertFalse(perm.err.contains("Nao consegui ler o registro de vendas"))
    }

    @Test
    fun cli_gerarMeses_missingRegisterIsJustNoHistory() {
        val dir = newVault("cofre-sem-registro")
        assertFalse(File(dir, KeyVault.REGISTER_FILE).exists())
        val run = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(run.err, 0, run.code)
        assertEquals("Plano pago vence em 19/01/2027 as 23:59", run.err.trim())
        assertTrue(File(dir, KeyVault.REGISTER_FILE).exists())
    }

    @Test
    fun cli_gerarMeses_registerLockedByExcelOnWindowsRefusesToGenerate() {
        Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val dir = newVault("cofre-pago-excel")
        val register = File(dir, KeyVault.REGISTER_FILE)
        Files.writeString(register.toPath(), "\uFEFF${KeyVault.CSV_HEADER}\n", Charsets.UTF_8)
        val before = register.readBytes()

        val run = Files.newByteChannel(
            register.toPath(),
            StandardOpenOption.READ,
            ExtendedOpenOption.NOSHARE_READ,
        ).use {
            cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        }
        assertEquals(1, run.code)
        assertEquals("", run.out)
        assertEquals(unreadableMessage, run.err.trim())
        assertArrayEquals(before, register.readBytes())
    }

    // ---------------------------------------------------------------- leitor do registro

    @Test
    fun paidReader_toleratesExcelFormatsGarbageAndPicksMaxExpiryOutOfOrder() {
        val tLater = issuerAt(noon).issuePaid(deviceA, 6).token // vence 19/06/2027
        val tEarlier = issuerAt(noon).issuePaid(deviceA, 1).token // vence 19/01/2027
        val tPermanent = issuerAt(noon).issue(deviceA)
        val tTrial = issuerAt(noon).issueTrial(deviceA, 30).token
        val tOther = issuerAt(noon).issuePaid(deviceB, 6).token

        val text = "data;cliente;token\r\n" +
            "2026-12-19;Zé;eyJhbGciOiJFUzI1NiIs.@@@.AAAA\r\n" +
            "2026-12-19;Zé;$tLater\r\n" +
            "2026-12-19;Zé;$tEarlier\r\n" +
            "2026-12-19;Zé;$tTrial\r\n" +
            "2026-12-19;Zé;$tOther\r\n" +
            "2026-12-19;Zé;$tPermanent\r\n"

        val utf16File = File(File(tempFolder.root, "leitor-pago-utf16").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16File.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE))

        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = Instant.parse("2027-06-20T02:59:59Z"), hasLifetime = true),
            KeyVault(utf16File.parentFile).paidHistory(deviceA),
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = Instant.parse("2027-06-20T02:59:59Z"), hasLifetime = false),
            KeyVault(utf16File.parentFile).paidHistory(deviceB),
        )
        // Só teste no registro: não há pago nem permanente.
        val onlyTrial = File(File(tempFolder.root, "leitor-pago-so-teste").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        onlyTrial.writeText("x,$tTrial\n", Charsets.UTF_8)
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false),
            KeyVault(onlyTrial.parentFile).paidHistory(deviceA),
        )
    }

    @Test
    fun paidReader_streamingHandlesUtf16WithoutTrailingNewlineAndRejectsOversizedToken() {
        val tLater = issuerAt(noon).issuePaid(deviceA, 6).token
        val tPermanent = issuerAt(noon).issue(deviceA)

        // UTF-16BE sem quebra de linha final e misturado com bytes altos (0x80..0xFF).
        val content = "cab;Zé\r$tLater\nsem-quebra;$tPermanent"
        val utf16BeFile = File(File(tempFolder.root, "leitor-pago-utf16be").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16BeFile.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + content.toByteArray(Charsets.UTF_16BE))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = Instant.parse("2027-06-20T02:59:59Z"), hasLifetime = true),
            KeyVault(utf16BeFile.parentFile).paidHistory(deviceA),
        )

        // Token acima de MAX_TOKEN_CHARS (16.384) em linha abaixo do teto de linha deve virar Unreadable (nunca ignorado).
        val dirHugeToken = newVault("cofre-token-enorme")
        val hugeToken = "${TrialRegisterReader.TOKEN_PREFIX}${"A".repeat(16_385)}.BBB.CCC"
        val hugeTokenFile = File(dirHugeToken, KeyVault.REGISTER_FILE)
        hugeTokenFile.writeText("x,$tLater\nx,$hugeToken\n", Charsets.UTF_8)
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(hugeTokenFile.toPath(), deviceA))

        val cliRun = cli(dirHugeToken, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(1, cliRun.code)
        assertEquals("", cliRun.out)
        assertEquals(unreadableMessage, cliRun.err.trim())
    }

    @Test
    fun paidReader_ignoresForgedTokenInClienteColumnAcrossFormatsAndQuotes() {
        val forgedLifetime = issuerAt(noon).issue(deviceA)
        val forgedMonthly = issuerAt(Instant.parse("2028-01-10T15:00:00Z")).issuePaid(deviceA, 6).token
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val realExpiry = Instant.parse("2027-01-20T02:59:59Z")

        // 1) CSV 7 colunas (padrão KeyVault): token forjado em `cliente` (plano, com vírgula, aspas dobradas e multilinha).
        val dir7 = newVault("cofre-forjado-7col")
        val file7 = File(dir7, KeyVault.REGISTER_FILE)
        val hugeGarbageInCliente = "${TrialRegisterReader.TOKEN_PREFIX}${"B".repeat(20_000)}.BBB.CCC"
        file7.writeText(
            "\uFEFF${KeyVault.CSV_HEADER}\n" +
                "2026-12-19T15:30:00Z,$forgedLifetime,COD,lic-1,nao-e-token,permanente,\n" +
                "2026-12-19T15:30:00Z,\"Silva, $forgedMonthly \"\"vip\"\"\",COD,lic-2,$realMonthly,mensal,$realExpiry\n" +
                "2026-12-19T15:30:00Z,\"Zé\n2026-12-19,fake,COD,lic-3,$forgedLifetime,permanente,\r\n2026-12-19,fake2,COD,lic-4,$forgedMonthly,semestral,2028-07-10T02:59:59Z\",COD,lic-5,,mensal,\n" +
                "2026-12-19T15:30:00Z,$hugeGarbageInCliente,COD,lic-6,,mensal,\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(file7.toPath(), deviceA),
        )

        // 2) Cabeçalho com `;` (`data;cliente;token`) e `\t` (`data\tcliente\ttoken`).
        val fileSemi = File(File(tempFolder.root, "pago-forjado-semi").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        fileSemi.writeText(
            "data;cliente;token\r\n" +
                "2026-12-19;\"$forgedLifetime; $forgedMonthly\";$realMonthly\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(fileSemi.toPath(), deviceA),
        )

        val fileTab = File(File(tempFolder.root, "pago-forjado-tab").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        fileTab.writeText(
            "data\tcliente\ttoken\n" +
                "2026-12-19\t$forgedLifetime\t$realMonthly\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(fileTab.toPath(), deviceA),
        )

        // 3) Sem cabeçalho, mas linha com >= 5 colunas (formato KeyVault): coluna 1 (`cliente`) ignorada, só coluna 4 vale.
        val fileNoHeader5 = File(File(tempFolder.root, "pago-forjado-5col-sem-cab").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        fileNoHeader5.writeText(
            "2026-12-19,\"Nome, $forgedLifetime\",COD,lic-1,$realMonthly,mensal,$realExpiry\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(fileNoHeader5.toPath(), deviceA),
        )
    }

    @Test
    fun paidReader_rejectsAmbiguousHeaderAndUnclosedQuote() {
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val dupHeader = File(File(tempFolder.root, "pago-dup-cab").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        dupHeader.writeText("data,cliente,codigo_ativacao,lic,codigo_ativacao\n2026-12-19,Zé,$realMonthly,l,\n", Charsets.UTF_8)
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(dupHeader.toPath(), deviceA))

        val dupTokenHeader = File(File(tempFolder.root, "pago-dup-tok").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        dupTokenHeader.writeText("data;token;token\n2026-12-19;$realMonthly;\n", Charsets.UTF_8)
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(dupTokenHeader.toPath(), deviceA))

        val unclosed = File(File(tempFolder.root, "pago-aspa-aberta").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        unclosed.writeText("${KeyVault.CSV_HEADER}\n2026-12-19,\"Zé,COD,lic,$realMonthly,mensal,\n", Charsets.UTF_8)
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(unclosed.toPath(), deviceA))
    }

    @Test
    fun paidReader_respectsSepDirectiveAndRejectsUnclosedQuoteInHeaderless() {
        val forgedLifetime = issuerAt(noon).issue(deviceA)
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val realExpiry = Instant.parse("2027-01-20T02:59:59Z")

        val sepComma = File(File(tempFolder.root, "pago-sep-comma").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepComma.writeText(
            "sep=,\r\n${KeyVault.CSV_HEADER}\r\n" +
                "2026-12-19T15:30:00Z,$forgedLifetime,COD,lic-1,$realMonthly,mensal,$realExpiry\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(sepComma.toPath(), deviceA),
        )

        val sepSemi = File(File(tempFolder.root, "pago-sep-semi").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepSemi.writeText(
            "\uFEFFsep=;\r\ndata;cliente;token\r\n2026-12-19;\"$forgedLifetime\";$realMonthly\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(sepSemi.toPath(), deviceA),
        )

        val sepTab = File(File(tempFolder.root, "pago-sep-tab").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepTab.writeText(
            "SEP=\t\r\ndata\tcliente\ttoken\r\n2026-12-19\t$forgedLifetime\t$realMonthly\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(sepTab.toPath(), deviceA),
        )

        val sepSemiWinsTie = File(File(tempFolder.root, "pago-sep-semi-tie").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepSemiWinsTie.writeText(
            "sep=;\r\ndata;cliente,obs,extra;token\r\n2026-12-19;$forgedLifetime;$realMonthly\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(sepSemiWinsTie.toPath(), deviceA),
        )

        val sepSemiBlankThenHeader = File(File(tempFolder.root, "pago-sep-semi-blank").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepSemiBlankThenHeader.writeText(
            "\r\n\uFEFFsep=;\r\n\r\ndata;cliente,obs,extra;token\r\n2026-12-19;$forgedLifetime;\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false),
            PaidRegisterReader.read(sepSemiBlankThenHeader.toPath(), deviceA),
        )

        val sepTabWinsTie = File(File(tempFolder.root, "pago-sep-tab-tie").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepTabWinsTie.writeText(
            "sep=\t\r\ndata\tcliente,obs,extra\ttoken\r\n2026-12-19\t$forgedLifetime\t$realMonthly\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(sepTabWinsTie.toPath(), deviceA),
        )

        val sepConflict = File(File(tempFolder.root, "pago-sep-conflict").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        sepConflict.writeText(
            "sep=;\r\nsep=,\r\ndata;cliente;token\r\n2026-12-19;$forgedLifetime;$realMonthly\r\n",
            Charsets.UTF_8,
        )
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(sepConflict.toPath(), deviceA))

        val headerlessUnclosed = File(File(tempFolder.root, "pago-hl-aspa").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        headerlessUnclosed.writeText(
            "2026-12-19,ok,COD,lic,$realMonthly,mensal,$realExpiry\n" +
                "2026-12-19,\"sem-fechar,COD,lic,,mensal,\n",
            Charsets.UTF_8,
        )
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(headerlessUnclosed.toPath(), deviceA))

        val headerlessTrailingQuote = File(File(tempFolder.root, "pago-hl-aspa-dupla").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        headerlessTrailingQuote.writeText("a,b\n2026-12-19,\"sem-fechar\"\"\n", Charsets.UTF_8)
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(headerlessTrailingQuote.toPath(), deviceA))

        val detectingUnclosed = File(File(tempFolder.root, "pago-det-aspa").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        detectingUnclosed.writeText("a,\"b,c\n", Charsets.UTF_8)
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(detectingUnclosed.toPath(), deviceA))

        val headerlessClosedAtEol = File(File(tempFolder.root, "pago-hl-aspa-fechada").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        headerlessClosedAtEol.writeText("a,b\n\"$realMonthly\",\"ok\"\n", Charsets.UTF_8)
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(headerlessClosedAtEol.toPath(), deviceA),
        )
    }

    @Test
    fun paidReader_skipsWhitespaceOnlyLeadingLinesBeforeHeader() {
        val forgedLifetime = issuerAt(noon).issue(deviceA)
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val realExpiry = Instant.parse("2027-01-20T02:59:59Z")

        val bomSpaces = File(File(tempFolder.root, "pago-bom-espacos").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        bomSpaces.writeText(
            "\uFEFF   \r\n" +
                "${KeyVault.CSV_HEADER}\r\n" +
                "2026-12-19T15:30:00Z,$forgedLifetime,COD,lic-1,$realMonthly,mensal,$realExpiry\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(bomSpaces.toPath(), deviceA),
        )

        val spaceAndSep = File(File(tempFolder.root, "pago-espaco-sep").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        spaceAndSep.writeText(
            " \n\t  \r\nsep=;\r\n   \r\ndata;cliente;token\r\n2026-12-19;$forgedLifetime;\r\n",
            Charsets.UTF_8,
        )
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false),
            PaidRegisterReader.read(spaceAndSep.toPath(), deviceA),
        )
    }

    @Test
    fun paidReader_decodesUtf16ProperlyWithoutLowByteQuoteConfusionAndRejectsCorruptUtf16() {
        val forgedLifetime = issuerAt(noon).issue(deviceA)
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val realExpiry = Instant.parse("2027-01-20T02:59:59Z")

        // '™' (U+2122 = 0x22 0x21 em LE) e '•' (U+2022 = 0x22 0x20 em LE) têm byte baixo 0x22 ('"').
        val csv = "${KeyVault.CSV_HEADER}\r\n" +
            "2026-12-19T15:30:00Z,\"Salão™, Centro\",COD,lic-1,$realMonthly,mensal,$realExpiry\r\n" +
            "2026-12-19T15:30:00Z,Salão™ $forgedLifetime • Centro 😀,COD,lic-2,,mensal,\r\n"

        val utf16Le = File(File(tempFolder.root, "pago-utf16le-tm").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16Le.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + csv.toByteArray(Charsets.UTF_16LE))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(utf16Le.toPath(), deviceA),
        )

        val utf16Be = File(File(tempFolder.root, "pago-utf16be-tm").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16Be.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + csv.toByteArray(Charsets.UTF_16BE))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(utf16Be.toPath(), deviceA),
        )

        // Linha UTF-16LE inicial só com espaços seguida de cabeçalho + token forjado em `cliente`.
        val utf16LeBlank = File(File(tempFolder.root, "pago-utf16le-blank").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16LeBlank.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + ("   \r\n$csv").toByteArray(Charsets.UTF_16LE))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(utf16LeBlank.toPath(), deviceA),
        )

        // Par substituto (4 bytes) atravessando fronteira de leitura (16 KiB).
        val prefix = "${KeyVault.CSV_HEADER}\r\n2026-12-19T15:30:00Z,"
        val padChars = 8_193 - prefix.length
        val chunkBoundaryCsv = prefix + "a".repeat(padChars) + "😀™" + ",COD,lic-3,$realMonthly,mensal,$realExpiry\r\n"
        val utf16Chunk = File(File(tempFolder.root, "pago-utf16le-chunk").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16Chunk.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + chunkBoundaryCsv.toByteArray(Charsets.UTF_16LE))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(utf16Chunk.toPath(), deviceA),
        )

        // Apenas BOM UTF-16LE: arquivo vazio válido.
        val bomOnly = File(File(tempFolder.root, "pago-utf16le-bom").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        bomOnly.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false),
            PaidRegisterReader.read(bomOnly.toPath(), deviceA),
        )

        // Byte ímpar (truncado) em UTF-16LE e UTF-16BE -> Unreadable.
        val oddLe = File(File(tempFolder.root, "pago-utf16le-impar").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        oddLe.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + csv.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0x41))
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(oddLe.toPath(), deviceA))

        val oddBe = File(File(tempFolder.root, "pago-utf16be-impar").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        oddBe.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + csv.toByteArray(Charsets.UTF_16BE) + byteArrayOf(0x41))
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(oddBe.toPath(), deviceA))

        // Surrogate quebrado (alto isolado, alto seguido de ASCII, baixo isolado) -> Unreadable.
        val badSurrogates = mapOf(
            "alto-eof" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte()),
            "alto-ascii" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xD8.toByte(), 0x61, 0x00),
            "baixo-iso" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0xDC.toByte()),
        )
        for ((name, bytes) in badSurrogates) {
            val file = File(File(tempFolder.root, "pago-utf16-$name").apply { mkdirs() }, KeyVault.REGISTER_FILE)
            file.writeBytes(bytes)
            assertEquals("esperava Unreadable para $name", PaidHistory.Unreadable, PaidRegisterReader.read(file.toPath(), deviceA))
        }

        // UTF-16LE de 3 bytes (byte ímpar após BOM) -> Unreadable; de 4 bytes ('a') -> Loaded vazio válido.
        val threeByteLe = File(File(tempFolder.root, "pago-utf16le-3b").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        threeByteLe.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x61))
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(threeByteLe.toPath(), deviceA))

        val fourByteLe = File(File(tempFolder.root, "pago-utf16le-4b").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        fourByteLe.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x61, 0x00))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = null, hasLifetime = false),
            PaidRegisterReader.read(fourByteLe.toPath(), deviceA),
        )

        // UTF-32LE (FF FE 00 00) e UTF-32BE (00 00 FE FF) não são suportados: falham fechados (Unreadable).
        val utf32Le = File(File(tempFolder.root, "pago-utf32le").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf32Le.writeBytes(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00) +
                csv.toByteArray(java.nio.charset.Charset.forName("UTF-32LE")),
        )
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(utf32Le.toPath(), deviceA))

        val utf32Be = File(File(tempFolder.root, "pago-utf32be").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf32Be.writeBytes(
            byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte()) +
                csv.toByteArray(java.nio.charset.Charset.forName("UTF-32BE")),
        )
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(utf32Be.toPath(), deviceA))
    }

    // ---------------------------------------------------------------- validação de opções

    @Test
    fun cli_gerarMeses_rejectsInvalidValuesAndConflictingFlags() {
        val dir = newVault("cofre-meses-invalidos")
        val code = DeviceCode.format(deviceA)

        for (bad in listOf("0", "2", "4", "12", "-1", "abc", "1.5", "99999999999", "01", "+1", "1 ", " 1", "003")) {
            val run = cli(dir, "gerar", "--meses", bad, code)
            assertEquals("--meses '$bad' deve falhar", 1, run.code)
            assertEquals("--meses '$bad' stdout vazio", "", run.out)
            assertTrue("--meses '$bad' explica o erro", run.err.contains("--meses"))
        }

        val conflictingCases = listOf(
            arrayOf("gerar", "--meses", "1", "--teste", code),
            arrayOf("gerar", "--meses", "1", "--dias", "7", code),
            arrayOf("gerar", "--meses", "1", "--teste", "--dias", "7", code),
            arrayOf("gerar", "--consultar", code),
            arrayOf("gerar", "--teste", "--consultar", code),
            arrayOf("gerar", "--do-zero", code),
            arrayOf("gerar", "--teste", "--do-zero", code),
            arrayOf("gerar", "--meses", "1", "--consultar", "--do-zero", code),
            arrayOf("gerar", "--meses"),
            arrayOf("gerar", "--meses=", code),
            arrayOf("nova-chave", "outra", "--meses", "1"),
            arrayOf("atualizacao-chaves", "--meses", "1"),
            arrayOf("atualizacao-chaves", "--consultar"),
            arrayOf("atualizacao-manifesto", "--meses", "1", "--apk", "a", "--metadata", "b", "--url", "c", "--saida", "d"),
        )
        for (cmd in conflictingCases) {
            val run = cli(dir, *cmd)
            assertEquals("comando ${cmd.joinToString(" ")} deve falhar", 1, run.code)
            assertEquals("comando ${cmd.joinToString(" ")} stdout vazio", "", run.out)
            assertTrue("comando ${cmd.joinToString(" ")} deve explicar em stderr", run.err.isNotBlank())
        }
        assertFalse("nenhum registro pode ser criado em erro de validação", File(dir, KeyVault.REGISTER_FILE).exists())
    }

    @Test
    fun paidReader_failOnLongLineBoundaryWithAndWithoutCrlf() {
        val maxLineChars = 200_000
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val realExpiry = Instant.parse("2027-01-20T02:59:59Z")

        fun writeRegister(name: String, content: String): File =
            File(File(tempFolder.root, name).apply { mkdirs() }, KeyVault.REGISTER_FILE).also {
                it.writeText(content, Charsets.UTF_8)
            }

        fun assertRejectedWithoutToken(label: String, file: File) {
            assertEquals(label, PaidHistory.Unreadable, PaidRegisterReader.read(file.toPath(), deviceA))
            val emitted = mutableListOf<String>()
            val outcome = RegisterCsvReader.scanTokens(
                file = file.toPath(),
                failOnLongLine = true,
                failOnOversizedToken = true,
                onToken = emitted::add,
            )
            assertEquals(label, RegisterCsvReader.ScanOutcome.Unreadable, outcome)
            assertTrue("$label não pode emitir token da linha acima do teto", emitted.isEmpty())
        }

        // 1) HEADERLESS: 200.000 chars exatos passam; 200.001 (com \r\n, com \n, ou sem quebra final) falham fechados.
        val headerlessExact = writeRegister("pago-hl-200k", "${"A".repeat(maxLineChars)}\r\n$realMonthly\r\n")
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(headerlessExact.toPath(), deviceA),
        )

        val hlPad = maxLineChars + 1 - realMonthly.length - 1
        assertRejectedWithoutToken(
            "headerless 200.001 com CRLF",
            writeRegister("pago-hl-200k1-crlf", "$realMonthly,${"A".repeat(hlPad)}\r\n"),
        )
        assertRejectedWithoutToken(
            "headerless 200.001 com LF",
            writeRegister("pago-hl-200k1-lf", "$realMonthly,${"A".repeat(hlPad)}\n"),
        )
        assertRejectedWithoutToken(
            "headerless 200.001 sem quebra final",
            writeRegister("pago-hl-200k1-eof", "$realMonthly,${"A".repeat(hlPad)}"),
        )

        // Mesmo com token válido em linha anterior, linha seguinte > 200k invalida o histórico inteiro.
        val hlAfterValidCrlf = writeRegister("pago-hl-apos-valido-crlf", "$realMonthly\r\n${"B".repeat(maxLineChars + 1)}\r\n")
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(hlAfterValidCrlf.toPath(), deviceA))
        val hlAfterValidEof = writeRegister("pago-hl-apos-valido-eof", "$realMonthly\n${"B".repeat(maxLineChars + 1)}")
        assertEquals(PaidHistory.Unreadable, PaidRegisterReader.read(hlAfterValidEof.toPath(), deviceA))

        // Linha única muito longa (1.000.000 chars, abaixo do teto de 16 MiB) aborta sem OOM nem leitura de token.
        assertRejectedWithoutToken(
            "headerless 1M chars sem quebra",
            writeRegister("pago-hl-1m", "$realMonthly,${"C".repeat(1_000_000)}"),
        )

        // 2) HEADER: token antes do padding longo; 200.000 exatos passam, 200.001 falham mesmo sem quebra final.
        val header = "data,codigo_ativacao,cliente\r\n"
        val rowPrefix = "2026-12-19,$realMonthly,"
        val headerExactPad = maxLineChars - rowPrefix.length
        val headerExactCrlf = writeRegister("pago-hdr-200k-crlf", "$header$rowPrefix${"A".repeat(headerExactPad)}\r\n")
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(headerExactCrlf.toPath(), deviceA),
        )
        val headerExactEof = writeRegister("pago-hdr-200k-eof", "$header$rowPrefix${"A".repeat(headerExactPad)}")
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(headerExactEof.toPath(), deviceA),
        )

        assertRejectedWithoutToken(
            "header 200.001 com CRLF",
            writeRegister("pago-hdr-200k1-crlf", "$header$rowPrefix${"A".repeat(headerExactPad + 1)}\r\n"),
        )
        assertRejectedWithoutToken(
            "header 200.001 sem quebra final",
            writeRegister("pago-hdr-200k1-eof", "$header$rowPrefix${"A".repeat(headerExactPad + 1)}"),
        )
        assertRejectedWithoutToken(
            "header 1M chars sem quebra",
            writeRegister("pago-hdr-1m-eof", "$header$rowPrefix${"A".repeat(1_000_000)}"),
        )
    }

    @Test
    fun paidReader_failOnLongLineInQuotedMultilineHeaderAndUtf16() {
        val maxLineChars = 200_000
        val realMonthly = issuerAt(noon).issuePaid(deviceA, 1).token
        val realExpiry = Instant.parse("2027-01-20T02:59:59Z")

        fun assertRejectedWithoutToken(label: String, file: File) {
            assertEquals(label, PaidHistory.Unreadable, PaidRegisterReader.read(file.toPath(), deviceA))
            val emitted = mutableListOf<String>()
            val outcome = RegisterCsvReader.scanTokens(
                file = file.toPath(),
                failOnLongLine = true,
                failOnOversizedToken = true,
                onToken = emitted::add,
            )
            assertEquals(label, RegisterCsvReader.ScanOutcome.Unreadable, outcome)
            assertTrue("$label não pode emitir token da linha acima do teto", emitted.isEmpty())
        }

        // 1) HEADER com célula `cliente` multilinha entre aspas (\r\n interno conta 2 chars em rowChars).
        val header = "data,codigo_ativacao,cliente\r\n"
        val prefix = "2026-12-19,$realMonthly,\""
        val firstHalfLen = 100_000
        val remainingExact = maxLineChars - prefix.length - firstHalfLen - 2
        val bodyExact = "${"A".repeat(firstHalfLen)}\r\n${"B".repeat(remainingExact)}"
        val bodyOver = "${"A".repeat(firstHalfLen)}\r\n${"B".repeat(remainingExact + 1)}"

        val quotedExact = File(File(tempFolder.root, "pago-qhdr-200k").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        quotedExact.writeText("$header$prefix$bodyExact\"\r\n", Charsets.UTF_8)
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(quotedExact.toPath(), deviceA),
        )

        val quotedOverCrlf = File(File(tempFolder.root, "pago-qhdr-200k1-crlf").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        quotedOverCrlf.writeText("$header$prefix$bodyOver\"\r\n", Charsets.UTF_8)
        assertRejectedWithoutToken("header citado multilinha 200.001 com CRLF", quotedOverCrlf)

        val quotedOverEof = File(File(tempFolder.root, "pago-qhdr-200k1-eof").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        quotedOverEof.writeText("$header$prefix$bodyOver\"", Charsets.UTF_8)
        assertRejectedWithoutToken("header citado multilinha 200.001 sem quebra", quotedOverEof)

        // 200.001º caractere sendo o delimitador `,` logo após fechar a aspa.
        val quotedDelimiterOver = File(File(tempFolder.root, "pago-qhdr-200k1-delim").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        quotedDelimiterOver.writeText("$header$prefix$bodyExact\",", Charsets.UTF_8)
        assertRejectedWithoutToken("header citado 200.001º char delimitador", quotedDelimiterOver)

        // 2) UTF-16LE: 200.000 exatos passam; 200.001 sem \r\n (e com \r\n) falham fechados sem emitir token.
        val utf16Bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val utf16Exact = File(File(tempFolder.root, "pago-utf16-200k").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16Exact.writeBytes(utf16Bom + ("${"A".repeat(maxLineChars)}\r\n$realMonthly").toByteArray(Charsets.UTF_16LE))
        assertEquals(
            PaidHistory.Loaded(latestPaidExpiresAt = realExpiry, hasLifetime = false),
            PaidRegisterReader.read(utf16Exact.toPath(), deviceA),
        )

        val utf16Pad = maxLineChars + 1 - realMonthly.length - 1
        val utf16OverEof = File(File(tempFolder.root, "pago-utf16-200k1-eof").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16OverEof.writeBytes(utf16Bom + ("$realMonthly,${"A".repeat(utf16Pad)}").toByteArray(Charsets.UTF_16LE))
        assertRejectedWithoutToken("utf16le 200.001 sem quebra final", utf16OverEof)

        val utf16OverCrlf = File(File(tempFolder.root, "pago-utf16-200k1-crlf").apply { mkdirs() }, KeyVault.REGISTER_FILE)
        utf16OverCrlf.writeBytes(utf16Bom + ("$realMonthly,${"A".repeat(utf16Pad)}\r\n").toByteArray(Charsets.UTF_16LE))
        assertRejectedWithoutToken("utf16le 200.001 com CRLF", utf16OverCrlf)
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

    /** Réplica das regras de `LicenseVerifier.verify` do app (a mesma do TrialLicenseTest). */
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
