package com.barberflow.app.activation

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

/**
 * Estado persistido de um salto futuro do relógio ainda em período de confirmação (6 h).
 *
 * [wallMs]: hora do celular no início deste trecho (ms desde 1970).
 * [uptimeMs]: `elapsedRealtime` no início deste trecho (ms desde que o celular ligou).
 * [accumulatedUptimeMs]: tempo já confirmado em trechos anteriores do mesmo salto.
 * [bootCount]: valor de `Settings.Global.BOOT_COUNT` do trecho (`null` = indisponível ou registro antigo de 3 campos).
 */
data class PendingClockJump(
    val wallMs: Long,
    val uptimeMs: Long,
    val accumulatedUptimeMs: Long = 0L,
    val bootCount: Int? = null,
)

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
    fun readPendingJump(): PendingClockJump? = null
    fun writePendingJump(jump: PendingClockJump?) {}
}

/** Só em memória: o padrão de quem não passa um arquivo (testes antigos, controller travado). */
class MemoryActivationClockStore(@Volatile private var value: Instant? = null) : ActivationClockStore {
    @Volatile private var pendingJump: PendingClockJump? = null

    override fun read(): Instant? = value
    override fun write(value: Instant) { this.value = value }
    override fun readPendingJump(): PendingClockJump? = pendingJump
    override fun writePendingJump(jump: PendingClockJump?) { this.pendingJump = jump }
}

/**
 * Um número (milissegundos desde 1970, em texto ASCII) gravado de forma atômica em `noBackupFilesDir`: não vai
 * para backup de nuvem nem para outro aparelho; "apagar dados" do app apaga este arquivo junto com a ativação
 * (limite aceito de app offline: quem apaga os dados e atrasa o relógio pode reusar um código de teste).
 * "Sair" do app (`deactivate`) não mexe nele.
 */
class FileActivationClockStore(private val file: File) : ActivationClockStore {
    private val jumpFile: File = File(file.parentFile, jumpFileName(file.name))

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
        writeBytesAtomically(file, bytes)
    }

    override fun readPendingJump(): PendingClockJump? = synchronized(lock) {
        try {
            val backup = File(jumpFile.path + BACKUP)
            if (!jumpFile.isFile && !backup.isFile) {
                val pending = File(jumpFile.path + NEW)
                if (!jumpFile.exists() && pending.exists()) pending.delete()
                return@synchronized null
            }
            val bytes = AtomicFile(jumpFile).openRead().use { input ->
                val buffer = ByteArray(MAX_JUMP_FILE_BYTES + 1)
                var count = 0
                while (count < buffer.size) {
                    val read = input.read(buffer, count, buffer.size - count)
                    if (read == -1) break
                    count += read
                }
                if (count !in 1..MAX_JUMP_FILE_BYTES) return@synchronized null
                buffer.copyOf(count)
            }
            val parts = String(bytes, Charsets.US_ASCII).trim().split(':')
            if (parts.size != 3 && parts.size != 4) return@synchronized null
            val wallMs = parts[0].toLong()
            val uptimeMs = parts[1].toLong()
            val accumulatedUptimeMs = parts[2].toLong()
            val bootCount = if (parts.size == 4) parts[3].toInt() else null
            if (wallMs !in 1..MAX_MILLIS || uptimeMs < 0L || accumulatedUptimeMs !in 0L..MAX_MILLIS ||
                (bootCount != null && bootCount < 0)
            ) {
                null
            } else {
                PendingClockJump(wallMs, uptimeMs, accumulatedUptimeMs, bootCount)
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun writePendingJump(jump: PendingClockJump?): Unit = synchronized(lock) {
        if (jump == null) {
            try {
                val backup = File(jumpFile.path + BACKUP)
                val pending = File(jumpFile.path + NEW)
                AtomicFile(jumpFile).delete()
                backup.delete()
                pending.delete()
                if (jumpFile.exists() || backup.exists() || pending.exists()) throw ActivationStorageException()
            } catch (_: Exception) {
                throw ActivationStorageException()
            }
            return@synchronized
        }
        if (jump.wallMs !in 1..MAX_MILLIS || jump.uptimeMs < 0L ||
            jump.accumulatedUptimeMs !in 0L..MAX_MILLIS ||
            (jump.bootCount != null && jump.bootCount < 0)
        ) {
            throw ActivationStorageException()
        }
        val encoded = if (jump.bootCount != null) {
            "${jump.wallMs}:${jump.uptimeMs}:${jump.accumulatedUptimeMs}:${jump.bootCount}"
        } else {
            "${jump.wallMs}:${jump.uptimeMs}:${jump.accumulatedUptimeMs}"
        }
        val bytes = encoded.toByteArray(Charsets.US_ASCII)
        writeBytesAtomically(jumpFile, bytes)
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val atomic = AtomicFile(target)
        var stream: FileOutputStream? = null
        try {
            target.parentFile?.mkdirs()
            stream = atomic.startWrite()
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
            stream = null
            if (!target.isFile || !target.readBytes().contentEquals(bytes)) throw ActivationStorageException()
        } catch (_: Exception) {
            stream?.let { pending -> runCatching { atomic.failWrite(pending) } }
            throw ActivationStorageException()
        }
    }

    private fun sibling(suffix: String) = File(file.path + suffix)

    companion object {
        /** `Long.MAX_VALUE` em texto tem 19 caracteres; o limite folgado barra lixo grande sem ler tudo. */
        private const val MAX_FILE_BYTES = 32
        private const val MAX_JUMP_FILE_BYTES = 128
        /** Ano 9999: acima disso o número não é um instante que este app tenha gravado. */
        private const val MAX_MILLIS = 253_402_300_799_999L
        private const val BACKUP = ".bak"
        private const val NEW = ".new"
        private val lock = Any()

        private fun jumpFileName(name: String): String = when {
            name == "activation-clock.v1" -> "activation-clock-jump.v1"
            name.endsWith(".v1") -> name.removeSuffix(".v1") + "-jump.v1"
            else -> "$name-jump.v1"
        }
    }
}
