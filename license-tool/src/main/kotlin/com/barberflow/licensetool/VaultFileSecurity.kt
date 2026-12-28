package com.barberflow.licensetool

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.util.EnumSet

/**
 * Criação segura de pasta nova e arquivo novo de chave privada do cofre.
 *
 * - Em POSIX (Linux/macOS): diretório novo com `0700` e arquivo novo atomicamente com `0600`
 *   via [Files.newByteChannel] + `CREATE_NEW, WRITE`.
 * - No Windows (NTFS): ACL restrita ao dono (e ao usuário corrente, se distinto, preservando
 *   `DELETE` para permitir o rollback de `UpdateKeyVault`), com herança para arquivos e subpastas
 *   criados dentro do diretório novo.
 * - Ignora apenas [UnsupportedOperationException] em sistemas de arquivos sem suporte (FAT32/exFAT).
 */
internal object VaultFileSecurity {
    private val DIR_POSIX_PERMISSIONS = PosixFilePermissions.fromString("rwx------")
    private val FILE_POSIX_PERMISSIONS = PosixFilePermissions.fromString("rw-------")
    private val OWNER_ACL_PERMISSIONS: Set<AclEntryPermission> = EnumSet.allOf(AclEntryPermission::class.java)
    private val DIR_ACL_FLAGS: Set<AclEntryFlag> = EnumSet.of(
        AclEntryFlag.FILE_INHERIT,
        AclEntryFlag.DIRECTORY_INHERIT,
    )
    private const val COPY_BUFFER_BYTES = 64 * 1024

    /**
     * Cria [dir] (e ancestrais faltantes, sem alterar permissões de pastas já existentes nem dos ancestrais)
     * com permissão restrita ao dono.
     */
    fun createRestrictedDirectory(dir: Path) {
        val normalized = dir.toAbsolutePath().normalize()
        if (Files.isDirectory(normalized)) return
        if (Files.exists(normalized)) {
            Files.createDirectories(normalized)
            return
        }
        normalized.parent?.let { Files.createDirectories(it) }
        val views = normalized.fileSystem.supportedFileAttributeViews()
        var created = false
        try {
            when {
                "posix" in views -> {
                    val attr = PosixFilePermissions.asFileAttribute(DIR_POSIX_PERMISSIONS)
                    try {
                        Files.createDirectory(normalized, attr)
                    } catch (_: UnsupportedOperationException) {
                        Files.createDirectory(normalized)
                    }
                    created = true
                }
                "acl" in views -> {
                    val current = lookupCurrentUser(normalized.fileSystem)
                    if (current != null) {
                        val attr = aclFileAttribute(listOf(buildAllowEntry(current, isDirectory = true)))
                        try {
                            Files.createDirectory(normalized, attr)
                        } catch (_: UnsupportedOperationException) {
                            Files.createDirectory(normalized)
                        }
                    } else {
                        Files.createDirectory(normalized)
                    }
                    created = true
                    ensureOwnerIncludedInAcl(normalized, current, isDirectory = true)
                }
                else -> {
                    Files.createDirectory(normalized)
                    created = true
                }
            }
        } catch (_: FileAlreadyExistsException) {
            if (!Files.isDirectory(normalized)) {
                throw FileAlreadyExistsException(normalized.toString())
            }
        } catch (e: Throwable) {
            if (created) {
                try {
                    Files.deleteIfExists(normalized)
                } catch (cleanupError: Throwable) {
                    e.addSuppressed(cleanupError)
                }
            }
            throw e
        }
    }

