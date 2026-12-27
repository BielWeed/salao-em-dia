package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.prefillNewClientFromSearch
import com.barberflow.app.barbearia.hasCatalogNameText
import com.barberflow.app.barbearia.hasDuplicateProfessionalName
import com.barberflow.app.barbearia.hasDuplicateServiceName
import com.barberflow.app.barbearia.normalizeCatalogName
import com.barberflow.app.barbearia.stripControlAndInvisibleMarks
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BUSINESS_NAME_MARK
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.businessNameOf
import com.barberflow.app.data.encodeBusinessName
import com.barberflow.app.data.normalizeBusinessName
import com.barberflow.app.screens.limitCatalogName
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
class CtrlBidiSanitizers05100Test {
    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
    private val disallowedControls = buildString {
        for (code in 0x00..0x08) append(code.toChar())
        append('\u000B')
        append('\u000C')
        for (code in 0x0E..0x1F) append(code.toChar())
        append('\u007F')
    }
    private val invisibleMarks = "\u00AD\u061C\u200B\u200C\u200D\u200E\u200F" +
        "\u202A\u202B\u202C\u202D\u202E\u2060\u2063\u2066\u2067\u2068\u2069\uFEFF"

    private suspend fun withSeededDb(
        preferences: ConversationPreferencesEntity = ConversationPreferencesEntity(),
        block: suspend (AppDatabase) -> Unit,
    ) {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            db.dao().saveConversationPreferences(preferences)
            block(db)
        } finally {
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun `stripControlAndInvisibleMarks fast path controls and zwj`() {
        val clean = "Salao da Ana"
        assertSame(clean, stripControlAndInvisibleMarks(clean))
        assertSame(clean, stripControlAndInvisibleMarks(clean, preserveZwj = false))

        val dirty = "A${disallowedControls}${invisibleMarks}B"
        assertEquals("A\u200DB", stripControlAndInvisibleMarks(dirty, preserveZwj = true))
        assertEquals("AB", stripControlAndInvisibleMarks(dirty, preserveZwj = false))
        assertEquals("A\tB\nC\rD", stripControlAndInvisibleMarks("A\tB\nC\rD"))
        assertEquals("Ana $family", stripControlAndInvisibleMarks("\u0001\u202EAna\u0007 $family\u007F"))
        assertEquals(
            stripControlAndInvisibleMarks(dirty, preserveZwj = true),
            stripControlAndInvisibleMarks(stripControlAndInvisibleMarks(dirty, preserveZwj = true), preserveZwj = true),
        )
    }

    @Test(timeout = 30_000)
    fun `limitCatalogName removes controls and bidi while preserving zwj`() {
        assertEquals("", limitCatalogName("\u0001\u0007\u007F\u202E\u200E"))
        assertEquals("", limitCatalogName(disallowedControls))
        assertEquals("Corte", limitCatalogName("\u0007Corte\u001F"))
        assertEquals("Ana $family", limitCatalogName("\u202EAna\u200E $family\u2066"))
        assertEquals("Corte Barba VIP", limitCatalogName("Corte\u0007\nBarba\tVIP"))
        assertEquals("Corte", limitCatalogName("\u0007".repeat(120) + "Corte"))
        assertEquals("a".repeat(120), limitCatalogName("a".repeat(120) + "\u0007"))
        assertEquals("a".repeat(119) + "e", limitCatalogName("a".repeat(119) + "e\u200C"))
        assertEquals("a".repeat(117), limitCatalogName("a".repeat(117) + family))
        assertEquals("", limitCatalogName("Corte", maxChars = 0))
        assertEquals("", limitCatalogName("Corte", maxChars = -1))
    }

    @Test(timeout = 30_000)
    fun `normalizeCatalogName rejects controls and detects duplicates`() {
        for (ch in disallowedControls) {
            val raw = ch.toString()
            assertEquals("code=${ch.code}", "", normalizeCatalogName(raw))
            assertFalse("code=${ch.code}", hasCatalogNameText(raw))
        }
        assertEquals("", normalizeCatalogName("\u0001\u0007\u007F\u202E\u200E"))
        assertFalse(hasCatalogNameText("\u0001\u0007\u007F\u202E\u200E"))
        assertEquals("corte", normalizeCatalogName("\u202ECorte\u0007\u007F"))
        assertEquals("corte classico", normalizeCatalogName("C\u00D3RTE\tCl\u00E1ssico"))
        assertTrue(hasCatalogNameText("Ana $family"))
        assertEquals("corte \u2702", normalizeCatalogName("Corte \u2702\uFE0F"))

        val services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
        assertTrue(hasDuplicateServiceName("Corte\u0007", services))
        assertTrue(hasDuplicateServiceName("\u202ECorte\u007F", services))
        assertTrue(hasDuplicateServiceName("\u0001Corte\u001F", services))
        assertFalse(hasDuplicateServiceName("Corte\u0007", services, excludingId = "s1"))
        assertFalse(hasDuplicateServiceName("\u0007", listOf(ServiceEntity("s-ctrl", "\u0007", 15, 1_000L))))

        val professionals = listOf(ProfessionalEntity("p1", "Jo\u00E3o", active = true))
        assertTrue(hasDuplicateProfessionalName("\u0001Jo\u00E3o\u001F", professionals))
        assertTrue(hasDuplicateProfessionalName("\u202EJoao\u007F", professionals))
    }

    @Test(timeout = 30_000)
    fun `normalizeBusinessName removes control chars and prevents empty bold`() {
        assertEquals("", normalizeBusinessName("\u0007"))
        assertEquals("", normalizeBusinessName(disallowedControls))
        assertEquals("", normalizeBusinessName("*\u0007*"))
        assertEquals("Sal\u00E3o", normalizeBusinessName("\u0007Sal\u00E3o\u001F"))
        assertEquals("Sal\u00E3o da Ana $family", normalizeBusinessName("\u0007Sal\u00E3o\tda\nAna $family\u007F"))
        assertEquals("", encodeBusinessName("\u0007"))
        assertEquals("", businessNameOf("${BUSINESS_NAME_MARK}\u0007"))
        assertEquals("Sal\u00E3o", businessNameOf("${BUSINESS_NAME_MARK}\u0007Sal\u00E3o\u001F"))
        assertEquals("Ol\u00E1!", prependBusinessName("Ol\u00E1!", "\u0007"))
        assertEquals("*Sal\u00E3o*\nOl\u00E1!", prependBusinessName("Ol\u00E1!", "\u0007Sal\u00E3o\u001F"))
    }

    @Test(timeout = 30_000)
    fun `sanitizeInlineTemplateValue and whatsappBold strip control chars`() {
        assertEquals("", sanitizeInlineTemplateValue(disallowedControls))
        assertEquals("Servi\u00E7o", sanitizeInlineTemplateValue("*\u0007*", "Servi\u00E7o"))
        assertEquals("AB", sanitizeInlineTemplateValue("A*\u0007*B"))
        assertEquals("Ana Silva $family", sanitizeInlineTemplateValue("\u0000\u202EAna\u0007\t\nSilva\u001F $family\u007F"))
        assertEquals("Ana\u00A0\u00A0Silva", sanitizeInlineTemplateValue("Ana\u00A0\u00A0Silva"))
        assertEquals("*Servi\u00E7o*", whatsappBold("\u0000\u0007\u001F\u007F", "Servi\u00E7o"))
        assertEquals("*Corte $family*", whatsappBold("\u0007Corte\u001F $family\u007F", "Servi\u00E7o"))
    }

    @Test(timeout = 30_000)
    fun `sanitizeMenuInline and MenuChoice displayLabel strip control chars`() {
        assertEquals("", sanitizeMenuInline(disallowedControls))
        assertEquals("Corte VIP $family", sanitizeMenuInline("\u0000*Corte*\u0007\tVIP\u001F $family\u007F"))
        assertEquals("Corte\u00A0\u00A0VIP", sanitizeMenuInline("Corte\u00A0\u00A0VIP"))
        assertEquals("Op\u00E7\u00E3o", MenuChoice("c1", "\u0000\u0007\u001F\u007F", "r1").displayLabel())
        assertEquals(
            "Corte $family \u2014 R$ 35",
            MenuChoice("c2", "\u0007Corte\u001F $family", "r1", "\u0001\u2014 R$ 35\u007F").displayLabel(MAX_MENU_LINE_LENGTH),
        )
    }

    @Test(timeout = 30_000)
    fun `formatter strips control chars from templates and business name`() = runBlocking {
        val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val aptStart = now + 3 * 3_600_000L
        withSeededDb { db ->
            val dao = db.dao()
            dao.saveClient(ClientEntity("c1", "\u0001Ana\u0007 \u202ESilva\u007F", "", nameConfirmed = true))
            dao.saveService(ServiceEntity("s1", "\u0000Corte\u0007 VIP\u001F", 30, 3_500L))
            dao.saveProfessional(ProfessionalEntity("p1", "\u0008Jo\u00E3o\u000B\u000C\u007F"))
            dao.saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            dao.saveWorkingHours(WorkingHoursEntity("wh1", "p1", 3, 9 * 60, 18 * 60))
            dao.insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", aptStart, aptStart + 1_800_000L, "CONFIRMED"),
            )

            val formatter = ConversationReplyFormatter(db)
            val legacyPrefs = ConversationPreferencesEntity(frameTitle = "${BUSINESS_NAME_MARK}\u0007")
            val legacyGreeting = formatter.format(
                Transition(Session(step = Step.SERVICE), "Menu", messageKey = "greeting"),
                "c1",
                legacyPrefs,
            )
            assertFalse(legacyGreeting, legacyGreeting.contains('\u0007'))
            assertFalse(legacyGreeting, legacyGreeting.startsWith("*\u0007*"))

            val namedGreeting = formatter.format(
                Transition(Session(step = Step.SERVICE), "Menu", messageKey = "greeting"),
                "c1",
                ConversationPreferencesEntity(frameTitle = encodeBusinessName("\u0007Sal\u00E3o\u001F")),
            )
            assertTrue(namedGreeting, namedGreeting.startsWith("*Sal\u00E3o*\n"))
            assertFalse(namedGreeting, namedGreeting.any { it in disallowedControls })

            val registered = formatter.format(
                Transition(Session(step = Step.SERVICE), "Menu", messageKey = "name_registered"),
                "c1",
                ConversationPreferencesEntity(),
            )
            assertTrue(registered, registered.contains("Ana Silva"))
            assertFalse(registered, registered.any { it in disallowedControls || it == '\u202E' })

            val cancelled = formatter.format(
                Transition(
                    Session(step = Step.COMPLETE, service = "s1", professional = "p1", targetAppointmentId = "a1"),
                    "Ok",
                    messageKey = "cancelled",
                ),
                "c1",
                ConversationPreferencesEntity(),
            )
            assertTrue(cancelled, cancelled.contains("*Corte VIP* com *Jo\u00E3o*,"))
            assertFalse(cancelled, cancelled.any { it in disallowedControls })
        }
    }

    @Test(timeout = 30_000)
    fun `prefillNewClientFromSearch detects bidi phone and cleans name`() {
        assertEquals("" to "+55 34 99999-9999", prefillNewClientFromSearch("\u200E+55 34 99999-9999"))
        assertEquals("" to "+55 34 99999-9999", prefillNewClientFromSearch("\u200E\u0007+55 34 \u200D99999-9999\u202C"))
        assertEquals("" to "+55 34 99999-9999", prefillNewClientFromSearch(" \u200E +55 34 99999-9999 "))
        assertEquals("Ana $family" to "", prefillNewClientFromSearch("\u202EAna\u0007 $family\u2066"))
        assertEquals("" to "", prefillNewClientFromSearch("\u200E\u0007\u007F   "))
        assertEquals("Corte" to "", prefillNewClientFromSearch("  \u0007Corte\u001F  "))
        assertEquals("" to "", prefillNewClientFromSearch(""))
    }
}
