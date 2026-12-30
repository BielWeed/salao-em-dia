package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.PriceParseResult
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.hasCompletePhoneKey
import com.barberflow.app.barbearia.normalizedPhoneDigits
import com.barberflow.app.barbearia.parseDurationMinutes
import com.barberflow.app.barbearia.parsePriceCents
import com.barberflow.app.barbearia.parsePriceResult
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.barbearia.stripBrazilDdi
import com.barberflow.app.conversation.ConversationReplyFormatter
import com.barberflow.app.conversation.Session
import com.barberflow.app.conversation.Step
import com.barberflow.app.conversation.Transition
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhonePriceFormatter05113Test {
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
    }

    @After
    fun close() = db.close()

    @Test
    fun `stripBrazilDdi and comparison require valid DDD after 55 while preserving 550 plus valid DDD`() {
        // 55 antes de 0800/0300 ou DDD inválido não pode remover 55 nem colapsar com o número sem 55.
        assertEquals("550800123456", stripBrazilDdi("550800123456"))
        assertEquals("5508001234567", stripBrazilDdi("5508001234567"))
        assertEquals("5503001234567", stripBrazilDdi("5503001234567"))
        assertEquals("5510991234567", stripBrazilDdi("5510991234567"))
        assertEquals("5500341234567", stripBrazilDdi("5500341234567"))
        assertEquals("550800123456", normalizedPhoneDigits("55 0800 123 456"))
        assertEquals("550800123456", formatPhone("550800123456"))
        assertNotEquals(phoneComparisonKey("55 0800 123 456"), phoneComparisonKey("0800 123 456"))
        assertEquals("550800123456", phoneComparisonKey("55 0800 123 456"))
        assertFalse(phonesMatchForComparison("55 0800 123 456", "0800 123 456"))
        assertFalse(phoneMatchesDigitQuery("0800 123 456", "55 0800 123 456"))
        assertFalse(phoneMatchesDigitQuery("55 0800 123 456", "+55"))

        // 55 + 0 + DDD válido (13 e 14 dígitos) continua sendo normalizado sem regredir 034.
        assertEquals("03412345678", stripBrazilDdi("5503412345678"))
        assertEquals("03412345678", normalizedPhoneDigits("55 034 1234-5678"))
        assertEquals("3412345678", phoneComparisonKey("55 034 1234-5678"))
        assertTrue(phonesMatchForComparison("55 034 1234-5678", "(34) 1234-5678"))
        assertEquals("55 034 1234-5678", formatPhone("55 034 1234-5678"))
        assertEquals("5503412345678", formatPhone("5503412345678"))

        assertEquals("34991234567", phoneComparisonKey("55 034 99123-4567"))
        assertTrue(phonesMatchForComparison("55 034 99123-4567", "(34) 99123-4567"))
        assertEquals("03491234567", stripBrazilDdi("5503491234567"))
        assertEquals("34991234567", phoneComparisonKey("55 034 9123-4567"))

        // DDI 55 seguido de DDD válido (inclusive DDD 55) segue funcionando.
        assertEquals("34991234567", stripBrazilDdi("5534991234567"))
        assertEquals("3432124567", stripBrazilDdi("553432124567"))
        assertEquals("55991234567", stripBrazilDdi("5555991234567"))
        assertEquals("(34) 99123-4567", formatPhone("5534991234567"))
        assertEquals("(34) 3212-4567", formatPhone("553432124567"))
        assertEquals("(55) 99123-4567", formatPhone("55991234567"))
    }

    @Test
    fun `hasCompletePhoneKey rejects incomplete 0055 without valid DDD while preserving phoneComparisonKey contract`() {
        assertFalse(hasCompletePhoneKey("0055 99123-4567"))
        assertFalse(hasCompletePhoneKey("0055 3212-4567"))
        assertFalse(hasCompletePhoneKey("00 55 99123-4567"))
        assertFalse(hasCompletePhoneKey("0055 00 99123-4567"))
        assertFalse(hasCompletePhoneKey("0055 34 1234"))
        assertFalse(hasCompletePhoneKey("0055 34 99123-45678"))
        assertFalse(hasCompletePhoneKey("\u200E0055 99123-4567,12"))

        assertTrue(hasCompletePhoneKey("0055 34 99123-4567"))
        assertTrue(hasCompletePhoneKey("0055 034 99123-4567"))
        assertTrue(hasCompletePhoneKey("0055 34 3212-4567"))
        assertTrue(hasCompletePhoneKey("0055 034 3212-4567"))
        assertTrue(hasCompletePhoneKey("0055 34 99123-4567,12"))

        // Contrato do lote 0.5.88-P permanece intacto em phoneComparisonKey.
        assertEquals("0055991234567", phoneComparisonKey("0055 99123-4567"))
    }

    @Test
    fun `formatter falls back to Sao Paulo when timezone is invalid`() = runBlocking {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "Invalid/Zone"))
        dao.saveClient(ClientEntity("client", "Maria", "", nameConfirmed = true))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 4000L))
        dao.saveService(ServiceEntity("hour", "Corte longo", 60, 5000L))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "hour"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 18 * 60))

        // 15:00Z = 12:00 em America/Sao_Paulo (-03:00).
        val aptStart = Instant.parse("2026-09-16T15:00:00Z").toEpochMilli()
        dao.insertAppointment(
            AppointmentEntity("apt-inv-tz", "client", "ana", "cut", aptStart, aptStart + 1_800_000L, "CONFIRMED"),
        )

        val formatter = ConversationReplyFormatter(db)
        val prefs = ConversationPreferencesEntity()

        val cancelled = formatter.format(
            Transition(Session(step = Step.COMPLETE, targetAppointmentId = "apt-inv-tz"), "Cancelado.", messageKey = "cancelled"),
            "client",
            prefs,
        )
        assertTrue(cancelled, cancelled.contains("*Corte* com *Ana*, quarta, 16/09/2026 às 12:00."))

        val confirmed = formatter.format(
            Transition(
                Session(step = Step.COMPLETE, service = "hour", professional = "ana", date = "2026-12-16", time = "23:30"),
                "",
                messageKey = "confirmed_details",
            ),
            "client",
            prefs,
        )
        assertTrue(confirmed, confirmed.contains("⏱️ *Duração:* cerca de 1 h (termina por volta de 00:30 do dia seguinte)"))
    }

    @Test
    fun `price and duration parsers strip invisible marks and controls before trimming`() {
        assertEquals(PriceParseResult.Invalid, parsePriceResult("\u200E"))
        assertNull(parsePriceCents("\u200E"))
        assertNull(parsePriceCents("\u200B\u200D\uFEFF\u0007"))
        assertNull(parsePriceCents("\u200E\u00A0\u200B"))
        assertNull(parsePriceCents("\u200ER$\u200B"))
        assertEquals(3500L, parsePriceCents("\u200E35,00\u200F"))
        assertEquals(3500L, parsePriceCents("\u200ER$\u00A035,00\u200B"))
        assertEquals(3550L, parsePriceCents("R\u200B$ 35\u200D,50\uFEFF"))
        assertEquals(3500L, parsePriceCents("35\u0007"))
        assertEquals(PriceParseResult.ExceedsMax, parsePriceResult("\u200E100.000,00"))
        assertNull(parsePriceCents("1\u00A0250"))
        assertNull(parsePriceCents("99.999"))

        assertNull(parseDurationMinutes("\u200B"))
        assertNull(parseDurationMinutes("\u200E\u200D\uFEFF\u0007"))
        assertNull(parseDurationMinutes("\u200B0\u200B"))
        assertNull(parseDurationMinutes("\u200B1441\u200B"))
        assertNull(parseDurationMinutes("30\u200E.5"))
        assertNull(parseDurationMinutes("3\u00A00"))
        assertEquals(1, parseDurationMinutes("\u200E1\u200B"))
        assertEquals(30, parseDurationMinutes("\u00A0\u200E30\u200F\u202F"))
        assertEquals(45, parseDurationMinutes("4\u200B5\u0007"))
        assertEquals(1440, parseDurationMinutes("\uFEFF1440\u200B"))
    }
}
