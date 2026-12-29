package com.barberflow.licensetool

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.util.EnumSet
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Testes diretos de [VaultFileSecurity]: criação restrita de pastas e arquivos novos em POSIX
 * (`0700`/`0600`) e Windows (ACL owner-only protegida contra herança do pai e herdada pelos filhos),
 * preservação de pastas/arquivos pré-existentes e ancestrais, e tratamento seguro de symlinks e
 * junctions NTFS quebradas.
 */
class VaultFileSecurityTest {
    private val allAclPermissions: Set<AclEntryPermission> =
        EnumSet.allOf(AclEntryPermission::class.java)
    private val dirInheritFlags: Set<AclEntryFlag> =
        EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)

    @Test
    fun createRestrictedDirectory_posixSets0700WithoutChangingExistingOrAncestors() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            Assume.assumeTrue("posix" in views)

            val openPerms = PosixFilePermissions.fromString("rwxr-xr-x")
            val ancestor = Files.createDirectory(root.resolve("ancestral"))
            Files.setPosixFilePermissions(ancestor, openPerms)

            val vaultDir = ancestor.resolve("intermediario").resolve("cofre")
            VaultFileSecurity.createRestrictedDirectory(vaultDir)

            assertTrue(Files.isDirectory(vaultDir))
            assertEquals("rwx------", posixPermissionsOf(vaultDir))
            assertTrue(Files.isDirectory(ancestor.resolve("intermediario")))
            assertEquals(
                "ancestral já existente não pode ter permissão alterada",
                "rwxr-xr-x",
                posixPermissionsOf(ancestor),
            )

            val preExisting = Files.createDirectory(root.resolve("pre-existente"))
            Files.setPosixFilePermissions(preExisting, openPerms)
            VaultFileSecurity.createRestrictedDirectory(preExisting)
            assertEquals(
                "pasta já existente não pode ter permissão alterada",
                "rwxr-xr-x",
                posixPermissionsOf(preExisting),
            )
        }
    }

    @Test
    fun createRestrictedDirectory_windowsAclIsOwnerOnlyProtectedAndInheritedByChildren() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            Assume.assumeTrue(isWindows() && "posix" !in views && "acl" in views)

            val parent = Files.createDirectory(root.resolve("pai-aberto"))
            grantEveryoneRead(parent)
            val parentAllowed = allowedPrincipals(parent)
            assertTrue(
                "controle: o pai deve possuir ACE extra herdável antes da criação",
                aclViewOf(parent).acl.any { it.principal() !in parentAllowed },
            )

            val vaultDir = parent.resolve("cofre")
            VaultFileSecurity.createRestrictedDirectory(vaultDir)

            assertWindowsRestrictedDirectory(vaultDir)

            // Alterar a ACL do pai depois da criação não pode propagar para o cofre (DACL protegida).
            val parent2 = Files.createDirectory(root.resolve("pai-pos-criacao"))
            val vaultDir2 = parent2.resolve("cofre-protegido")
            VaultFileSecurity.createRestrictedDirectory(vaultDir2)
            grantEveryoneRead(parent2)
            val parent2Allowed = allowedPrincipals(parent2)
            assertTrue(
                "controle: o pai deve possuir ACE extra após icacls",
                aclViewOf(parent2).acl.any { it.principal() !in parent2Allowed },
            )
            assertWindowsRestrictedDirectory(vaultDir2)

            // Arquivo e subpasta criados dentro do cofre sem attr devem herdar somente owner/usuário corrente.
            val childFile = vaultDir.resolve("filho.txt")
            Files.writeString(childFile, "conteudo", Charsets.UTF_8)
            val childFileView = aclViewOf(childFile)
            val childFileAllowed = allowedPrincipals(childFile)
            assertTrue("ACL do arquivo filho não pode estar vazia", childFileView.acl.isNotEmpty())
            assertTrue(
                "arquivo filho deve herdar apenas owner/usuário corrente: ${childFileView.acl}",
                childFileView.acl.all {
                    it.type() == AclEntryType.ALLOW &&
                        it.principal() in childFileAllowed &&
                        AclEntryPermission.DELETE in it.permissions()
                },
            )

            val childDir = Files.createDirectory(vaultDir.resolve("subpasta"))
            assertWindowsRestrictedDirectory(childDir)
        }
    }

    @Test
    fun createRestrictedDirectory_windowsDoesNotAlterExistingDirectoryOrAncestorsAcl() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            Assume.assumeTrue(isWindows() && "posix" !in views && "acl" in views)

            val ancestor = Files.createDirectory(root.resolve("ancestral-aberto"))
            grantEveryoneRead(ancestor)
            val ancestorAclBefore = aclViewOf(ancestor).acl.toList()
            val ancestorAllowed = allowedPrincipals(ancestor)
            assertTrue(ancestorAclBefore.any { it.principal() !in ancestorAllowed })

            val vaultDir = ancestor.resolve("meio").resolve("cofre")
            VaultFileSecurity.createRestrictedDirectory(vaultDir)

            assertWindowsRestrictedDirectory(vaultDir)
            assertEquals(
                "ancestral já existente não pode ter sua ACL alterada",
                ancestorAclBefore,
                aclViewOf(ancestor).acl,
            )

            val existing = Files.createDirectory(ancestor.resolve("ja-existe"))
            val existingAclBefore = aclViewOf(existing).acl.toList()
            assertTrue(existingAclBefore.any { it.principal() !in allowedPrincipals(existing) })

            VaultFileSecurity.createRestrictedDirectory(existing)
            assertEquals(
                "pasta já existente não pode ter sua ACL alterada",
                existingAclBefore,
                aclViewOf(existing).acl,
            )
        }
    }

    @Test
    fun createRestrictedDirectory_handlesRelativeNormalizedPathAndIsIdempotent() {
        withTempDir { root ->
            val unnormalized = root.resolve("inexistente").resolve("..").resolve("cofre-norm")
            VaultFileSecurity.createRestrictedDirectory(unnormalized)

            val normalized = root.resolve("cofre-norm")
            assertTrue(Files.isDirectory(normalized))
            assertFalse(
                "segmento redundante descartado por normalize() não deve ser criado",
                Files.exists(root.resolve("inexistente"), LinkOption.NOFOLLOW_LINKS),
            )
            assertRestrictedDirectoryIfSupported(normalized)

            val sentinel = normalized.resolve("sentinel.txt")
            Files.writeString(sentinel, "preservar", Charsets.UTF_8)

            // Segunda chamada deve ser idempotente e preservar arquivos existentes dentro da pasta.
            VaultFileSecurity.createRestrictedDirectory(normalized)
            assertTrue(Files.isDirectory(normalized))
            assertEquals("preservar", Files.readString(sentinel, Charsets.UTF_8))
            assertRestrictedDirectoryIfSupported(normalized)
        }
    }

    @Test
    fun createRestrictedDirectory_refusesExistingRegularFileAndFileAncestorWithoutDeleting() {
        withTempDir { root ->
            val existingFile = root.resolve("arquivo.txt")
            Files.writeString(existingFile, "preservar-me", Charsets.UTF_8)

            assertThrows(FileAlreadyExistsException::class.java) {
                VaultFileSecurity.createRestrictedDirectory(existingFile)
            }
            assertTrue(Files.isRegularFile(existingFile))
            assertEquals("preservar-me", Files.readString(existingFile, Charsets.UTF_8))

            // Quando um ancestral é um arquivo regular, deve falhar sem apagar nem alterar o arquivo.
            assertThrows(FileSystemException::class.java) {
                VaultFileSecurity.createRestrictedDirectory(existingFile.resolve("sub").resolve("cofre"))
            }
            assertTrue(Files.isRegularFile(existingFile))
            assertEquals("preservar-me", Files.readString(existingFile, Charsets.UTF_8))
        }
    }

    @Test
    fun createRestrictedDirectory_danglingSymlinkFailsWithoutDeletingLink() {
        withTempDir { root ->
            val target = root.resolve("alvo-inexistente")
            val link = root.resolve("link-quebrado")
            Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(link, target))
            try {
                assertFalse(Files.exists(link))
                assertTrue(Files.exists(link, LinkOption.NOFOLLOW_LINKS))

                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(link)
                }

                assertTrue(Files.isSymbolicLink(link))
                assertTrue(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
                assertFalse("alvo do symlink quebrado não pode ser criado", Files.exists(target))
            } finally {
                Files.deleteIfExists(link)
            }
        }
    }

    @Test
    fun createRestrictedDirectory_restrictsEveryNewlyCreatedIntermediateSegment() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            Assume.assumeTrue("posix" in views || (isWindows() && "acl" in views))

            val base = Files.createDirectory(root.resolve("base-aberta"))
            val posixBefore = if ("posix" in views) {
                Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwxr-xr-x"))
                posixPermissionsOf(base)
            } else {
                null
            }
            val aclBefore = if ("posix" !in views && isWindows() && "acl" in views) {
                grantEveryoneRead(base)
                aclViewOf(base).acl.toList()
            } else {
                null
            }

            val level1 = base.resolve("nivel1")
            val level2 = level1.resolve("nivel2")
            val vaultDir = level2.resolve("cofre")
            VaultFileSecurity.createRestrictedDirectory(vaultDir)

            assertRestrictedDirectoryIfSupported(level1)
            assertRestrictedDirectoryIfSupported(level2)
            assertRestrictedDirectoryIfSupported(vaultDir)
            if (posixBefore != null) {
                assertEquals("base pré-existente não pode mudar permissão", posixBefore, posixPermissionsOf(base))
            }
            if (aclBefore != null) {
                assertEquals("base pré-existente não pode mudar ACL", aclBefore, aclViewOf(base).acl)
            }
        }
    }

    @Test
    fun createRestrictedDirectory_symlinkToExistingDirRefusesWithoutModifyingTarget() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            val target = Files.createDirectory(root.resolve("alvo-real"))
            val posixBefore = if ("posix" in views) {
                val open = PosixFilePermissions.fromString("rwxr-xr-x")
                Files.setPosixFilePermissions(target, open)
                posixPermissionsOf(target)
            } else {
                null
            }
            val aclBefore = if (isWindows() && "posix" !in views && "acl" in views) {
                grantEveryoneRead(target)
                aclViewOf(target).acl.toList()
            } else {
                null
            }

            val link = root.resolve("link-para-dir")
            Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(link, target))
            try {
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(link)
                }

                assertTrue(Files.isSymbolicLink(link))
                assertTrue(Files.isDirectory(target))
                if (posixBefore != null) {
                    assertEquals(posixBefore, posixPermissionsOf(target))
                }
                if (aclBefore != null) {
                    assertEquals(aclBefore, aclViewOf(target).acl)
                }
            } finally {
                Files.deleteIfExists(link)
            }
        }
    }

    @Test
    fun createRestrictedDirectory_symlinkAncestorToExistingDirRefusesWithoutModifyingTarget() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            val target = Files.createDirectory(root.resolve("alvo-ancestral"))
            val posixBefore = if ("posix" in views) {
                val open = PosixFilePermissions.fromString("rwxr-xr-x")
                Files.setPosixFilePermissions(target, open)
                posixPermissionsOf(target)
            } else {
                null
            }
            val aclBefore = if (isWindows() && "posix" !in views && "acl" in views) {
                grantEveryoneRead(target)
                aclViewOf(target).acl.toList()
            } else {
                null
            }

            val link = root.resolve("link-ancestral")
            Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(link, target))
            try {
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(link.resolve("cofre"))
                }
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(link.resolve("meio").resolve("cofre"))
                }

                assertTrue(Files.isSymbolicLink(link))
                assertFalse(Files.exists(target.resolve("cofre"), LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(target.resolve("meio"), LinkOption.NOFOLLOW_LINKS))
                if (posixBefore != null) {
                    assertEquals(posixBefore, posixPermissionsOf(target))
                }
                if (aclBefore != null) {
                    assertEquals(aclBefore, aclViewOf(target).acl)
                }
            } finally {
                Files.deleteIfExists(link)
            }
        }
    }

    @Test
    fun createRestrictedDirectory_windowsJunctionToExistingDirAndAncestorRefuseWithoutModifyingTarget() {
        Assume.assumeTrue(isWindows())
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            val target = Files.createDirectory(root.resolve("alvo-junction-viva"))
            val aclBefore = if ("posix" !in views && "acl" in views) {
                grantEveryoneRead(target)
                aclViewOf(target).acl.toList()
            } else {
                null
            }
            val junction = root.resolve("junction-viva")
            createNtfsJunction(junction, target)
            try {
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(junction)
                }
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(junction.resolve("cofre"))
                }
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(junction.resolve("meio").resolve("cofre"))
                }

                assertTrue(
                    "junction viva não pode ser apagada",
                    Files.exists(junction, LinkOption.NOFOLLOW_LINKS),
                )
                assertFalse(Files.exists(target.resolve("cofre"), LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(target.resolve("meio"), LinkOption.NOFOLLOW_LINKS))
                if (aclBefore != null) {
                    assertEquals("ACL do alvo não pode mudar", aclBefore, aclViewOf(target).acl)
                }
            } finally {
                Files.deleteIfExists(junction)
            }
        }
    }

    @Test
    fun createRestrictedDirectory_windowsDanglingJunctionFailsWithoutDeletingJunction() {
        Assume.assumeTrue(isWindows())
        withTempDir { root ->
            val target = Files.createDirectory(root.resolve("alvo-junction"))
            val junction = root.resolve("junction-quebrada")
            createNtfsJunction(junction, target)
            try {
                Files.delete(target)
                assertFalse(Files.exists(junction))
                assertTrue(Files.exists(junction, LinkOption.NOFOLLOW_LINKS))

                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.createRestrictedDirectory(junction)
                }

                assertTrue(
                    "junction quebrada não pode ser apagada em caso de erro",
                    Files.exists(junction, LinkOption.NOFOLLOW_LINKS),
                )
                assertFalse(Files.exists(target))
            } finally {
                Files.deleteIfExists(junction)
            }
        }
    }

    @Test
    fun writeRestrictedNewFile_posixSets0600AndWritesExactBytes() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            Assume.assumeTrue("posix" in views)

            val openDir = Files.createDirectory(root.resolve("pai-0755"))
            Files.setPosixFilePermissions(openDir, PosixFilePermissions.fromString("rwxr-xr-x"))
            val file = openDir.resolve("chave-venda.pk8")
            val payload = byteArrayOf(0x00, 0x30, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0x0A)

            VaultFileSecurity.writeRestrictedNewFile(file, payload)

            assertArrayEquals(payload, Files.readAllBytes(file))
            assertEquals("rw-------", posixPermissionsOf(file))
            assertEquals("rwxr-xr-x", posixPermissionsOf(openDir))
        }
    }

    @Test
    fun writeRestrictedNewFile_windowsAclIsOwnerOnlyProtectedAndContainsDelete() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            Assume.assumeTrue(isWindows() && "posix" !in views && "acl" in views)

            val parent = Files.createDirectory(root.resolve("pai-aberto"))
            grantEveryoneRead(parent)
            val file = parent.resolve("chave-venda.pk8")
            val payload = byteArrayOf(0x00, 0x30, 0x7F, 0x80.toByte(), 0xFF.toByte())

            VaultFileSecurity.writeRestrictedNewFile(file, payload)

            assertArrayEquals(payload, Files.readAllBytes(file))
            assertWindowsRestrictedFile(file)

            // Alteração posterior na ACL do pai não pode vazar para o arquivo (DACL protegida).
            val parent2 = Files.createDirectory(root.resolve("pai-pos-arquivo"))
            val file2 = parent2.resolve("chave-protegida.pk8")
            VaultFileSecurity.writeRestrictedNewFile(file2, payload)
            grantEveryoneRead(parent2)
            val parent2Allowed = allowedPrincipals(parent2)
            assertTrue(
                "controle: o pai deve possuir ACE extra após icacls",
                aclViewOf(parent2).acl.any { it.principal() !in parent2Allowed },
            )
            assertArrayEquals(payload, Files.readAllBytes(file2))
            assertWindowsRestrictedFile(file2)
        }
    }

    @Test
    fun writeRestrictedNewFile_writesEmptyAndLargeMultiChunkBytes() {
        withTempDir { root ->
            val emptyFile = root.resolve("vazio.bin")
            VaultFileSecurity.writeRestrictedNewFile(emptyFile, ByteArray(0))
            assertTrue(Files.isRegularFile(emptyFile))
            assertEquals(0L, Files.size(emptyFile))
            assertArrayEquals(ByteArray(0), Files.readAllBytes(emptyFile))
            assertRestrictedFileIfSupported(emptyFile)

            val largePayload = ByteArray(128 * 1024) { idx -> (idx * 31 + 7).toByte() }
            val largeFile = root.resolve("grande.bin")
            VaultFileSecurity.writeRestrictedNewFile(largeFile, largePayload)
            assertArrayEquals(largePayload, Files.readAllBytes(largeFile))
            assertRestrictedFileIfSupported(largeFile)
        }
    }

    @Test
    fun writeRestrictedNewFile_refusesExistingFileAndPreservesOriginalBytesAndPermissions() {
        withTempDir { root ->
            val views = root.fileSystem.supportedFileAttributeViews()
            val parent = Files.createDirectory(root.resolve("pai"))
            val existing = parent.resolve("existente.pk8")
            val originalBytes = "chave-original-intacta".toByteArray(Charsets.UTF_8)
            Files.write(existing, originalBytes)

            val posixBefore = if ("posix" in views) {
                val open = PosixFilePermissions.fromString("rw-r--r--")
                Files.setPosixFilePermissions(existing, open)
                posixPermissionsOf(existing)
            } else {
                null
            }
            val aclBefore = if (isWindows() && "posix" !in views && "acl" in views) {
                grantEveryoneRead(parent)
                aclViewOf(existing).acl.toList()
            } else {
                null
            }

            assertThrows(FileAlreadyExistsException::class.java) {
                VaultFileSecurity.writeRestrictedNewFile(existing, "sobrescrita".toByteArray(Charsets.UTF_8))
            }

            assertArrayEquals(originalBytes, Files.readAllBytes(existing))
            if (posixBefore != null) {
                assertEquals(posixBefore, posixPermissionsOf(existing))
            }
            if (aclBefore != null) {
                assertEquals(aclBefore, aclViewOf(existing).acl)
            }
        }
    }

    @Test
    fun writeRestrictedNewFile_refusesExistingDirectoryAndMissingParent() {
        withTempDir { root ->
            val existingDir = Files.createDirectory(root.resolve("ja-e-pasta"))
            val sentinel = existingDir.resolve("sentinel.txt")
            Files.writeString(sentinel, "fica", Charsets.UTF_8)

            val dirError = assertThrows(FileSystemException::class.java) {
                VaultFileSecurity.writeRestrictedNewFile(existingDir, "x".toByteArray(Charsets.UTF_8))
            }
            assertTrue(
                "esperava FileAlreadyExistsException ou AccessDeniedException, veio ${dirError::class.java.name}",
                dirError is FileAlreadyExistsException || dirError is AccessDeniedException,
            )
            assertTrue(Files.isDirectory(existingDir))
            assertEquals("fica", Files.readString(sentinel, Charsets.UTF_8))

            val missingParent = root.resolve("nao-existe")
            assertThrows(NoSuchFileException::class.java) {
                VaultFileSecurity.writeRestrictedNewFile(
                    missingParent.resolve("chave.pk8"),
                    "x".toByteArray(Charsets.UTF_8),
                )
            }
            assertFalse("não deve criar pasta pai ausente", Files.exists(missingParent))
        }
    }

    @Test
    fun writeRestrictedNewFile_refusesSymlinkToFileAndDanglingSymlink() {
        withTempDir { root ->
            val realFile = root.resolve("real.pk8")
            val realBytes = "bytes-reais".toByteArray(Charsets.UTF_8)
            Files.write(realFile, realBytes)

            val linkToFile = root.resolve("link-arquivo.pk8")
            val danglingLink = root.resolve("link-quebrado.pk8")
            val missingTarget = root.resolve("alvo-que-nao-existe.pk8")
            Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(linkToFile, realFile))
            try {
                assertThrows(FileAlreadyExistsException::class.java) {
                    VaultFileSecurity.writeRestrictedNewFile(linkToFile, "ataque".toByteArray(Charsets.UTF_8))
                }
                assertTrue(Files.isSymbolicLink(linkToFile))
                assertArrayEquals(realBytes, Files.readAllBytes(realFile))

                Assume.assumeTrue("Ambiente não permite criar symlink", tryCreateSymbolicLink(danglingLink, missingTarget))
                try {
                    assertThrows(FileAlreadyExistsException::class.java) {
                        VaultFileSecurity.writeRestrictedNewFile(danglingLink, "ataque".toByteArray(Charsets.UTF_8))
                    }
                    assertTrue(Files.isSymbolicLink(danglingLink))
                    assertTrue(Files.exists(danglingLink, LinkOption.NOFOLLOW_LINKS))
                    assertFalse("não pode criar alvo de symlink quebrado", Files.exists(missingTarget))
                } finally {
                    Files.deleteIfExists(danglingLink)
                }
            } finally {
                Files.deleteIfExists(linkToFile)
            }
        }
    }

    @Test
    fun writeRestrictedNewFile_windowsDanglingJunctionFailsWithoutDeletingJunction() {
        Assume.assumeTrue(isWindows())
        withTempDir { root ->
            val target = Files.createDirectory(root.resolve("alvo-junction-arq"))
            val junction = root.resolve("junction-quebrada-arq")
            createNtfsJunction(junction, target)
            try {
                Files.delete(target)
                assertFalse(Files.exists(junction))
                assertTrue(Files.exists(junction, LinkOption.NOFOLLOW_LINKS))

                val ex = assertThrows(FileSystemException::class.java) {
                    VaultFileSecurity.writeRestrictedNewFile(junction, "ataque".toByteArray(Charsets.UTF_8))
                }
                assertTrue(
                    "esperava AccessDeniedException ou FileAlreadyExistsException, veio ${ex::class.java.name}",
                    ex is AccessDeniedException || ex is FileAlreadyExistsException,
                )
                assertTrue(
                    "junction quebrada não pode ser apagada em caso de erro",
                    Files.exists(junction, LinkOption.NOFOLLOW_LINKS),
                )
                assertFalse(Files.exists(target))
            } finally {
                Files.deleteIfExists(junction)
            }
        }
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").startsWith("Windows")

    private fun withTempDir(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("vault-file-security-test-")
        try {
            block(root)
        } finally {
            deleteTreeNoFollow(root)
        }
    }

    private fun deleteTreeNoFollow(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return
        }
        // Não descer em symlinks nem junctions NTFS (isOther == true no Windows).
        if (attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther) {
            try {
                Files.newDirectoryStream(path).use { stream ->
                    for (child in stream) {
                        deleteTreeNoFollow(child)
                    }
                }
            } catch (_: IOException) {
                // Tenta apagar o próprio diretório mesmo se a listagem falhar.
            }
        }
        try {
            Files.deleteIfExists(path)
        } catch (_: IOException) {
            // Limpeza melhor-esforço sem mascarar falha original do teste.
        }
    }

    private fun posixPermissionsOf(path: Path): String {
        val perms = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
            ?.readAttributes()
            ?.permissions()
            ?: error("PosixFileAttributeView indisponível para $path")
        return PosixFilePermissions.toString(perms)
    }

    private fun aclViewOf(path: Path): AclFileAttributeView =
        Files.getFileAttributeView(path, AclFileAttributeView::class.java)
            ?: error("AclFileAttributeView indisponível para $path")

    private fun allowedPrincipals(path: Path): Set<UserPrincipal> {
        val view = aclViewOf(path)
        val currentUser = System.getProperty("user.name")?.takeIf { it.isNotBlank() }?.let { userName ->
            try {
                path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(userName)
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: UserPrincipalNotFoundException) {
                null
            } catch (_: IOException) {
                null
            }
        }
        return setOfNotNull(view.owner, currentUser)
    }

    private fun assertRestrictedDirectoryIfSupported(dir: Path) {
        val views = dir.fileSystem.supportedFileAttributeViews()
        when {
            "posix" in views -> assertEquals("rwx------", posixPermissionsOf(dir))
            isWindows() && "acl" in views -> assertWindowsRestrictedDirectory(dir)
        }
    }

    private fun assertRestrictedFileIfSupported(file: Path) {
        val views = file.fileSystem.supportedFileAttributeViews()
        when {
            "posix" in views -> assertEquals("rw-------", posixPermissionsOf(file))
            isWindows() && "acl" in views -> assertWindowsRestrictedFile(file)
        }
    }

    private fun assertWindowsRestrictedDirectory(dir: Path) {
        val acl = aclViewOf(dir).acl
        val allowed = allowedPrincipals(dir)
        assertTrue("ACL da pasta não pode ficar vazia", acl.isNotEmpty())
        assertTrue(
            "ACL da pasta deve permitir somente owner/usuário corrente: $acl",
            acl.all {
                it.type() == AclEntryType.ALLOW &&
                    it.principal() in allowed &&
                    it.permissions().containsAll(allAclPermissions) &&
                    it.flags().containsAll(dirInheritFlags)
            },
        )
    }

    private fun assertWindowsRestrictedFile(file: Path) {
        val acl = aclViewOf(file).acl
        val allowed = allowedPrincipals(file)
        assertTrue("ACL do arquivo não pode ficar vazia", acl.isNotEmpty())
        assertTrue(
            "ACL do arquivo deve permitir somente owner/usuário corrente com DELETE: $acl",
            acl.all {
                it.type() == AclEntryType.ALLOW &&
                    it.principal() in allowed &&
                    it.permissions().containsAll(allAclPermissions)
            },
        )
    }

    private fun grantEveryoneRead(dir: Path) {
        // SID universal S-1-1-0 (Everyone/Todos): funciona independente do idioma do Windows.
        val process = ProcessBuilder("icacls", dir.toString(), "/grant", "*S-1-1-0:(OI)(CI)(R)")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        val exit = process.waitFor()
        assertEquals("icacls falhou em $dir: $output", 0, exit)
    }

    private fun createNtfsJunction(junction: Path, target: Path) {
        val process = ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        val exit = process.waitFor()
        assertEquals("mklink /J falhou ($junction -> $target): $output", 0, exit)
    }

    private fun tryCreateSymbolicLink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: FileSystemException) {
        false
    }
}
