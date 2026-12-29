package com.barberflow.licensetool

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.SignatureException
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Cofre local da chave de assinatura de manifestos de atualização dentro do app.
 *
 * Usa o mesmo diretório e abordagem do [KeyVault] de licenças, gravando o par em arquivos separados
 * (`chave-atualizacao.pk8` e `chave-atualizacao.pub`). A chave privada nunca é impressa nem exposta em erros.
 */
class UpdateKeyVault internal constructor(
    private val dir: File,
    private val publicKeyWriter: (Path, String) -> Unit,
) {
    constructor(dir: File) : this(
        dir = dir,
        publicKeyWriter = { path, content ->
            Files.writeString(
                path,
                content,
                Charsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
        },
    )

    private val privateKeyFile = File(dir, PRIVATE_KEY_FILE)
    private val publicKeyFile = File(dir, PUBLIC_KEY_FILE)

    /**
     * Gera um par EC P-256, grava a chave privada em PKCS#8 (`chave-atualizacao.pk8`) e a pública
     * em X.509 SPKI Base64 em uma linha (`chave-atualizacao.pub`), devolvendo somente a chave pública.
     *
     * Lança [IllegalStateException] se qualquer um dos dois arquivos já existir (nunca sobrescreve).
     * Se a escrita de `chave-atualizacao.pub` falhar após gravar `chave-atualizacao.pk8`, apaga a
     * `.pk8` recém-criada para não deixar o par pela metade.
     */
    fun create(): String {
        if (Files.exists(privateKeyFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(publicKeyFile.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IllegalStateException(
                "Já existe uma chave de atualização nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
        }

        VaultFileSecurity.createRestrictedDirectory(dir.toPath())

        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        val publicBase64 = Base64.getEncoder().encodeToString(pair.public.encoded)
        val privateBytes = pair.private.encoded
        try {
            VaultFileSecurity.writeRestrictedNewFile(privateKeyFile.toPath(), privateBytes)
        } catch (_: FileAlreadyExistsException) {
            throw IllegalStateException(
                "Já existe uma chave de atualização nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
        } finally {
            privateBytes.fill(0.toByte())
        }

        try {
            publicKeyWriter(publicKeyFile.toPath(), publicBase64)
        } catch (_: FileAlreadyExistsException) {
            val exists = IllegalStateException(
                "Já existe uma chave de atualização nesta pasta (${dir.absolutePath}). Por segurança, nada foi substituído.",
            )
            try {
                Files.deleteIfExists(privateKeyFile.toPath())
            } catch (cleanupError: Throwable) {
                exists.addSuppressed(cleanupError)
            }
            throw exists
        } catch (e: Throwable) {
            try {
                Files.deleteIfExists(privateKeyFile.toPath())
            } catch (cleanupError: Throwable) {
                e.addSuppressed(cleanupError)
            }
            throw e
        }

        return publicBase64
    }

    /** Carrega e valida a chave privada EC P-256 de `chave-atualizacao.pk8`. */
    fun loadPrivateKey(): ECPrivateKey {
        val privateKeyPath = privateKeyFile.toPath()
        val privateBytes = when (
            val result = VaultFileSecurity.readRegularFileBytesNoFollow(privateKeyPath, MAX_PRIVATE_KEY_FILE_BYTES)
        ) {
            is RegularFileReadResult.Ok -> result.bytes
            RegularFileReadResult.Missing -> throw IllegalStateException(
                "A chave de atualização ($PRIVATE_KEY_FILE) não foi encontrada em ${dir.absolutePath}. " +
                    "Rode 'atualizacao-chaves' ou copie para essa pasta a cópia de segurança (pen drive) " +
                    "da pasta SalaoEmDia-Licencas.",
            )
            RegularFileReadResult.SymbolicLink -> throw IllegalStateException(
                "O arquivo $PRIVATE_KEY_FILE não pode ser um link simbólico.",
            )
            RegularFileReadResult.NotRegular,
            RegularFileReadResult.TooLarge,
            RegularFileReadResult.Unreadable,
            -> throw IllegalStateException("Não foi possível ler a chave de atualização em ${dir.absolutePath}.")
        }
        val privateKey = try {
            if (privateBytes.isEmpty()) {
                throw IllegalStateException("Não foi possível ler a chave de atualização em ${dir.absolutePath}.")
            }
            val generated = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateBytes))
            generated as? ECPrivateKey
                ?: throw IllegalStateException("O arquivo $PRIVATE_KEY_FILE não contém uma chave EC válida.")
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: Exception) {
            throw IllegalStateException("Não foi possível ler a chave de atualização em ${dir.absolutePath}.")
        } finally {
            privateBytes.fill(0.toByte())
        }

        requireP256(privateKey.params)
        return privateKey
    }

    /**
     * Carrega e valida a chave pública EC P-256 de `chave-atualizacao.pub`,
     * conferindo criptograficamente que ela forma par com `chave-atualizacao.pk8`.
     */
    fun loadPublicKey(): ECPublicKey = loadPublicKey(loadPrivateKey())

    /**
     * Carrega e valida `chave-atualizacao.pub`, conferindo via desafio assinado que ela forma par
     * com a chave privada informada.
     */
    fun loadPublicKey(privateKey: ECPrivateKey): ECPublicKey {
        requireP256(privateKey.params)
        val publicKeyPath = publicKeyFile.toPath()
        val publicBytes = when (
            val result = VaultFileSecurity.readRegularFileBytesNoFollow(publicKeyPath, MAX_PUBLIC_KEY_FILE_BYTES)
        ) {
            is RegularFileReadResult.Ok -> result.bytes
            RegularFileReadResult.Missing -> throw IllegalStateException(
                "A chave pública de atualização ($PUBLIC_KEY_FILE) não foi encontrada em ${dir.absolutePath}. " +
                    "Rode 'atualizacao-chaves' em uma pasta limpa ou restaure o par completo do backup.",
            )
            RegularFileReadResult.SymbolicLink -> throw IllegalStateException(
                "O arquivo $PUBLIC_KEY_FILE não pode ser um link simbólico.",
            )
            RegularFileReadResult.TooLarge -> throw IllegalStateException(
                "O arquivo $PUBLIC_KEY_FILE não contém uma chave pública EC P-256 válida (esperado X.509 SPKI em base64).",
            )
            RegularFileReadResult.NotRegular,
            RegularFileReadResult.Unreadable,
            -> throw IllegalStateException("Não foi possível ler a chave pública de atualização em ${dir.absolutePath}.")
        }

        val raw = try {
            decodeStrictUtf8(publicBytes, PUBLIC_KEY_FILE, subject = "Arquivo")
                .trimStart('\uFEFF')
                .trim()
        } catch (_: Exception) {
            throw IllegalStateException("Não foi possível ler a chave pública de atualização em ${dir.absolutePath}.")
        }

        val publicKey = try {
            require(raw.length in 1..MAX_PUBLIC_KEY_BASE64_LENGTH && raw.none { it.isWhitespace() || it.code < 32 })
            val decoded = UpdateManifestValidator.decodeCanonicalBase64(raw)
            val generated = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decoded))
            val ecKey = generated as? ECPublicKey
                ?: throw IllegalStateException("O arquivo $PUBLIC_KEY_FILE não contém uma chave pública EC válida.")
            requireP256(ecKey.params)
            ecKey
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: Exception) {
            throw IllegalStateException(
                "O arquivo $PUBLIC_KEY_FILE não contém uma chave pública EC P-256 válida (esperado X.509 SPKI em base64).",
            )
        }

        val challenge = ByteArray(PAIR_CHALLENGE_BYTES).also { SECURE_RANDOM.nextBytes(it) }
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(challenge)
            sign()
        }
        val matches = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey)
                update(challenge)
                verify(signature)
            }
        } catch (_: SignatureException) {
            false
        }
        if (!matches) {
            throw IllegalStateException("A chave pública não corresponde à privada desta pasta.")
        }

        return publicKey
    }

    companion object {
        const val PRIVATE_KEY_FILE = "chave-atualizacao.pk8"
        const val PUBLIC_KEY_FILE = "chave-atualizacao.pub"
        private const val MAX_PUBLIC_KEY_BASE64_LENGTH = 1024
        private const val MAX_PUBLIC_KEY_FILE_BYTES = 4096L
        private const val MAX_PRIVATE_KEY_FILE_BYTES = 4096L
        private const val PAIR_CHALLENGE_BYTES = 32
        private val SECURE_RANDOM = SecureRandom()
    }
}
