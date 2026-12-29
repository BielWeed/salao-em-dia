package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Código do revisor do Google Play no gerador (`--revisor`): emite `plan="monthly"`, `status="active"`,
 * `deviceId=REVIEW_DEVICE_ID`, validade de 12 meses, imprime aviso e não grava no `registro.csv`.
 */
class ReviewLicenseTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val keyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val privateKey = keyPair.private as ECPrivateKey
    private val publicKey = keyPair.public

    private val deviceA = DeviceCode.deviceIdFor("0123456789abcdef", "com.salaoemdia.app")
    private val kid = "sed-venda-test"
    private val noon = Instant.parse("2026-12-19T15:30:00Z") // 19/12/2026 12:30 em São Paulo

    private val vaultKeys = mutableMapOf<File, PublicKey>()

    @Test
    fun issuePaid_forReviewDeviceIdEmits12MonthsMonthlyActive_andKeepsClientBoundsStrict() {
        val licenseId = UUID.fromString("40000000-0000-4000-8000-0000000000ab")
        val issuer = ActivationIssuer(kid, privateKey, clock = { noon }, ids = { licenseId })

        val issued = issuer.issuePaid(DeviceCode.REVIEW_DEVICE_ID, months = 12)

        // 19/12/2026 + 12 meses = 19/12/2027 às 23:59:59 SP = 20/12/2027 02:59:59 UTC.
        assertEquals(noon, issued.issuedAt)
        assertEquals(Instant.parse("2027-12-20T02:59:59Z"), issued.expiresAt)
        val span = Duration.between(issued.issuedAt, issued.expiresAt)
        assertTrue("validade deve ficar em ~12 meses: ${span.toDays()}d", span.toDays() in 365L..367L)
        assertTrue("validade deve respeitar o teto REVIEW_MAX_DAYS", span <= Duration.ofDays(DeviceCode.REVIEW_MAX_DAYS.toLong()))

        val parts = issued.token.split('.')
        assertEquals(3, parts.size)
        assertTrue(issued.token.startsWith("eyJhbGciOiJFUzI1NiIs"))
        val signature = Base64.getUrlDecoder().decode(parts[2])
        assertEquals(64, signature.size)
        assertTrue(verifyEs256(publicKey, "${parts[0]}.${parts[1]}", signature))

        val claims = claimsOf(issued.token)
        assertEquals(1, (claims["version"] as Number).toInt())
        assertEquals(licenseId.toString(), claims["licenseId"])
        assertEquals(DeviceCode.REVIEW_DEVICE_ID.toString(), claims["businessId"])
        assertEquals(DeviceCode.REVIEW_DEVICE_ID.toString(), claims["deviceId"])
        assertEquals("monthly", claims["plan"])
        assertEquals("active", claims["status"])
        assertEquals(noon.toString(), claims["issuedAt"])
        assertEquals(issued.expiresAt.toString(), claims["expiresAt"])

        // Limites do revisor: > 12 meses, <= 0 ou soma com vencimento anterior são recusados.
        assertThrows(IllegalArgumentException::class.java) {
            issuer.issuePaid(DeviceCode.REVIEW_DEVICE_ID, months = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            issuer.issuePaid(DeviceCode.REVIEW_DEVICE_ID, months = 13)
        }
        assertThrows(IllegalArgumentException::class.java) {
            issuer.issuePaid(DeviceCode.REVIEW_DEVICE_ID, months = 12, previousValidExpiresAt = noon.plus(Duration.ofDays(30)))
        }

        // Aparelho comum de cliente continua restrito a 1, 3 ou 6 meses.
        assertEquals(setOf(1, 3, 6), ActivationIssuer.ALLOWED_PAID_MONTHS)
        assertThrows(IllegalArgumentException::class.java) {
            issuer.issuePaid(deviceA, months = 12)
        }
    }

    @Test
    fun cli_gerarRevisor_emitsReviewTokenWithoutDeviceCode_printsWarning_andDoesNotRecordSale() {
        val dir = newVault("cofre-revisor")
        val run = cli(dir, "gerar", "--revisor")

        assertEquals(run.err, 0, run.code)
        val outLines = run.out.trim().lines()
        assertEquals("stdout deve conter apenas o token", 1, outLines.size)
        val token = outLines[0]
        val parts = token.split('.')
        assertEquals(3, parts.size)
        assertTrue(verifyEs256(vaultKeys.getValue(dir), "${parts[0]}.${parts[1]}", Base64.getUrlDecoder().decode(parts[2])))

        assertTrue(
            "aviso obrigatório em stderr: ${run.err}",
            run.err.contains(
                "Código do REVISOR do Google Play: vale em qualquer aparelho, só na versão da Play Store. Não entregue a cliente.",
            ),
        )
        assertTrue("data de vencimento (~12 meses) em stderr: ${run.err}", run.err.contains("19/12/2027"))

        val claims = claimsOf(token)
        assertEquals(DeviceCode.REVIEW_DEVICE_ID.toString(), claims["deviceId"])
        assertEquals(DeviceCode.REVIEW_DEVICE_ID.toString(), claims["businessId"])
        assertEquals("monthly", claims["plan"])
        assertEquals("active", claims["status"])
        assertEquals(noon.toString(), claims["issuedAt"])
        val expiresAt = Instant.parse(claims["expiresAt"] as String)
        assertEquals(Instant.parse("2027-12-20T02:59:59Z"), expiresAt)
        val days = Duration.between(noon, expiresAt).toDays()
        assertTrue("validade esperada de ~12 meses, veio ${days}d", days in 365L..367L)

        // Não cria registro.csv.
        val registerFile = File(dir, KeyVault.REGISTER_FILE)
        assertFalse("revisor não grava registro de vendas", registerFile.exists())

        // E se já existe um registro.csv de vendas, `--revisor` não altera um único byte dele.
        val sale = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(sale.err, 0, sale.code)
        assertTrue(registerFile.isFile)
        val registerBefore = registerFile.readBytes()

        val secondReview = cli(dir, "gerar", "--revisor")
        assertEquals(secondReview.err, 0, secondReview.code)
        assertArrayEquals("registro.csv de vendas deve ficar intacto", registerBefore, registerFile.readBytes())
    }

    @Test
    fun cli_gerarRevisor_rejectsDeviceCode_conflictingOptions_otherCommands_andMissingKey() {
        val dir = newVault("cofre-revisor-erros")
        val formatted = DeviceCode.format(deviceA)

        val badInvocations = listOf(
            arrayOf("gerar", "--revisor", formatted),
            arrayOf("gerar", "--revisor", "--teste"),
            arrayOf("gerar", "--revisor", "--meses", "1"),
            arrayOf("gerar", "--revisor", "--dias", "7"),
            arrayOf("gerar", "--revisor", "--do-zero"),
            arrayOf("gerar", "--revisor", "--consultar"),
            arrayOf("gerar", "--revisor", "--cliente", "Salão"),
            arrayOf("gerar", "--meses", "12", formatted),
            arrayOf("nova-chave", "outra", "--revisor"),
            arrayOf("atualizacao-chaves", "--revisor"),
            arrayOf("atualizacao-manifesto", "--revisor", "--apk", "a", "--metadata", "b", "--url", "c", "--saida", "d"),
        )
        for (args in badInvocations) {
            val run = cli(dir, *args)
            assertEquals("esperava erro para ${args.joinToString(" ")}", 1, run.code)
            assertEquals("stdout vazio em erro para ${args.joinToString(" ")}", "", run.out)
            assertTrue("stderr explica erro para ${args.joinToString(" ")}", run.err.isNotBlank())
        }
        assertFalse(File(dir, KeyVault.REGISTER_FILE).exists())

        // Cofre sem chave: falha claramente e não cria a pasta.
        val emptyDir = File(tempFolder.root, "cofre-revisor-sem-chave")
        val noKey = cli(emptyDir, "gerar", "--revisor")
        assertEquals(1, noKey.code)
        assertEquals("", noKey.out)
        assertTrue(noKey.err.contains("chave de venda", ignoreCase = true))
        assertFalse(emptyDir.exists())
    }

    @Test
    fun cli_gerarWithoutRevisorFlag_rejectsReviewDeviceIdBeforeLoadingVaultOrRecording() {
        val dir = newVault("cofre-revisor-codigo-direto")
        val reviewCode = DeviceCode.format(DeviceCode.REVIEW_DEVICE_ID)
        val registerFile = File(dir, KeyVault.REGISTER_FILE)

        val invocations = listOf(
            arrayOf("gerar", reviewCode),
            arrayOf("gerar", "--teste", reviewCode),
            arrayOf("gerar", "--meses", "1", reviewCode),
            arrayOf("gerar", "--meses", "1", "--consultar", reviewCode),
        )
        for (args in invocations) {
            val run = cli(dir, *args)
            assertEquals("esperava exit 1 para ${args.joinToString(" ")}", 1, run.code)
            assertEquals("stdout deve ficar vazio para ${args.joinToString(" ")}", "", run.out)
            assertTrue(
                "stderr deve orientar uso de --revisor para ${args.joinToString(" ")}: ${run.err}",
                run.err.contains("--revisor"),
            )
            assertFalse("não deve criar registro.csv para ${args.joinToString(" ")}", registerFile.exists())
        }

        // Com registro.csv de vendas já existente, também recusa e mantém o arquivo intacto byte a byte.
        val sale = cli(dir, "gerar", "--meses", "1", DeviceCode.format(deviceA))
        assertEquals(sale.err, 0, sale.code)
        assertTrue(registerFile.isFile)
        val registerBefore = registerFile.readBytes()

        for (args in invocations) {
            val run = cli(dir, *args)
            assertEquals("esperava exit 1 com registro existente para ${args.joinToString(" ")}", 1, run.code)
            assertEquals("stdout deve ficar vazio com registro existente para ${args.joinToString(" ")}", "", run.out)
            assertTrue("stderr deve orientar uso de --revisor: ${run.err}", run.err.contains("--revisor"))
            assertArrayEquals("registro.csv deve permanecer intacto", registerBefore, registerFile.readBytes())
        }

        // Mesmo sem chave de venda no cofre, recusa antes de chamar vault.load().
        val emptyDir = File(tempFolder.root, "cofre-revisor-codigo-sem-chave")
        val noKey = cli(emptyDir, "gerar", reviewCode)
        assertEquals(1, noKey.code)
        assertEquals("", noKey.out)
        assertTrue("stderr deve orientar uso de --revisor: ${noKey.err}", noKey.err.contains("--revisor"))
        assertFalse(emptyDir.exists())
    }

    private class Run(val code: Int, val out: String, val err: String)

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
}
