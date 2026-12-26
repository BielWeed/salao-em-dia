package com.barberflow.licensing

import java.util.Random
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCodeTest {
    private val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    // Emenda E2: 7 grupos de 4, somente o alfabeto Crockford (sem U e sem símbolos).
    private val formattedPattern = Regex("^[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){6}$")

    // Valores dourados congelados. Foram calculados por uma implementação independente (Python:
    // SHA-256 + Base32 Crockford + conferência ponderada mod 1021) e conferidos contra esta; se mudarem, os códigos que o dono já
    // entregou deixam de funcionar.
    private val goldenAndroidId = "0123456789abcdef"
    private val goldenPackage = "com.barberflow.app"
    private val goldenUuid = UUID.fromString("438b45d7-3454-88a4-a4fd-c8872a3939ef")
    private val goldenFormatted = "8E5M-BNSM-AJ4A-997X-S23J-ME9S-XWME"

    private fun seededIds(count: Int): List<UUID> {
        val random = Random(20261215L)
        return List(count) { UUID(random.nextLong(), random.nextLong()) }
    }

    @Test
    fun golden_deviceIdAndFormatAreFrozen() {
        val id = DeviceCode.deviceIdFor(goldenAndroidId, goldenPackage)
        assertEquals(goldenUuid, id)
        assertEquals(goldenFormatted, DeviceCode.format(id))
        assertEquals(goldenUuid, DeviceCode.parse(goldenFormatted))
    }

    @Test
    fun golden_edgeValuesAreFrozen() {
        assertEquals("0000-0000-0000-0000-0000-0000-0000", DeviceCode.format(UUID(0L, 0L)))
        assertEquals("ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZWJH", DeviceCode.format(UUID(-1L, -1L)))
        assertEquals(UUID(0L, 0L), DeviceCode.parse("0000-0000-0000-0000-0000-0000-0000"))
        assertEquals(UUID(-1L, -1L), DeviceCode.parse("ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZWJH"))
    }

    @Test
    fun format_roundTrips() {
        val samples = seededIds(200) + listOf(UUID(Long.MIN_VALUE, Long.MAX_VALUE), UUID.randomUUID())
        for (id in samples) {
            val formatted = DeviceCode.format(id)
            assertTrue("Formato inesperado: $formatted", formattedPattern.matches(formatted))
            assertEquals(28, formatted.replace("-", "").length)
            assertFalse("Não pode ter símbolos fora do alfabeto: $formatted", formatted.any { it in "*~$=U" })
            assertEquals(id, DeviceCode.parse(formatted))
        }
    }

    @Test
    fun parse_isLenient() {
        // Construído para ter '0' e '1' garantidos: 0000-...-0000-0 e dados com 1.
        val id = UUID(0x0040_0000_0000_0000L, 1L)
        val formatted = DeviceCode.format(id)
        assertTrue(formatted.contains('0'))
        assertTrue(formatted.contains('1'))

        val spaced = "  " + formatted.lowercase().replace("-", " ").replace('0', 'O').replace('1', 'I') + "\n"
        val withL = formatted.lowercase().replace("-", "  ").replace('0', 'o').replace('1', 'l')
        val upperL = formatted.replace("-", "").replace('0', 'O').replace('1', 'L')
        val nbsp = formatted.replace("-", " ")
        val tabsAndBreaks = formatted.replace("-", "\t").replaceRange(4, 5, "\r\n")
        val zeroWidth = formatted.replace("-", "​-")
        assertEquals(id, DeviceCode.parse(spaced))
        assertEquals(id, DeviceCode.parse(withL))
        assertEquals(id, DeviceCode.parse(upperL))
        assertEquals(id, DeviceCode.parse(nbsp))
        assertEquals(id, DeviceCode.parse(tabsAndBreaks))
        assertEquals(id, DeviceCode.parse(zeroWidth))

        for (random in seededIds(50)) {
            val lenient = DeviceCode.format(random).lowercase().replace("-", " ").replace('0', 'O').replace('1', 'I')
            assertEquals(random, DeviceCode.parse(lenient))
        }
    }

    @Test
    fun parse_ignoresTypographicDashesAndUnicodeSpaces() {
        val id = UUID(0x0040_0000_0000_0000L, 1L)
        val formatted = DeviceCode.format(id)
        val dashes = listOf(
            '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015',
            '\u2212', '\uFE58', '\uFE63', '\uFF0D',
        )
        for (dash in dashes) {
            val label = "dash U+%04X".format(dash.code)
            assertEquals(label, id, DeviceCode.parse(formatted.replace('-', dash)))
        }
        val spaces = listOf('\u00A0', '\u2007', '\u202F')
        for (space in spaces) {
            val label = "space U+%04X".format(space.code)
            assertEquals(label, id, DeviceCode.parse(formatted.replace('-', space)))
        }
        val mixed = formatted.lowercase()
            .replaceFirst('-', '\u2011')
            .replaceFirst('-', '\u2013')
            .replaceFirst('-', '\u202F')
            .replaceFirst('-', '\u2007')
            .replace('0', 'o')
            .replace('1', 'l')
        assertEquals(id, DeviceCode.parse("\u202F$mixed\u2007"))
        assertNull(DeviceCode.parse("*${formatted.replace('-', '\u2011')}*"))
        assertNull(DeviceCode.parse("~${formatted.replace('-', '\u202F')}~"))
    }

    private fun rawOf(id: UUID): String = DeviceCode.format(id).replace("-", "")

    /** Os ids da prova exaustiva: o dourado + 20 fixos (inclui extremos). */
    private fun exhaustiveIds(): List<UUID> =
        listOf(goldenUuid, UUID(0L, 0L), UUID(-1L, -1L)) + seededIds(18)

    @Test
    fun parse_rejectsEverySingleCharacterSubstitution() {
        // Conferência determinística (soma ponderada mod 1021): TODA troca de um caractere,
        // em qualquer das 28 posições, por qualquer um dos 31 outros valores, é recusada.
        var tried = 0
        for (id in exhaustiveIds()) {
            val raw = rawOf(id)
            assertEquals(id, DeviceCode.parse(raw))
            for (pos in raw.indices) {
                for (replacement in alphabet) {
                    if (replacement == raw[pos]) continue
                    tried++
                    val mutated = raw.substring(0, pos) + replacement + raw.substring(pos + 1)
                    assertNull("$id: troca na posição $pos (${raw[pos]} -> $replacement) foi aceita", DeviceCode.parse(mutated))
                }
            }
        }
        assertEquals(21 * 28 * 31, tried)
    }

    @Test
    fun parse_rejectsEveryAdjacentSwapOfDifferentCharacters() {
        // Troca de vizinhos com valores diferentes: nos 26 de dados (25 pares) e nos 2 de conferência.
        // (O par dado/conferência 25-26 mistura os dois papéis e não faz parte da garantia.)
        var tried = 0
        for (id in exhaustiveIds()) {
            val raw = rawOf(id)
            val pairs = (0 until 25) + listOf(26)
            for (pos in pairs) {
                if (raw[pos] == raw[pos + 1]) continue
                tried++
                val chars = raw.toCharArray()
                chars[pos] = raw[pos + 1]
                chars[pos + 1] = raw[pos]
                assertNull("$id: troca dos vizinhos $pos/${pos + 1} foi aceita", DeviceCode.parse(String(chars)))
            }
        }
        assertTrue("o teste precisa exercitar muitos pares: $tried", tried > 400)
    }

    @Test
    fun parse_rejectsWrongLengthAndForeignCharacters() {
        val raw = goldenFormatted.replace("-", "")
        assertNull(DeviceCode.parse(""))
        assertNull(DeviceCode.parse("   "))
        assertNull(DeviceCode.parse(raw.dropLast(1)))
        assertNull(DeviceCode.parse(raw + "0"))
        assertNull(DeviceCode.parse(raw + raw))

        // Caractere fora do alfabeto (incluindo 'U', que o Crockford não usa, e os símbolos antigos).
        for (bad in listOf('U', 'u', '!', '@', '#', '_', '/', '.', '*', '~', '$', '=', 'ı', 'İ')) {
            assertNull("Caractere inválido '$bad' não foi recusado", DeviceCode.parse("$bad${raw.substring(1)}"))
            assertNull("Caractere inválido '$bad' na conferência não foi recusado", DeviceCode.parse("${raw.dropLast(1)}$bad"))
        }
    }

    @Test
    fun parse_rejectsNonZeroPaddingBits() {
        // O 26º caractere de dados leva 3 bits do UUID + 2 bits de preenchimento (sempre zero).
        // Montamos um código com a conferência CORRETA para os caracteres sujos (fórmula
        // reescrita aqui, independente da implementação): só a regra do preenchimento recusa.
        val raw = rawOf(DeviceCode.deviceIdFor(goldenAndroidId, goldenPackage))
        val lastData = alphabet.indexOf(raw[25])
        assertEquals("os 2 bits de preenchimento do código dourado devem ser zero", 0, lastData and 3)
        for (padding in 1..3) {
            val data = raw.substring(0, 25) + alphabet[lastData or padding]
            val check = data.withIndex().sumOf { (i, c) -> (i + 1) * alphabet.indexOf(c) } % 1021
            val dirty = data + alphabet[check shr 5] + alphabet[check and 31]
            assertNull("Preenchimento $padding deveria ser recusado", DeviceCode.parse(dirty))
        }
    }

    @Test
    fun deviceId_isStableAndVersioned() {
        val first = DeviceCode.deviceIdFor("abc", "com.barberflow.app")
        val second = DeviceCode.deviceIdFor("abc", "com.barberflow.app")
        assertEquals(first, second)
        assertNotEquals(first, DeviceCode.deviceIdFor("abd", "com.barberflow.app"))
        assertNotEquals(first, DeviceCode.deviceIdFor("abc", "com.barberflow.outro"))
        assertEquals(8, first.version())
        assertEquals(2, first.variant())
    }

    @Test
    fun deviceId_normalizesAndroidId() {
        // Emenda E5: trim + lowercase(Locale.ROOT) antes de derivar.
        val canonical = DeviceCode.deviceIdFor("0123456789abcdef", goldenPackage)
        assertEquals(canonical, DeviceCode.deviceIdFor("0123456789ABCDEF", goldenPackage))
        assertEquals(canonical, DeviceCode.deviceIdFor("  0123456789abcdef \n", goldenPackage))
    }

    @Test
    fun deviceId_normalizationIgnoresDefaultLocale() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            // Em turco, "I".lowercase() sem Locale.ROOT viraria "ı" e mudaria o hash.
            assertEquals(
                DeviceCode.deviceIdFor("ABCDEFGHIJKLMNOP", goldenPackage),
                DeviceCode.deviceIdFor("abcdefghijklmnop", goldenPackage),
            )
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun deviceId_rejectsBlank() {
        val pkg = "com.barberflow.app"
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("   ", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("\t\n", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("abc", "") }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("abc", "   ") }
    }

    @Test
    fun deviceId_rejectsKnownBrokenAndroidId() {
        // ANDROID_ID de emuladores/aparelhos antigos que é igual em milhares de celulares.
        val pkg = "com.barberflow.app"
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("9774d56d682e549c", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("9774D56D682E549C", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor(" 9774d56d682e549c ", pkg) }
    }

    @Test
    fun deviceId_rejectsSingleRepeatedCharacter() {
        val pkg = "com.barberflow.app"
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("0000000000000000", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("ffffffffffffffff", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("FFFFFFFFFFFFFFFF", pkg) }
        assertThrows(IllegalArgumentException::class.java) { DeviceCode.deviceIdFor("a", pkg) }
        // Um valor quase repetido, mas legítimo, continua valendo.
        DeviceCode.deviceIdFor("0000000000000001", pkg)
    }

    @Test
    fun reviewConstants_areFixedUuidV4DistinctFromRealDevices() {
        assertEquals(UUID.fromString("7f4c9a2e-3b1d-4e85-9c6a-2d8f1b4e7a39"), DeviceCode.REVIEW_DEVICE_ID)
        assertEquals(4, DeviceCode.REVIEW_DEVICE_ID.version())
        assertEquals(2, DeviceCode.REVIEW_DEVICE_ID.variant())
        assertEquals(400, DeviceCode.REVIEW_MAX_DAYS)
        // deviceIdFor gera sempre versão 8, então nunca colide com REVIEW_DEVICE_ID (versão 4).
        assertNotEquals(DeviceCode.REVIEW_DEVICE_ID, DeviceCode.deviceIdFor(goldenAndroidId, goldenPackage))
    }
}
