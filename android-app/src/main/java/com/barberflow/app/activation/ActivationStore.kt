package com.barberflow.app.activation

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Onde o código de ativação (um token compacto) fica entre uma abertura do app e a próxima. */
interface ActivationStore {
    /** `null` = nada guardado. Qualquer arquivo ilegível lança [ActivationStorageException]. */
    fun read(): String?
    fun write(value: String)
    fun clear()
}

open class ActivationStorageException : Exception("Não foi possível acessar o código de ativação guardado.")

/** Arquivo lido do disco, mas com conteúdo estragado (vazio, acima do limite ou fora de UTF-8). */
class CorruptedActivationStorageException : ActivationStorageException()

/**
 * Arquivo UTF-8 puro (o token, sem cifra: é uma assinatura pública, não um segredo), de no máximo
 * 16 KiB, gravado de forma atômica. Fica em `noBackupFilesDir`, então não vai para backup de nuvem
 * nem para outro aparelho.
 */
class FileActivationStore(private val file: File) : ActivationStore {
    override fun read(): String? = synchronized(lock) {
        try {
            if (!file.exists() && !sibling(BACKUP).exists()) {
                val pending = sibling(NEW)
                if (pending.exists()) pending.delete()
                return@synchronized null
            }
            val bytes = AtomicFile(file).openRead().use { input ->
                // Limite independente do tamanho anunciado: o arquivo pode crescer enquanto lemos.
                val buffer = ByteArray(MAX_FILE_BYTES + 1)
                var count = 0
                while (count < buffer.size) {
                    val read = input.read(buffer, count, buffer.size - count)
                    if (read == -1) break
                    count += read
                }
                if (count !in 1..MAX_FILE_BYTES) throw CorruptedActivationStorageException()
                buffer.copyOf(count)
            }
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                throw CorruptedActivationStorageException()
            }
        } catch (corrupted: CorruptedActivationStorageException) {
            throw corrupted
        } catch (_: Exception) {
            throw ActivationStorageException()
        }
    }

    override fun write(value: String): Unit = synchronized(lock) {
        // Em UTF-8 os bytes podem passar de String.length; nem converte entrada gigante.
        if (value.isEmpty() || value.length > MAX_FILE_BYTES) throw ActivationStorageException()
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) throw ActivationStorageException()
        val atomic = AtomicFile(file)
        var stream: FileOutputStream? = null
        try {
            file.parentFile?.mkdirs()
            stream = atomic.startWrite()
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
            stream = null
            // AtomicFile às vezes só registra no log que não conseguiu publicar: confere o que ficou.
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) throw ActivationStorageException()
        } catch (_: Exception) {
            stream?.let { pending -> runCatching { atomic.failWrite(pending) } }
            throw ActivationStorageException()
        }
    }

    override fun clear(): Unit = synchronized(lock) {
        try {
            AtomicFile(file).delete()
            sibling(BACKUP).delete()
            sibling(NEW).delete()
            if (file.exists() || sibling(BACKUP).exists() || sibling(NEW).exists()) throw ActivationStorageException()
        } catch (_: Exception) {
            throw ActivationStorageException()
        }
    }

    private fun sibling(suffix: String) = File(file.path + suffix)

    companion object {
        const val MAX_FILE_BYTES = 16 * 1024
        private const val BACKUP = ".bak"
        private const val NEW = ".new"
        private val lock = Any()
    }
}
