package com.barberflow.app.activation

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

/**
 * Onde fica o "maior instante já visto" do teste grátis (desenho 19/12/2026, emenda 4).
 *
 * Arquivo À PARTE do código de ativação, de propósito: o código permanente nunca passa por aqui, então um arquivo
 * apagado, estragado ou com um valor absurdo (2099) não pode trancar quem já pagou. `read` NUNCA lança no arquivo
 * de verdade (ilegível = ausente = `null`); `write` lança [ActivationStorageException] se não conseguir gravar, e
 * quem chama trata como "não gravei desta vez".
 */
interface ActivationClockStore {
    fun read(): Instant?
    fun write(value: Instant)
}

/** Só em memória: o padrão de quem não passa um arquivo (testes antigos, controller travado). */
class MemoryActivationClockStore(@Volatile private var value: Instant? = null) : ActivationClockStore {
    override fun read(): Instant? = value
    override fun write(value: Instant) { this.value = value }
}

/**
 * Um número (milissegundos desde 1970, em texto ASCII) gravado de forma atômica em `noBackupFilesDir`: não vai
 * para backup de nuvem nem para outro aparelho; "apagar dados" do app apaga este arquivo junto com a ativação
 * (limite aceito de app offline: quem apaga os dados e atrasa o relógio pode reusar um código de teste).
 * "Sair" do app (`deactivate`) não mexe nele.
 */
class FileActivationClockStore(private val file: File) : ActivationClockStore {
    override fun read(): Instant? = synchronized(lock) {
        try {
            if (!file.isFile && !sibling(BACKUP).isFile) return@synchronized null
            val bytes = AtomicFile(file).openRead().use { input ->
                val buffer = ByteArray(MAX_FILE_BYTES + 1)
                var count = 0
                while (count < buffer.size) {
                    val read = input.read(buffer, count, buffer.size - count)
                    if (read == -1) break
                    count += read
                }
                if (count !in 1..MAX_FILE_BYTES) return@synchronized null
                buffer.copyOf(count)
            }
            val millis = String(bytes, Charsets.US_ASCII).trim().toLong()
            if (millis !in 1..MAX_MILLIS) null else Instant.ofEpochMilli(millis)
        } catch (_: Exception) {
            null
        }
    }

    override fun write(value: Instant): Unit = synchronized(lock) {
        val bytes = value.toEpochMilli().toString().toByteArray(Charsets.US_ASCII)
        val atomic = AtomicFile(file)
        var stream: FileOutputStream? = null
        try {
            file.parentFile?.mkdirs()
            stream = atomic.startWrite()
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
            stream = null
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) throw ActivationStorageException()
        } catch (_: Exception) {
            stream?.let { pending -> runCatching { atomic.failWrite(pending) } }
            throw ActivationStorageException()
        }
    }

    private fun sibling(suffix: String) = File(file.path + suffix)

    companion object {
        /** `Long.MAX_VALUE` em texto tem 19 caracteres; o limite folgado barra lixo grande sem ler tudo. */
        private const val MAX_FILE_BYTES = 32
        /** Ano 9999: acima disso o número não é um instante que este app tenha gravado. */
        private const val MAX_MILLIS = 253_402_300_799_999L
        private const val BACKUP = ".bak"
        private val lock = Any()
    }
}