    /**
     * Cria atomicamente um arquivo novo (`CREATE_NEW` + `WRITE`) com permissão restrita ao dono,
     * grava [bytes] e executa `force(true)` antes de fechar. Se algo falhar após a criação, tenta
     * apagar o arquivo recém-criado antes de relançar. Nunca apaga um arquivo que já existia
     * ([FileAlreadyExistsException]).
     */
    fun writeRestrictedNewFile(path: Path, bytes: ByteArray) {
        writeRestrictedNewFileWithChannel(path) { ch ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                ch.write(buffer)
            }
            ch.force(true)
        }
    }

    /**
     * Cria atomicamente um arquivo novo (`CREATE_NEW` + `WRITE`) com permissão restrita ao dono,
     * copia exatamente [byteCount] bytes de [source] a partir da posição `0` (sem alterar
     * `source.position()`) e executa `force(true)` antes de fechar.
     */
    fun writeRestrictedNewFile(path: Path, source: FileChannel, byteCount: Long) {
        require(byteCount >= 0L) { "Tamanho inválido para cópia de segurança." }
        writeRestrictedNewFileWithChannel(path) { outChannel ->
            val buffer = ByteBuffer.allocate(COPY_BUFFER_BYTES)
            var pos = 0L
            while (pos < byteCount) {
                buffer.clear()
                val remaining = byteCount - pos
                if (remaining < buffer.capacity()) {
                    buffer.limit(remaining.toInt())
                }
                val read = source.read(buffer, pos)
                if (read == -1) {
                    throw IOException("Leitura incompleta ao criar cópia de segurança.")
                }
                if (read == 0) continue
                buffer.flip()
                while (buffer.hasRemaining()) {
                    outChannel.write(buffer)
                }
                pos += read
            }
            outChannel.force(true)
        }
    }

    private fun writeRestrictedNewFileWithChannel(path: Path, writeAction: (FileChannel) -> Unit) {
        val views = path.fileSystem.supportedFileAttributeViews()
        val options = EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val current = if ("posix" !in views && "acl" in views) lookupCurrentUser(path.fileSystem) else null
        val channel = when {
            "posix" in views -> {
                val attr = PosixFilePermissions.asFileAttribute(FILE_POSIX_PERMISSIONS)
                try {
                    FileChannel.open(path, options, attr)
                } catch (_: UnsupportedOperationException) {
                    FileChannel.open(path, options)
                }
            }
            "acl" in views && current != null -> {
                val attr = aclFileAttribute(listOf(buildAllowEntry(current, isDirectory = false)))
                try {
                    FileChannel.open(path, options, attr)
                } catch (_: UnsupportedOperationException) {
                    FileChannel.open(path, options)
                }
            }
            else -> FileChannel.open(path, options)
        }
        try {
            channel.use(writeAction)
            if ("posix" !in views && "acl" in views) {
                ensureOwnerIncludedInAcl(path, current, isDirectory = false)
            }
        } catch (e: Throwable) {
            try {
                Files.deleteIfExists(path)
            } catch (cleanupError: Throwable) {
                e.addSuppressed(cleanupError)
            }
            throw e
        }
    }

    private fun ensureOwnerIncludedInAcl(path: Path, current: UserPrincipal?, isDirectory: Boolean) {
        val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return
        try {
            val owner = view.owner ?: return
            if (current != null && owner == current) return
            val entries = buildList {
                add(buildAllowEntry(owner, isDirectory))
                if (current != null && current != owner) {
                    add(buildAllowEntry(current, isDirectory))
                }
            }
            view.acl = entries
        } catch (_: UnsupportedOperationException) {
            // Sistema de arquivos sem suporte a ACL (ex.: FAT32/exFAT).
        }
    }

    private fun lookupCurrentUser(fs: FileSystem): UserPrincipal? {
        val userName = System.getProperty("user.name")?.takeIf { it.isNotBlank() } ?: return null
        return try {
            fs.userPrincipalLookupService.lookupPrincipalByName(userName)
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: UserPrincipalNotFoundException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun buildAllowEntry(principal: UserPrincipal, isDirectory: Boolean): AclEntry {
        val builder = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(principal)
            .setPermissions(OWNER_ACL_PERMISSIONS)
        if (isDirectory) {
            builder.setFlags(DIR_ACL_FLAGS)
        }
        return builder.build()
    }

    private fun aclFileAttribute(entries: List<AclEntry>): FileAttribute<List<AclEntry>> =
        object : FileAttribute<List<AclEntry>> {
            override fun name(): String = "acl:acl"
            override fun value(): List<AclEntry> = entries
        }
}
