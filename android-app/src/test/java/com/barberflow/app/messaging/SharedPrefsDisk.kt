package com.barberflow.app.messaging

import android.content.SharedPreferences
import java.io.File

/**
 * Falha de disco de VERDADE para o `SharedPreferencesImpl` do Android (Robolectric roda o codigo real), em vez de um editor falso que
 * recusa sem mexer na memoria. O `commit()` real aplica a mudanca na MEMORIA antes de gravar e nao desfaz se a gravacao falhar; um
 * editor falso que devolve `false` sem aplicar esconde exatamente essa RAM adiantada (a falha do CacaK2bTest, caca K3d).
 */
internal fun sharedPrefsField(prefs: SharedPreferences, name: String) =
    prefs.javaClass.getDeclaredField(name).apply { isAccessible = true }

/** Quantas vezes o `SharedPreferencesImpl` registrou uma mudanca em memoria (cada `commit()`/`apply()` COM mudanca soma 1). */
internal fun sharedPrefsMemoryGeneration(prefs: SharedPreferences): Long = sharedPrefsField(prefs, "mCurrentMemoryStateGeneration").getLong(prefs)

/** O que ESTA NO ARQUIVO (nao na memoria). */
internal fun sharedPrefsDiskText(prefs: SharedPreferences): String {
    val file = sharedPrefsField(prefs, "mFile").get(prefs) as File
    return if (file.exists()) file.readText() else ""
}

internal fun diskLong(text: String, key: String): Long? =
    Regex("""<long name="$key" value="(-?\d+)"\s*/>""").find(text)?.groupValues?.get(1)?.toLong()

internal fun diskBoolean(text: String, key: String): Boolean? =
    Regex("""<boolean name="$key" value="(true|false)"\s*/>""").find(text)?.groupValues?.get(1)?.toBoolean()

/**
 * Quebra o disco de [prefs]: o arquivo passa a apontar para uma pasta que nao existe (nem a pasta-mae dela, para o `mkdir` do Android
 * tambem falhar) e toda gravacao falha como numa falha de E/S. [heal] devolve o caminho de verdade. Antes de quebrar, grava o que
 * estiver pendente (os `apply()` assincronos), para o disco e a memoria partirem iguais.
 */
internal class BrokenDisk(private val prefs: SharedPreferences) {
    private val file = sharedPrefsField(prefs, "mFile")
    private val original = file.get(prefs) as File

    fun breakIt() {
        prefs.edit().commit()
        file.set(prefs, File(original.parentFile, "nao/existe/${original.name}"))
    }

    fun heal() = file.set(prefs, original)

    fun diskText(): String = if (original.exists()) original.readText() else ""
}
