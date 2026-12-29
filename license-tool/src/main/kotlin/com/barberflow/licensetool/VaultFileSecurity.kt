package com.barberflow.licensetool

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystem
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.util.EnumSet

internal sealed class RegularFileOpenResult {
    data class Opened(val channel: SeekableByteChannel) : RegularFileOpenResult()
    object Missing : RegularFileOpenResult()
    object SymbolicLink : RegularFileOpenResult()
    object NotRegular : RegularFileOpenResult()
    object TooLarge : RegularFileOpenResult()
    object Unreadable : RegularFileOpenResult()
}

internal sealed class RegularFileReadResult {
    data class Ok(val bytes: ByteArray) : RegularFileReadResult()
    object Missing : RegularFileReadResult()
    object SymbolicLink : RegularFileReadResult()
    object NotRegular : RegularFileReadResult()
    object TooLarge : RegularFileReadResult()
    object Unreadable : RegularFileReadResult()
}

/**
 * Criação segura de pasta nova e arquivo novo de chave privada do cofre, e leitura segura sem
 * seguir links simbólicos.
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
        val existingAttrs = readAttributesNoFollowOrNull(normalized)
        if (existingAttrs != null) {
            if (!isRealDirectory(existingAttrs)) {
                throw FileAlreadyExistsException(normalized.toString())
            }
            return
        }

        // Sobe apenas até o ancestral existente mais profundo para não alterar permissões de
        // pastas pré-existentes nem falhar em symlinks de sistema acima dele (ex.: /var -> /private/var).
        val missingSegments = mutableListOf(normalized)
        var current: Path? = normalized.parent
        var baseAttrs: BasicFileAttributes? = null
        while (current != null) {
            val attrs = readAttributesNoFollowOrNull(current)
            if (attrs != null) {
                baseAttrs = attrs
                break
            }
            missingSegments.add(current)
            current = current.parent
        }

        val base = current ?: throw FileSystemException(normalized.toString())
        val resolvedBaseAttrs = baseAttrs ?: throw FileSystemException(normalized.toString())
        if (!isRealDirectory(resolvedBaseAttrs)) {
            throw FileAlreadyExistsException(base.toString())
        }

        val views = normalized.fileSystem.supportedFileAttributeViews()
        val currentUser = if ("posix" !in views && "acl" in views) {
            lookupCurrentUser(normalized.fileSystem)
        } else {
            null
        }
        val createdByThisCall = mutableListOf<Path>()
        try {
            for (segment in missingSegments.asReversed()) {
                if (createSingleRestrictedDirectory(segment, views, currentUser)) {
                    createdByThisCall.add(segment)
                }
            }
        } catch (e: Throwable) {
            for (created in createdByThisCall.asReversed()) {
                try {
                    Files.deleteIfExists(created)
                } catch (cleanupError: Throwable) {
                    e.addSuppressed(cleanupError)
                }
            }
            throw e
        }
    }

    private fun readAttributesNoFollowOrNull(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun isRealDirectory(attrs: BasicFileAttributes): Boolean =
        attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther

    private fun createSingleRestrictedDirectory(
        segment: Path,
        views: Set<String>,
        currentUser: UserPrincipal?,
    ): Boolean {
        var created = false
        try {
            when {
                "posix" in views -> {
                    val attr = PosixFilePermissions.asFileAttribute(DIR_POSIX_PERMISSIONS)
                    try {
                        Files.createDirectory(segment, attr)
                    } catch (_: UnsupportedOperationException) {
                        Files.createDirectory(segment)
                    }
                    created = true
                }
                "acl" in views -> {
                    if (currentUser != null) {
                        val attr = aclFileAttribute(listOf(buildAllowEntry(currentUser, isDirectory = true)))
                        try {
                            Files.createDirectory(segment, attr)
                        } catch (_: UnsupportedOperationException) {
                            Files.createDirectory(segment)
                        }
                    } else {
                        Files.createDirectory(segment)
                    }
                    created = true
                    ensureOwnerIncludedInAcl(segment, currentUser, isDirectory = true)
                }
                else -> {
                    Files.createDirectory(segment)
                    created = true
                }
            }
            return true
        } catch (exists: FileAlreadyExistsException) {
            val existing = readAttributesNoFollowOrNull(segment)
            if (existing == null || !isRealDirectory(existing)) {
                throw exists
            }
            return false
        } catch (e: Throwable) {
            if (created) {
                try {
                    Files.deleteIfExists(segment)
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

    /**
     * Abre um arquivo regular existente sem seguir links simbólicos e recusando tipos não regulares
     * (diretório, junction NTFS, FIFO/device) ou tamanho acima de [maxBytes].
     *
     * Em POSIX/Linux, [LinkOption.NOFOLLOW_LINKS] envia `O_NOFOLLOW` ao `open()` (atômico).
     * Em Windows NTFS, o `WindowsChannelFactory` usa `FILE_FLAG_OPEN_REPARSE_POINT` e este
     * método faz reconferência explícita via `safeIsSymbolicLink(path)` após a abertura.
     */
    fun openRegularFileNoFollow(path: Path, maxBytes: Long): RegularFileOpenResult {
        require(maxBytes >= 0L) { "Limite de leitura inválido." }
        val attrs = try {
            if (Files.isSymbolicLink(path)) return RegularFileOpenResult.SymbolicLink
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return RegularFileOpenResult.Missing
        } catch (_: Exception) {
            return if (safeIsSymbolicLink(path)) {
                RegularFileOpenResult.SymbolicLink
            } else {
                RegularFileOpenResult.Unreadable
            }
        }
        if (attrs.isSymbolicLink) return RegularFileOpenResult.SymbolicLink
        if (!attrs.isRegularFile) return RegularFileOpenResult.NotRegular
        if (attrs.size() > maxBytes) return RegularFileOpenResult.TooLarge

        val channel = try {
            Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return RegularFileOpenResult.Missing
        } catch (_: Exception) {
            return if (safeIsSymbolicLink(path)) {
                RegularFileOpenResult.SymbolicLink
            } else {
                RegularFileOpenResult.Unreadable
            }
        }

        return try {
            when {
                safeIsSymbolicLink(path) -> {
                    closeQuietly(channel)
                    RegularFileOpenResult.SymbolicLink
                }
                channel.size() > maxBytes -> {
                    closeQuietly(channel)
                    RegularFileOpenResult.TooLarge
                }
                else -> RegularFileOpenResult.Opened(channel)
            }
        } catch (_: Exception) {
            closeQuietly(channel)
            if (safeIsSymbolicLink(path)) {
                RegularFileOpenResult.SymbolicLink
            } else {
                RegularFileOpenResult.Unreadable
            }
        } catch (t: Throwable) {
            closeQuietly(channel, t)
            throw t
        }
    }

    /**
     * Lê até [maxBytes] bytes de um arquivo regular existente sem seguir links simbólicos,
     * zerando o buffer temporário ao terminar (inclusive em erro ou estouro de tamanho).
     */
    fun readRegularFileBytesNoFollow(path: Path, maxBytes: Long): RegularFileReadResult {
        require(maxBytes in 0L until Int.MAX_VALUE.toLong()) { "Limite de leitura inválido." }
        return when (val opened = openRegularFileNoFollow(path, maxBytes)) {
            RegularFileOpenResult.Missing -> RegularFileReadResult.Missing
            RegularFileOpenResult.SymbolicLink -> RegularFileReadResult.SymbolicLink
            RegularFileOpenResult.NotRegular -> RegularFileReadResult.NotRegular
            RegularFileOpenResult.TooLarge -> RegularFileReadResult.TooLarge
            RegularFileOpenResult.Unreadable -> RegularFileReadResult.Unreadable
            is RegularFileOpenResult.Opened -> {
                try {
                    opened.channel.use { channel ->
                        val scratch = ByteArray(maxBytes.toInt() + 1)
                        try {
                            val buffer = ByteBuffer.wrap(scratch)
                            while (buffer.hasRemaining()) {
                                val read = channel.read(buffer)
                                if (read == -1) break
                            }
                            val totalRead = buffer.position()
                            if (totalRead > maxBytes.toInt()) {
                                RegularFileReadResult.TooLarge
                            } else {
                                RegularFileReadResult.Ok(scratch.copyOf(totalRead))
                            }
                        } finally {
                            scratch.fill(0.toByte())
                        }
                    }
                } catch (_: Exception) {
                    if (safeIsSymbolicLink(path)) {
                        RegularFileReadResult.SymbolicLink
                    } else {
                        RegularFileReadResult.Unreadable
                    }
                }
            }
        }
    }

    private fun safeIsSymbolicLink(path: Path): Boolean = try {
        Files.isSymbolicLink(path)
    } catch (_: Exception) {
        false
    }

    private fun closeQuietly(channel: SeekableByteChannel, primary: Throwable? = null) {
        try {
            channel.close()
        } catch (closeError: VirtualMachineError) {
            if (primary != null) {
                primary.addSuppressed(closeError)
            } else {
                throw closeError
            }
        } catch (closeError: Throwable) {
            primary?.addSuppressed(closeError)
        }
    }

    private fun aclFileAttribute(entries: List<AclEntry>): FileAttribute<List<AclEntry>> =
        object : FileAttribute<List<AclEntry>> {
            override fun name(): String = "acl:acl"
            override fun value(): List<AclEntry> = entries
        }
}
