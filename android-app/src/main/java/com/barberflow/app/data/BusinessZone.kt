package com.barberflow.app.data

import androidx.room.withTransaction
import com.barberflow.app.instalacao.resolveBrazilTimezoneOptionId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId

/** Fuso padrão do negócio quando a configuração está vazia ou inválida. */
internal val DEFAULT_STORE_ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")

/** Fuso do negócio a partir do identificador salvo; vazio ou inválido cai em [DEFAULT_STORE_ZONE]. */
internal fun resolveStoreTimeZone(rawTimezone: String?): ZoneId {
    val raw = rawTimezone?.trim().orEmpty()
    if (raw.isEmpty()) return DEFAULT_STORE_ZONE
    return try {
        ZoneId.of(raw)
    } catch (_: DateTimeException) {
        DEFAULT_STORE_ZONE
    }
}

/** Fuso do negócio salvo nas configurações do robô; vazio ou inválido cai em [DEFAULT_STORE_ZONE]. */
internal suspend fun resolveStoreTimeZone(db: AppDatabase): ZoneId =
    resolveStoreTimeZone(db.dao().settingsValue()?.timezone)

/**
 * Em aparelho novo (sem linha em `bot_settings` e sem dados locais), grava o fuso do celular
 * dentre as opções da tela de Funcionamento. Roda fora da thread principal, numa única transação
 * e sob a trava de manutenção para nunca concorrer com restauração ou exclusão.
 */
internal suspend fun initializeStoreTimezoneIfEmpty(db: AppDatabase): String? = withContext(Dispatchers.IO) {
    val candidate = resolveBrazilTimezoneOptionId(ZoneId.systemDefault(), Instant.now()) ?: return@withContext null
    DataMaintenanceLock.withProcessingIfIdle {
        db.withTransaction {
            val dao = db.dao()
            if (dao.settingsValue() != null) return@withTransaction null
            if (dao.hasAnyBusinessData() != 0) return@withTransaction null
            dao.saveSettings(BotSettingsEntity(paused = true, timezone = candidate))
            candidate
        }
    }
}
