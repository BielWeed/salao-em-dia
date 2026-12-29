package com.barberflow.app.messaging

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Diário do robô: os números que provam (ou derrubam) a versão simples no celular de verdade — quedas do ouvinte e
 * quanto duraram, atraso entre a mensagem do cliente e a resposta, atraso do vigia, balde de espera do Android
 * (App Standby) e se a bateria está liberada. Só horas e números: nunca nome, telefone ou texto de cliente.
 *
 * Arquivo próprio ("robot_diary"), fora da trava de segurança. Nenhum método lança: medir nunca pode derrubar o robô.
 * Leitura: tela Saúde do sistema, ou `adb shell dumpsys activity service com.salaoemdia.app/com.barberflow.app.messaging.WhatsAppNotificationService`.
 */
internal class RobotDiary(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** O ouvinte voltou depois de [durationMs] sem sinal de vida (início = último sinal de vida). */
    fun recordOutage(from: Long, durationMs: Long) = guard {
        preferences.edit().append(listOf(Event(now(), QUEDA, durationMs, from))).apply()
    }

    /** O Android desligou o ouvinte (com o processo ainda vivo). */
    fun recordDisconnected() = guard { preferences.edit().append(listOf(Event(now(), DESCONECTOU))).apply() }

    /** Resposta entregue ao WhatsApp [delayMs] depois da mensagem do cliente. */
    fun recordReply(delayMs: Long) = guard {
        val delay = delayMs.coerceAtLeast(0L)
        val band = when {
            delay <= 30_000L -> KEY_REPLY_30S
            delay <= 120_000L -> KEY_REPLY_2MIN
            delay <= 600_000L -> KEY_REPLY_10MIN
            else -> KEY_REPLY_MORE
        }
        val editor = preferences.edit()
            .putInt(KEY_REPLY_COUNT, preferences.getInt(KEY_REPLY_COUNT, 0) + 1)
            .putLong(KEY_REPLY_SUM, preferences.getLong(KEY_REPLY_SUM, 0L) + delay)
            .putLong(KEY_REPLY_MAX, maxOf(preferences.getLong(KEY_REPLY_MAX, 0L), delay))
            .putInt(band, preferences.getInt(band, 0) + 1)
        // Resposta rápida é a regra: só a lenta (mais de 2 min) entra na lista de eventos, para não empurrar as quedas.
        editor.append(if (delay > 120_000L) listOf(Event(now(), RESPOSTA_LENTA, delay)) else emptyList()).apply()
    }

    /**
     * Uma rodada do vigia: [lateMs] = quanto o alarme atrasou do previsto (-1 = sem previsão), [bucket] = balde de espera
     * (null = não deu para ler), [batteryFree] = bateria liberada (null = não deu para ler), [listenerUp] = ouvinte vivo.
     */
    fun recordTick(lateMs: Long, bucket: Int?, batteryFree: Boolean?, listenerUp: Boolean) = guard {
        val at = now()
        val added = mutableListOf<Event>()
        val editor = preferences.edit().putInt(KEY_TICKS, preferences.getInt(KEY_TICKS, 0) + 1)
        if (lateMs >= 0L) {
            editor.putLong(KEY_TICK_LATE_MAX, maxOf(preferences.getLong(KEY_TICK_LATE_MAX, 0L), lateMs))
            if (lateMs > TICK_LATE_EVENT_MS) added += Event(at, VIGIA_ATRASOU, lateMs)
        }
        if (!listenerUp) {
            editor.putInt(KEY_TICKS_DOWN, preferences.getInt(KEY_TICKS_DOWN, 0) + 1)
            added += Event(at, VIGIA_SEM_OUVINTE)
        }
        if (bucket != null) {
            editor.putInt(KEY_BUCKET_PREFIX + bucket, preferences.getInt(KEY_BUCKET_PREFIX + bucket, 0) + 1)
            if (bucket != preferences.getInt(KEY_LAST_BUCKET, -1)) {
                editor.putInt(KEY_LAST_BUCKET, bucket)
                added += Event(at, BALDE, bucket.toLong())
            }
        }
        if (batteryFree != null) {
            val code = if (batteryFree) 1 else 0
            if (code != preferences.getInt(KEY_LAST_BATTERY, -1)) {
                editor.putInt(KEY_LAST_BATTERY, code)
                added += Event(at, BATERIA, code.toLong())
            }
        }
        editor.append(added).apply()
    }

    /** Eventos gravados, do mais antigo ao mais novo (no máximo [MAX_EVENTS]). */
    fun events(): List<Event> = try {
        synchronized(LOCK) {
            preferences.getString(KEY_EVENTS, null).orEmpty().lineSequence().mapNotNull(Event::parse).toList()
        }
    } catch (_: RuntimeException) {
        emptyList()
    }

    /** O diário em linhas legíveis (português), para a tela e para o `dumpsys`. */
    fun report(watch: RobotWatchState?, zone: ZoneId = DEFAULT_STORE_ZONE): List<String> = try {
        val time = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss", DIARY_LOCALE).withZone(zone)
        val lines = mutableListOf<String>()
        if (watch != null) {
            val blind = watch.blindStatsSnapshot()
            lines += "Quedas do ouvinte: ${blind.windowCount}; total ${minutes(blind.totalDurationMs)}; " +
                "maior ${minutes(blind.maxDurationMs)}; última ${minutes(blind.lastDurationMs)}"
            val stopped = watch.stoppedWithoutWarning
            lines += "Parou sem avisar: ${stopped.total}"
        }
        // Snapshot único sob LOCK para não misturar contadores e eventos de gravações concorrentes;
        // watch fica fora de LOCK para nunca aninhar travas.
        val snapshot = synchronized(LOCK) {
            ReportSnapshot(
                replies = preferences.getInt(KEY_REPLY_COUNT, 0),
                replySumMs = preferences.getLong(KEY_REPLY_SUM, 0L),
                replyMaxMs = preferences.getLong(KEY_REPLY_MAX, 0L),
                reply30s = preferences.getInt(KEY_REPLY_30S, 0),
                reply2min = preferences.getInt(KEY_REPLY_2MIN, 0),
                reply10min = preferences.getInt(KEY_REPLY_10MIN, 0),
                replyMore = preferences.getInt(KEY_REPLY_MORE, 0),
                ticks = preferences.getInt(KEY_TICKS, 0),
                ticksDown = preferences.getInt(KEY_TICKS_DOWN, 0),
                tickLateMaxMs = preferences.getLong(KEY_TICK_LATE_MAX, 0L),
                buckets = BUCKET_NAMES.keys.mapNotNull { code ->
                    preferences.getInt(KEY_BUCKET_PREFIX + code, 0).takeIf { it > 0 }?.let { "${bucketName(code)} $it" }
                },
                lastBucket = preferences.getInt(KEY_LAST_BUCKET, -1),
                lastBattery = preferences.getInt(KEY_LAST_BATTERY, -1),
                events = events(),
            )
        }
        val average = if (snapshot.replies > 0) snapshot.replySumMs / snapshot.replies else 0L
        lines += "Respostas medidas: ${snapshot.replies}; média ${seconds(average)}; maior ${seconds(snapshot.replyMaxMs)}; " +
            "até 30 s ${snapshot.reply30s}, até 2 min ${snapshot.reply2min}, " +
            "até 10 min ${snapshot.reply10min}, mais ${snapshot.replyMore}"
        val ticksLabel = if (snapshot.ticks == 1) "1 rodada" else "${snapshot.ticks} rodadas"
        lines += "Vigia: $ticksLabel; ${snapshot.ticksDown} sem ouvinte; " +
            "maior atraso ${minutes(snapshot.tickLateMaxMs)}"
        lines += "Balde do Android: agora ${bucketName(snapshot.lastBucket)}" +
            if (snapshot.buckets.isEmpty()) "" else "; rodadas: ${snapshot.buckets.joinToString(", ")}"
        lines += "Bateria: " + when (snapshot.lastBattery) {
            1 -> "liberada"
            0 -> "com otimização (pode parar o robô)"
            else -> "não medida"
        }
        snapshot.events.reversed().take(REPORT_EVENTS).forEach { event ->
            lines += "${time.format(Instant.ofEpochMilli(event.at))} ${describe(event, time)}"
        }
        lines
    } catch (_: RuntimeException) {
        listOf("Diário indisponível")
    }

    private fun describe(event: Event, time: DateTimeFormatter): String = when (event.type) {
        QUEDA -> "ouvinte voltou após ${minutes(event.value)} sem sinal (desde ${time.format(Instant.ofEpochMilli(event.extra))})"
        DESCONECTOU -> "Android desligou o ouvinte"
        RESPOSTA_LENTA -> "resposta lenta: ${seconds(event.value)} depois da mensagem"
        VIGIA_ATRASOU -> "vigia atrasou ${minutes(event.value)}"
        VIGIA_SEM_OUVINTE -> "vigia achou o ouvinte desligado"
        BALDE -> "balde do Android: ${bucketName(event.value.toInt())}"
        BATERIA -> if (event.value == 1L) "bateria liberada" else "bateria com otimização"
        else -> event.type
    }

    /** Um único append por edição: duas chamadas no mesmo editor leriam a mesma lista antiga e a 2ª apagaria a 1ª. */
    private fun SharedPreferences.Editor.append(added: List<Event>): SharedPreferences.Editor {
        if (added.isEmpty()) return this
        val kept = (events() + added).takeLast(MAX_EVENTS)
        return putString(KEY_EVENTS, kept.joinToString("\n") { it.encode() })
    }

    /** Trava única: vigia, ouvinte e envio gravam de threads diferentes, e cada gravação lê antes de somar. */
    private inline fun guard(block: () -> Unit) {
        try {
            synchronized(LOCK) { block() }
        } catch (error: RuntimeException) {
            Log.w("RobotDiary", "falha ao gravar diário do robô: ${error.javaClass.simpleName}")
        }
    }

    private class ReportSnapshot(
        val replies: Int,
        val replySumMs: Long,
        val replyMaxMs: Long,
        val reply30s: Int,
        val reply2min: Int,
        val reply10min: Int,
        val replyMore: Int,
        val ticks: Int,
        val ticksDown: Int,
        val tickLateMaxMs: Long,
        val buckets: List<String>,
        val lastBucket: Int,
        val lastBattery: Int,
        val events: List<Event>,
    )

    internal data class Event(val at: Long, val type: String, val value: Long = 0L, val extra: Long = 0L) {
        fun encode(): String = "$at;$type;$value;$extra"

        companion object {
            fun parse(line: String): Event? {
                val parts = line.split(';')
                if (parts.size != 4) return null
                return Event(parts[0].toLongOrNull() ?: return null, parts[1], parts[2].toLongOrNull() ?: 0L, parts[3].toLongOrNull() ?: 0L)
            }
        }
    }

    companion object {
        private val LOCK = Any()
        private val DIARY_LOCALE: Locale = Locale.forLanguageTag("pt-BR")
        const val QUEDA = "QUEDA"
        const val DESCONECTOU = "DESCONECTOU"
        const val RESPOSTA_LENTA = "RESPOSTA_LENTA"
        const val VIGIA_ATRASOU = "VIGIA_ATRASOU"
        const val VIGIA_SEM_OUVINTE = "VIGIA_SEM_OUVINTE"
        const val BALDE = "BALDE"
        const val BATERIA = "BATERIA"
        const val MAX_EVENTS = 80
        private const val REPORT_EVENTS = 30
        /** Alarme do vigia mais de 5 min atrasado (o intervalo é 10 min): o Android está segurando o app. */
        const val TICK_LATE_EVENT_MS = 5 * 60_000L
        private const val FILE = "robot_diary"
        private const val KEY_EVENTS = "events"
        private const val KEY_REPLY_COUNT = "reply_count"
        private const val KEY_REPLY_SUM = "reply_sum_ms"
        private const val KEY_REPLY_MAX = "reply_max_ms"
        private const val KEY_REPLY_30S = "reply_30s"
        private const val KEY_REPLY_2MIN = "reply_2min"
        private const val KEY_REPLY_10MIN = "reply_10min"
        private const val KEY_REPLY_MORE = "reply_more"
        private const val KEY_TICKS = "ticks"
        private const val KEY_TICKS_DOWN = "ticks_listener_down"
        private const val KEY_TICK_LATE_MAX = "tick_late_max_ms"
        private const val KEY_BUCKET_PREFIX = "bucket_"
        private const val KEY_LAST_BUCKET = "last_bucket"
        private const val KEY_LAST_BATTERY = "last_battery_free"

        private val BUCKET_NAMES = linkedMapOf(
            5 to "isento", 10 to "ativo", 20 to "em uso", 30 to "frequente", 40 to "raro", 45 to "restrito", 50 to "nunca",
        )

        fun bucketName(code: Int): String = BUCKET_NAMES[code] ?: if (code < 0) "não medido" else "código $code"

        private fun minutes(ms: Long): String = if (ms < 60_000L) "${ms / 1000} s" else "${ms / 60_000L} min"

        private fun seconds(ms: Long): String = if (ms < 120_000L) "${ms / 1000} s" else "${ms / 60_000L} min"

        /** Balde de espera do app (API 28+); `null` em Android mais antigo ou se o sistema falhar. */
        fun readBucket(context: Context): Int? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
            } else {
                null
            }
        } catch (_: RuntimeException) {
            null
        }

        /** Bateria liberada para o app (`null` se o sistema falhar). */
        fun readBatteryFree(context: Context): Boolean? = try {
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: RuntimeException) {
            null
        }
    }
}
