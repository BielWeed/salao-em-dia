package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.mensagens.exemploConversa
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PixKeyMessageSanitize05100Test {

    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()

    private suspend fun withSeededDb(
        preferences: ConversationPreferencesEntity,
        block: suspend (AppDatabase) -> Unit,
    ) {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            db.dao().saveClient(ClientEntity("client", "Maria", ""))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(preferences)
            block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun confirmBooking(db: AppDatabase, prefix: String): String {
        val coordinator = PersistentConversationCoordinator(db)
        var event = 0
        suspend fun send(text: String) = coordinator.process("$prefix-${event++}", "chat", "client", text, now)
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        return requireNotNull(confirmed.reply)
    }

    @Test
    fun `preserves valid email special characters and fast path`() {
        val emailWithMarkdown = "ana_silva*vip~1`x+pix.br-2@exemplo-loja.com.br"
        assertSame(emailWithMarkdown, sanitizePixKeyForMessage(emailWithMarkdown))

        val rfcLocalPart = "a!#$%&'*+/=?^_`{|}~-b@exemplo.com"
        assertSame(rfcLocalPart, sanitizePixKeyForMessage(rfcLocalPart))
        assertEquals(emailWithMarkdown, sanitizePixKeyForMessage("  \u00A0$emailWithMarkdown\u00A0  "))
    }

    @Test
    fun `preserves phone cpf cnpj and evp keys`() {
        val keys = listOf(
            "+5534999991234",
            "+55 (34) 99999-1234",
            "52998224725",
            "529.982.247-25",
            "11222333000181",
            "12.ABC.345/01DE-35",
            "550e8400-e29b-41d4-a716-446655440000",
        )
        for (key in keys) {
            assertSame(key, sanitizePixKeyForMessage(key))
            assertEquals(key, sanitizePixKeyForMessage("\u200E $key \u202E"))
        }
    }

    @Test
    fun `strips c0 del c1 controls and line breaks`() {
        val c0 = (0x00..0x1F).joinToString("") { Char(it).toString() }
        val delAndC1 = (0x7F..0x9F).joinToString("") { Char(it).toString() }
        val lineSeps = "\u2028\u2029"
        assertEquals("ana_silva@exemplo.com", sanitizePixKeyForMessage("${c0}ana_silva${delAndC1}@exemplo${lineSeps}.com"))
        assertEquals("chave@x.com", sanitizePixKeyForMessage("chave\u0007\t\r\n@x.com"))
        assertEquals("chave@x.com*Valor:* R$ 1", sanitizePixKeyForMessage("chave@x.com\n*Valor:* R$ 1"))
    }

    @Test
    fun `strips bidi marks isolates zero width bom and invisible format chars`() {
        val bidi = "\u200E\u200F\u061C\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"
        val invisibles = "\u200B\u200C\u200D\uFEFF\u00AD\u034F\u180E\u2060\u2061\u2062\u2063\u2064\u2800"
        val dirty = "${bidi}a*b_c~d`e${invisibles}@exemplo.com${bidi}"
        val clean = sanitizePixKeyForMessage(dirty)
        assertEquals("a*b_c~d`e@exemplo.com", clean)
        assertEquals(clean, sanitizePixKeyForMessage(clean))
        assertEquals("", sanitizePixKeyForMessage(""))
        assertEquals("", sanitizePixKeyForMessage(" \u00A0\u2007\u202F$bidi$invisibles\u0007\t\r\n "))
    }

    @Test
    fun `strips realistic bidi override spoofing`() {
        assertEquals("moc.liamg@evil", sanitizePixKeyForMessage("\u202Emoc.liamg@evil\u202C"))
        assertEquals("52742289925", sanitizePixKeyForMessage("\u202E52742289925"))
        assertEquals("ana_silva@gmail.comfake", sanitizePixKeyForMessage("ana\u202E_silva@gmail.com\u2066fake\u2069"))
    }

    @Test
    fun `strips supplementary unicode tags invisible fillers and unpaired surrogates`() {
        assertEquals("", sanitizePixKeyForMessage("\uDB40\uDC20\uDB40\uDC7F"))
        assertEquals("ana_silva@gmail.com", sanitizePixKeyForMessage("ana\uDB40\uDC20_silva@gmail.com\uDB40\uDC7F"))
        assertEquals("", sanitizePixKeyForMessage("\u3164"))
        assertEquals("", sanitizePixKeyForMessage("\u115F\uFFA0\uFE0F"))
        assertEquals(
            "pix_ok@exemplo.com",
            sanitizePixKeyForMessage("\u115F\u1160\u17B4\u17B5\u2065\u3164pix_ok\uFE00\uFE0F@exemplo.com\uFFA0"),
        )
        assertEquals("", sanitizePixKeyForMessage("\uD800"))
        assertEquals("", sanitizePixKeyForMessage("\uDC20"))
        assertEquals("", sanitizePixKeyForMessage("\uDC20\uDB40"))
        assertEquals("", sanitizePixKeyForMessage(" \uDB40 "))
        assertEquals("ana@x.com", sanitizePixKeyForMessage("ana\uDB40@x.com"))
    }

    @Test
    fun `coordinator omits pix line when key becomes empty after sanitization`() = runBlocking {
        val invisibleKeys = listOf(
            "\u202E\u0007",
            "\u200E\u200B\u200C\u200D\uFEFF",
            "\u00A0\u2066\u2800\u180E\u0085\u00A0",
            "\u0000\t\u000B\u000C\u007F\u2028\u2029",
            "\uDB40\uDC20\uDB40\uDC7F",
            "\u3164",
            "\u115F\uFFA0\uFE0F",
            "\uDB40",
        )
        for ((index, dirtyKey) in invisibleKeys.withIndex()) {
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = ConversationStyles.PADRAO,
                    paymentMode = "PIX",
                    pixKey = dirtyKey,
                ),
            ) { db ->
                val reply = confirmBooking(db, "inv-$index")
                assertFalse("Chave invisível não deve enviar Pix:\n$reply", reply.contains("Pagamento por Pix"))
                assertFalse("Chave invisível não deve enviar emoji Pix:\n$reply", reply.contains("💸"))
                assertFalse(reply.contains("{{"))
                assertTrue(reply.contains("👤 *Profissional:* João\n\nSe precisar mudar"))
            }
        }
    }

    @Test
    fun `coordinator sends sanitized pix key preserving email markdown chars`() = runBlocking {
        val dirtyKey = "\u202E\uFEFFana_silva*1~2`3+pix\u0007\t\u200B\u2066@exemplo.com\u2069\u200E"
        val expected = "ana_silva*1~2`3+pix@exemplo.com"
        for (preset in listOf(ConversationStyles.PADRAO, ConversationStyles.FORMAL)) {
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = preset,
                    paymentMode = "PIX",
                    pixKey = dirtyKey,
                ),
            ) { db ->
                val reply = confirmBooking(db, "clean-$preset")
                val expectedLine = if (ConversationStyles.usesDecorativeEmojis(preset)) {
                    "💸 *Pagamento por Pix:* $expected\n\n"
                } else {
                    "*Pagamento por Pix:* $expected\n\n"
                }
                assertTrue("preset=$preset:\n$reply", reply.contains(expectedLine))
                assertFalse(reply.contains('\u202E'))
                assertFalse(reply.contains('\u0007'))
                assertFalse(reply.contains('\u200B'))
                assertFalse(reply.contains('\u2066'))
                assertFalse(reply.contains('\u2069'))
                assertFalse(reply.contains('\uFEFF'))
                assertFalse(reply.contains("{{"))
            }
        }
    }

    @Test
    fun `exemploConversa applies same pix sanitization rules`() {
        val baseline = exemploConversa(ConversationStyles.PADRAO)
        assertEquals(baseline, exemploConversa(ConversationStyles.PADRAO, chavePix = "\u202E\u0007\uFEFF\u00A0"))

        val dirtyEmail = "\u202Eana_silva*1~2`3+pix\u0007\r\n@exemplo.com\u200E"
        val preview = exemploConversa(ConversationStyles.PADRAO, chavePix = dirtyEmail).last().texto
        assertTrue(preview, preview.contains("💸 *Pagamento por Pix:* ana_silva*1~2`3+pix@exemplo.com\n\n"))
        assertFalse(preview.contains('\u202E'))
        assertFalse(preview.contains('\u0007'))
        assertFalse(preview.contains('\r'))
    }
}
