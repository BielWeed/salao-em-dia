package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationClockStore
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.app.ui.FreshSandboxRunner
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Testes do lote 0.5.95-lgpd-logs-hardening:
 * 1) BlindWindowNotice cifra `entries` em repouso (AES-256-GCM via AndroidKeyStoreSecretBox) com IV novo por escrita,
 *    migra JSON legado, recusa gravar texto claro quando a cifra falha e loga apenas `simpleName` sem PII;
 * 2) Isolamento criptográfico entre MessagingSettings e BlindWindowNotice (aliases e AAD distintos);
 * 3) DispatcherCacheStore loga `simpleName` sem PII e remove arquivo corrompido;
 * 4) RobotWatchdog loga `simpleName` sem PII nos 4 catches silenciosos mantendo os fallbacks originais.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class LgpdLogsHardening0595Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val app: Application get() = context as Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val blindPrefs get() = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
    private val safetyPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val cacheFile: File get() = File(context.noBackupFilesDir, FileDispatcherCacheStore.FILE_NAME)
    private val baseClock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val chatAna = "wa:" + "1".repeat(64)
    private val chatBia = "wa:" + "2".repeat(64)
    private val originalBlindBackground = BlindWindowNotice.background

    @Before
    fun setup() {
        ShadowLog.clear()
        blindPrefs.edit().clear().commit()
        safetyPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        ActivationRuntime.resetForTest()
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = { it.run() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
    }

    @After
    fun teardown() {
        ActivationRuntime.resetForTest()
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindBackground
        FileDispatcherCacheStore.clear(context)
        manager.cancelAll()
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        ShadowLog.clear()
    }

    private fun blindNotice(): Notification? =
        shadowOf(manager).getNotification(BlindWindowNotice.NOTIFICATION_ID)

    private fun flushNotice() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
    }

    private fun entriesJson(vararg pairs: Pair<String, String>): String {
        val array = JSONArray()
        for ((id, name) in pairs) {
            array.put(JSONObject().put("id", id).put("name", name))
        }
        return array.toString()
    }

    private fun extractIv(ciphertext: String): String {
        val body = ciphertext.removePrefix(BlindWindowNotice.ENCRYPTED_PREFIX)
        val separator = body.indexOf(':')
        assertTrue("ciphertext deve conter separador IV:dados", separator > 0)
        return body.substring(0, separator)
    }

    private fun flipFirstCiphertextByte(ciphertext: String): String {
        val body = ciphertext.removePrefix(BlindWindowNotice.ENCRYPTED_PREFIX)
        val separator = body.indexOf(':')
        val iv = body.substring(0, separator)
        val bytes = Base64.getDecoder().decode(body.substring(separator + 1))
        bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        return "${BlindWindowNotice.ENCRYPTED_PREFIX}$iv:${Base64.getEncoder().encodeToString(bytes)}"
    }

    private fun throwingActivationController(secretMessage: String): ActivationController =
        ActivationController(
            store = MemoryActivationStore(),
            verifier = LicenseVerifier(emptyMap()),
            deviceId = { null },
            clockStore = MemoryActivationClockStore(),
            clock = { throw IllegalStateException(secretMessage) },
        )

    @Test
    fun `blind window entries are encrypted at rest with fresh IV and no plaintext PII`() {
        val nameAna = "Cliente Secreto Alpha"
        assertTrue(BlindWindowNotice(context, now = { baseClock }).record(baseClock, chatAna, nameAna))
        val storedFirst = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue("entries deve usar prefixo enc1:", storedFirst.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        assertFalse("nome não pode aparecer em texto claro", storedFirst.contains(nameAna))
        assertFalse("conversationId não pode aparecer em texto claro", storedFirst.contains(chatAna))
        assertEquals(
            listOf(chatAna to nameAna),
            BlindWindowNotice(context, now = { baseClock }).readEntries(),
        )

        // Mesmo conteúdo JSON em nova janela precisa gerar IV aleatório novo.
        assertTrue(
            BlindWindowNotice(context, now = { baseClock + 60_000L })
                .record(baseClock + 60_000L, chatAna, nameAna),
        )
        val storedSecond = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue(storedSecond.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        assertNotEquals("nova escrita deve gerar ciphertext diferente", storedFirst, storedSecond)
        assertNotEquals("nova escrita deve gerar IV diferente", extractIv(storedFirst), extractIv(storedSecond))
        assertFalse(storedSecond.contains(nameAna))
        assertFalse(storedSecond.contains(chatAna))
        assertEquals(
            listOf(chatAna to nameAna),
            BlindWindowNotice(context, now = { baseClock + 60_000L }).readEntries(),
        )
    }

    @Test
    fun `blind window enforces MAX_ENTRIES while encrypted without re-exposing PII`() {
        val notice = BlindWindowNotice(context, now = { baseClock })
        for (i in 0 until 200) {
            val id = "wa:" + i.toString(16).padStart(64, '0')
            assertTrue(notice.record(baseClock, id, "Cliente $i"))
        }
        flushNotice()
        assertEquals(
            "200 clientes ficaram sem resposta",
            requireNotNull(blindNotice()).extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        val rawAtCap = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue(rawAtCap.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        assertFalse(rawAtCap.contains("Cliente "))
        assertEquals(200, notice.readEntries().size)

        val extraId = "wa:" + 200.toString(16).padStart(64, '0')
        assertFalse(notice.record(baseClock, extraId, "Cliente Excedente"))
        assertEquals(rawAtCap, blindPrefs.getString("entries", null))
        assertEquals(200, notice.readEntries().size)
    }

    @Test
    fun `blind window and messaging settings secret boxes are cryptographically isolated`() {
        val secretName = "Helena Isolamento"
        val settings = MessagingSettings(context, now = { baseClock })
        assertTrue(settings.recordDismissedConfirmationWarning("Aviso para $secretName", baseClock))
        val settingsCipher = requireNotNull(safetyPrefs.getString("op_dismissed_confirmations", null))
        assertTrue(settingsCipher.startsWith(MessagingSettings.DISMISSED_ENCRYPTED_PREFIX))

        val notice = BlindWindowNotice(context, now = { baseClock })
        assertTrue(notice.record(baseClock, chatAna, secretName))
        val blindCipher = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue(blindCipher.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))

        // Tenta decifrar ciphertext do MessagingSettings no BlindWindowNotice.
        ShadowLog.clear()
        assertTrue(blindPrefs.edit().putString("entries", settingsCipher).commit())
        assertTrue(notice.readEntries().isEmpty())
        val blindLogs = ShadowLog.getLogsForTag("BlindWindowNotice")
        assertEquals(1, blindLogs.size)
        assertEquals(Log.WARN, blindLogs.single().type)
        assertTrue(blindLogs.single().msg.orEmpty().contains("AEADBadTagException"))
        assertFalse(blindLogs.single().msg.orEmpty().contains(secretName))

        // Tenta decifrar ciphertext do BlindWindowNotice no MessagingSettings.
        ShadowLog.clear()
        assertTrue(safetyPrefs.edit().putString("op_dismissed_confirmations", blindCipher).commit())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        val settingsLogs = ShadowLog.getLogsForTag("MessagingSettings")
        assertEquals(1, settingsLogs.size)
        assertEquals(Log.WARN, settingsLogs.single().type)
        assertTrue(settingsLogs.single().msg.orEmpty().contains("AEADBadTagException"))
        assertFalse(settingsLogs.single().msg.orEmpty().contains(secretName))
    }

    @Test
    fun `legacy plaintext blind window JSON migrates transparently and re-encrypts on next record`() {
        val legacyJson = entriesJson(chatAna to "Ana Legada")
        assertTrue(
            blindPrefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putString("entries", legacyJson)
                .putBoolean("post_pending", false)
                .commit(),
        )

        val notice = BlindWindowNotice(context, now = { baseClock })
        assertEquals(listOf(chatAna to "Ana Legada"), notice.readEntries())
        assertTrue(ShadowLog.getLogsForTag("BlindWindowNotice").isEmpty())

        assertTrue(notice.record(baseClock, chatBia, "Bia Nova"))
        val migrated = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue(migrated.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        assertFalse(migrated.contains("Ana Legada"))
        assertFalse(migrated.contains("Bia Nova"))
        assertFalse(migrated.contains(chatAna))
        assertFalse(migrated.contains(chatBia))
        assertEquals(listOf(chatAna to "Ana Legada", chatBia to "Bia Nova"), notice.readEntries())

        flushNotice()
        assertEquals(
            "2 clientes ficaram sem resposta",
            requireNotNull(blindNotice()).extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
    }

    @Test
    fun `legacy plaintext blind window JSON re-encrypts when updating an existing contact name`() {
        assertTrue(
            blindPrefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putString("entries", entriesJson(chatAna to "Ana Antiga"))
                .putBoolean("post_pending", false)
                .commit(),
        )

        val notice = BlindWindowNotice(context, now = { baseClock })
        assertTrue(notice.record(baseClock, chatAna, "Ana Atualizada"))
        val migrated = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue(migrated.startsWith(BlindWindowNotice.ENCRYPTED_PREFIX))
        assertFalse(migrated.contains("Ana Antiga"))
        assertFalse(migrated.contains("Ana Atualizada"))
        assertFalse(migrated.contains(chatAna))
        assertEquals(listOf(chatAna to "Ana Atualizada"), notice.readEntries())
    }

    @Test
    fun `blind window secretBox encrypt returning null refuses plaintext storage and preserves previous data`() {
        val secretName = "Cliente Sigiloso"
        val failingBox = object : SecretBox {
            override fun encrypt(plaintext: String): String? = null
            override fun decrypt(ciphertext: String): String = throw IllegalStateException("indisponível")
        }
        var posted = 0
        val failingNotice = BlindWindowNotice(context, now = { baseClock }, secretBox = failingBox) { _, _ ->
            posted++
        }

        // Janela vazia: não grava texto claro nem agenda postagem.
        assertFalse(failingNotice.record(baseClock, chatAna, secretName))
        assertTrue(blindPrefs.all.isEmpty())
        flushNotice()
        assertEquals(0, posted)
        assertNull(blindNotice())
        val logs = ShadowLog.getLogsForTag("BlindWindowNotice")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("falha ao cifrar"))
        assertFalse(logs.single().msg.orEmpty().contains(secretName))
        assertFalse(logs.single().msg.orEmpty().contains(chatAna))

        // Janela anterior válida não é sobrescrita nem cancelada quando nova escrita falha ao cifrar.
        assertTrue(BlindWindowNotice(context, now = { baseClock }).record(baseClock, chatAna, "Ana Salva"))
        val previousRaw = requireNotNull(blindPrefs.getString("entries", null))
        ShadowLog.clear()
        assertFalse(failingNotice.record(baseClock + 60_000L, chatBia, "Bia Falha"))
        assertEquals(previousRaw, blindPrefs.getString("entries", null))
        assertEquals(baseClock, blindPrefs.getLong("window_from", 0L))
        val overwriteLogs = ShadowLog.getLogsForTag("BlindWindowNotice")
        assertEquals(1, overwriteLogs.size)
        assertFalse(overwriteLogs.single().msg.orEmpty().contains("Bia Falha"))
        assertFalse(overwriteLogs.single().msg.orEmpty().contains(chatBia))
    }

    @Test
    fun `blind window secretBox encrypt throwing exception returns false without plaintext or PII leak`() {
        val secretName = "Maria Excecao"
        val throwingBox = object : SecretBox {
            override fun encrypt(plaintext: String): String? =
                throw IllegalStateException("segredo-encrypt-$secretName-$chatAna")
            override fun decrypt(ciphertext: String): String =
                throw IllegalStateException("segredo-decrypt-$secretName")
        }
        val notice = BlindWindowNotice(context, now = { baseClock }, secretBox = throwingBox)

        assertFalse(notice.record(baseClock, chatAna, secretName))
        assertTrue(blindPrefs.all.isEmpty())
        val logs = ShadowLog.getLogsForTag("BlindWindowNotice")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("IllegalStateException"))
        assertFalse(logs.single().msg.orEmpty().contains(secretName))
        assertFalse(logs.single().msg.orEmpty().contains(chatAna))
        assertFalse(logs.single().msg.orEmpty().contains("segredo-encrypt"))
    }

    @Test
    fun `blind window corrupted ciphertext tampered GCM tag broken JSON and anonymous error log safely`() {
        val notice = BlindWindowNotice(context, now = { baseClock })

        // 1) Formato enc1 inválido com PII no corpo.
        assertTrue(blindPrefs.edit().putString("entries", "enc1:invalido-Ana-segredo").commit())
        assertTrue(notice.readEntries().isEmpty())

        // 2) Ciphertext válido com byte adulterado (tag GCM inválida).
        assertTrue(notice.record(baseClock, chatAna, "Laura GCM"))
        val validCipher = requireNotNull(blindPrefs.getString("entries", null))
        assertTrue(blindPrefs.edit().putString("entries", flipFirstCiphertextByte(validCipher)).commit())
        assertTrue(notice.readEntries().isEmpty())

        // 3) JSON legado quebrado com suposto nome de cliente.
        assertTrue(blindPrefs.edit().putString("entries", "{quebrado-Carlos-segredo").commit())
        assertTrue(notice.readEntries().isEmpty())

        // 4) Exceção anônima (simpleName vazio) usa fallback "Exception" sem vazar mensagem.
        val anonymousBox = object : SecretBox {
            override fun encrypt(plaintext: String): String? = null
            override fun decrypt(ciphertext: String): String =
                throw object : RuntimeException("pii-anonima-Pedro") {}
        }
        assertTrue(blindPrefs.edit().putString("entries", "enc1:qualquer").commit())
        assertTrue(BlindWindowNotice(context, now = { baseClock }, secretBox = anonymousBox).readEntries().isEmpty())

        // 5) Valor em branco não gera aviso espúrio.
        assertTrue(blindPrefs.edit().putString("entries", "   ").commit())
        assertTrue(notice.readEntries().isEmpty())

        val logs = ShadowLog.getLogsForTag("BlindWindowNotice")
        assertEquals("os 4 erros devem emitir Log.w", 4, logs.size)
        assertTrue(logs.all { it.type == Log.WARN })
        assertTrue(logs.any { it.msg.orEmpty().contains("IllegalArgumentException") })
        assertTrue(logs.any { it.msg.orEmpty().contains("AEADBadTagException") })
        assertTrue(logs.any { it.msg.orEmpty().contains("JSONException") })
        assertTrue(logs.any { it.msg.orEmpty().endsWith(": Exception") })
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("Ana") || msg.contains("Laura") || msg.contains("Carlos") ||
                    msg.contains("Pedro") || msg.contains("segredo") || msg.contains("invalido") ||
                    msg.contains("pii-anonima")
            },
        )
    }

    @Test
    fun `blind window retryPending with corrupted ciphertext clears unreadable entries and logs safe warning`() {
        assertTrue(
            blindPrefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseClock)
                .putBoolean("post_pending", true)
                .putString("entries", "enc1:adulterado-Joao-wa:xyz")
                .commit(),
        )

        assertFalse(BlindWindowNotice(context, now = { baseClock }).retryPending())
        assertTrue("pendência com cifra ilegível deve ser limpa", blindPrefs.all.isEmpty())
        flushNotice()
        assertNull(blindNotice())

        val logs = ShadowLog.getLogsForTag("BlindWindowNotice")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("IllegalArgumentException"))
        assertFalse(logs.single().msg.orEmpty().contains("Joao"))
        assertFalse(logs.single().msg.orEmpty().contains("wa:xyz"))
        assertFalse(logs.single().msg.orEmpty().contains("adulterado"))
    }

    @Test
    fun `dispatcher cache corrupted JSON logs simpleName without PII and deletes file`() {
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText("{quebrado-Cliente-Secreto-wa:abc", Charsets.UTF_8)

        assertEquals(DispatcherCacheSnapshot.EMPTY, FileDispatcherCacheStore.forContext(context).read())
        assertFalse("arquivo corrompido deve ser removido", cacheFile.exists())

        val logs = ShadowLog.getLogsForTag("DispatcherCacheStore")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("JSONException"))
        assertTrue(
            logs.none {
                val msg = it.msg.orEmpty()
                msg.contains("Cliente") || msg.contains("Secreto") ||
                    msg.contains("wa:abc") || msg.contains("quebrado")
            },
        )
    }

    @Test
    fun `robot watchdog expiredByUnconfirmedClock logs simpleName without PII and returns false`() {
        ActivationRuntime.setForTest(throwingActivationController("segredo-exp-clock"))

        assertFalse(RobotWatchdog.expiredByUnconfirmedClock(context))

        val logs = ShadowLog.getLogsForTag("RobotWatchdog")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("IllegalStateException"))
        assertFalse(logs.single().msg.orEmpty().contains("segredo-exp-clock"))
    }

    @Test
    fun `robot watchdog licenseConfirmed logs simpleName without PII and returns false`() {
        ActivationRuntime.setForTest(throwingActivationController("segredo-license-clock"))

        assertFalse(RobotWatchdog.licenseConfirmed(context))

        val logs = ShadowLog.getLogsForTag("RobotWatchdog")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("IllegalStateException"))
        assertFalse(logs.single().msg.orEmpty().contains("segredo-license-clock"))
    }

    @Test
    fun `robot watchdog businessZone logs simpleName without PII and falls back to DEFAULT_STORE_ZONE`() {
        val throwingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context =
                throw IllegalStateException("segredo-biz-zone")
        }

        assertEquals(DEFAULT_STORE_ZONE, RobotWatchdog.businessZone(throwingContext))

        val logs = ShadowLog.getLogsForTag("RobotWatchdog")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("IllegalStateException"))
        assertFalse(logs.single().msg.orEmpty().contains("segredo-biz-zone"))
    }

    @Test
    fun `robot watchdog alertZone logs simpleName without PII and falls back to DEFAULT_STORE_ZONE`() {
        val throwingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context =
                throw IllegalStateException("segredo-alert-zone")
        }

        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            val actual = RobotWatchdog.alertZone(throwingContext)
            assertEquals(DEFAULT_STORE_ZONE, actual)
            assertNotEquals(ZoneId.systemDefault(), actual)
        } finally {
            TimeZone.setDefault(prevTz)
        }

        val logs = ShadowLog.getLogsForTag("RobotWatchdog")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertTrue(logs.single().msg.orEmpty().contains("IllegalStateException"))
        assertFalse(logs.single().msg.orEmpty().contains("segredo-alert-zone"))
    }
}
