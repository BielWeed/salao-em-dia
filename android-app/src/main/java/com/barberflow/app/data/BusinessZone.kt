package com.barberflow.app.data

import java.time.DateTimeException
import java.time.ZoneId

/** Fuso padrão do negócio quando a configuração está vazia ou inválida. */
internal val DEFAULT_STORE_ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")

/** Fuso do negócio salvo nas configurações do robô; vazio ou inválido cai em [DEFAULT_STORE_ZONE]. */
internal suspend fun resolveStoreTimeZone(db: AppDatabase): ZoneId {
    val raw = db.dao().settingsValue()?.timezone?.trim().orEmpty()
    if (raw.isEmpty()) return DEFAULT_STORE_ZONE
    return try {
        ZoneId.of(raw)
    } catch (_: DateTimeException) {
        DEFAULT_STORE_ZONE
    }
}
