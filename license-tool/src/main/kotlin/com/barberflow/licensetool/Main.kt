package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.FileSystemException
import java.time.Instant
import java.util.UUID
import kotlin.system.exitProcess

private const val INVALID_DEVICE_CODE_MESSAGE =
    "Código do aparelho inválido. Peça para o cliente copiar de novo em Instalação > Ativação."

private const val REGISTER_LOCKED_MESSAGE =
    "O arquivo registro.csv está aberto em outro programa (ex.: Excel). Feche-o e tente de novo."
private const val REGISTER_FAILED_MESSAGE =
    "Não foi possível gravar o registro.csv. Nenhum código foi gerado."

fun main(args: Array<String>) {
    val exitCode = runCli(args)
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

internal fun defaultVaultDir(): File {
    val home = System.getenv("USERPROFILE")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("user.home")
    return File(File(home, "Documents"), "SalaoEmDia-Licencas")
}

internal fun runCli(
    args: Array<String>,
    out: PrintStream = System.out,
    err: PrintStream = System.err,
    defaultDirProvider: () -> File = ::defaultVaultDir,
    clock: () -> Instant = Instant::now,
): Int {
    var customDir: File? = null
    var cliente: String? = null
    var apkPath: String? = null
    var metadataPath: String? = null
    var downloadUrl: String? = null
    var diasRaw: String? = null
    var anteriorPath: String? = null
    var saidaPath: String? = null
    var chavePublica: String? = null
    val positional = mutableListOf<String>()

    var index = 0
    while (index < args.size) {
        val arg = args[index]
        when {
            arg == "--pasta" -> {
                if (index + 1 >= args.size || args[index + 1].isBlank()) {
                    err.println("Faltou informar a pasta depois de --pasta.")
                    return 1
                }
                customDir = File(args[index + 1])
                index += 2
            }
            arg.startsWith("--pasta=") -> {
                val path = arg.removePrefix("--pasta=")
                if (path.isBlank()) {
                    err.println("Faltou informar a pasta depois de --pasta=.")
                    return 1
                }
                customDir = File(path)
                index += 1
            }
            arg == "--cliente" -> {
                if (index + 1 >= args.size || args[index + 1].startsWith("--")) {
                    err.println("Faltou informar o nome do cliente depois de --cliente.")
                    return 1
                }
                cliente = args[index + 1]
                index += 2
            }
            arg.startsWith("--cliente=") -> {
                cliente = arg.removePrefix("--cliente=")
                index += 1
            }
            arg == "--apk" || arg == "--metadata" || arg == "--url" ||
                arg == "--dias" || arg == "--anterior" || arg == "--saida" ||
                arg == "--chave-publica" -> {
                if (index + 1 >= args.size || args[index + 1].isBlank() || args[index + 1].startsWith("--")) {
                    err.println("Faltou informar o valor depois de $arg.")
                    return 1
                }
                val value = args[index + 1]
                when (arg) {
                    "--apk" -> apkPath = value
                    "--metadata" -> metadataPath = value
                    "--url" -> downloadUrl = value
                    "--dias" -> diasRaw = value
                    "--anterior" -> anteriorPath = value
                    "--saida" -> saidaPath = value
                    "--chave-publica" -> chavePublica = value
                }
                index += 2
            }
            arg.startsWith("--apk=") || arg.startsWith("--metadata=") || arg.startsWith("--url=") ||
                arg.startsWith("--dias=") || arg.startsWith("--anterior=") || arg.startsWith("--saida=") ||
                arg.startsWith("--chave-publica=") -> {
                val eq = arg.indexOf('=')
                val name = arg.substring(0, eq)
                val value = arg.substring(eq + 1)
                if (value.isBlank()) {
                    err.println("Faltou informar o valor depois de $name=.")
                    return 1
                }
                when (name) {
                    "--apk" -> apkPath = value
                    "--metadata" -> metadataPath = value
                    "--url" -> downloadUrl = value
                    "--dias" -> diasRaw = value
                    "--anterior" -> anteriorPath = value
                    "--saida" -> saidaPath = value
                    "--chave-publica" -> chavePublica = value
                }
                index += 1
            }
            arg.startsWith("--") -> {
                err.println("Opção desconhecida: $arg.")
                printUsage(err)
                return 1
            }
            else -> {
                positional.add(arg)
                index += 1
            }
        }
    }

    if (positional.isEmpty()) {
        printUsage(err)
        return 1
    }

    val vaultDir = customDir ?: defaultDirProvider()
    val vault = KeyVault(vaultDir)
    val hasManifestOptions = apkPath != null || metadataPath != null || downloadUrl != null ||
        diasRaw != null || anteriorPath != null || saidaPath != null || chavePublica != null

    return try {
        when (positional[0]) {
            "nova-chave" -> {
                if (hasManifestOptions) {
                    err.println("Opções de manifesto não se aplicam ao comando nova-chave.")
                    return 1
                }
                handleNewKey(positional, vaultDir, vault, out, err)
            }
            "gerar" -> {
                if (hasManifestOptions) {
                    err.println("Opções de manifesto não se aplicam ao comando gerar.")
                    return 1
                }
                handleGenerate(positional, cliente.orEmpty(), vault, out, err)
            }
            "atualizacao-chaves" -> {
                if (positional.size != 1 || cliente != null || hasManifestOptions) {
                    err.println("Uso: atualizacao-chaves [--pasta <diretorio>]")
                    return 1
                }
                handleUpdateKeys(vaultDir, out)
            }
            "atualizacao-manifesto" -> {
                if (positional.size != 1 || cliente != null) {
                    err.println("Uso: atualizacao-manifesto --apk <arquivo> --metadata <output-metadata.json> --url <downloadUrl> [--dias 120] [--anterior <manifest.json>] [--chave-publica <base64>] --saida <manifest.json> [--pasta <diretorio>]")
                    return 1
                }
                handleUpdateManifest(
                    vaultDir = vaultDir,
                    apkPath = apkPath,
                    metadataPath = metadataPath,
                    downloadUrl = downloadUrl,
                    diasRaw = diasRaw,
                    anteriorPath = anteriorPath,
                    saidaPath = saidaPath,
                    chavePublica = chavePublica,
                    clock = clock,
                    out = out,
                    err = err,
                )
            }
            else -> {
                err.println("Comando desconhecido: ${positional[0]}.")
                printUsage(err)
                1
            }
        }
    } catch (e: IllegalArgumentException) {
        err.println(e.message ?: "Dados inválidos.")
        1
    } catch (e: IllegalStateException) {
        err.println(e.message ?: "Não foi possível concluir a operação.")
        1
    } catch (_: Exception) {
        err.println("Ocorreu um erro inesperado ao executar a ferramenta.")
        1
    }
}

private fun handleNewKey(
    positional: List<String>,
    vaultDir: File,
    vault: KeyVault,
    out: PrintStream,
    err: PrintStream,
): Int {
    if (positional.size != 2) {
        err.println("Informe um nome para a chave. Exemplo: nova-chave sed-venda-2026-12")
        return 1
    }
    val kid = positional[1]
    val publicKeyBase64 = vault.create(kid)

    out.println("Chave de venda criada com sucesso!")
    out.println("Pasta das chaves: ${vaultDir.absolutePath}")
    out.println("Identificador (kid): $kid")
    out.println("Chave pública (SPKI base64): $publicKeyBase64")
    out.println()
    out.println("Conteúdo para android-app/licensing-keys.json:")
    out.println("""{"$kid":"$publicKeyBase64"}""")
    out.println()
    out.println("IMPORTANTE — FAÇA CÓPIA DE SEGURANÇA AGORA:")
    out.println("Copie a pasta inteira abaixo para um pen drive guardado fora deste computador:")
    out.println(vaultDir.absolutePath)
    out.println("Se perder essa pasta, você não conseguirá gerar novos códigos de ativação.")
    out.println("Nunca compartilhe o arquivo ${KeyVault.PRIVATE_KEY_FILE} com ninguém.")
    return 0
}

private fun handleGenerate(
    positional: List<String>,
    cliente: String,
    vault: KeyVault,
    out: PrintStream,
    err: PrintStream,
): Int {
    if (positional.size < 2) {
        err.println(INVALID_DEVICE_CODE_MESSAGE)
        return 2
    }
    val rawDeviceCode = positional.drop(1).joinToString(" ")
    val deviceId = DeviceCode.parse(rawDeviceCode)
    if (deviceId == null) {
        err.println(INVALID_DEVICE_CODE_MESSAGE)
        return 2
    }

    val (kid, privateKey) = vault.load()
    val licenseId = UUID.randomUUID()
    val token = ActivationIssuer(
        kid = kid,
        privateKey = privateKey,
        ids = { licenseId },
    ).issue(deviceId)

    // O registro é a memória do que foi vendido: sem gravá-lo, nenhum código sai (o token só existe
    // em memória até aqui). Excel aberto no registro.csv trava a gravação no Windows.
    try {
        vault.record(
            deviceCode = DeviceCode.format(deviceId),
            licenseId = licenseId.toString(),
            token = token,
            cliente = cliente,
        )
    } catch (_: FileSystemException) {
        err.println(REGISTER_LOCKED_MESSAGE)
        return 1
    } catch (_: IOException) {
        err.println(REGISTER_FAILED_MESSAGE)
        return 1
    }

    // Imprime apenas o código de ativação para o .bat copiar limpo para a área de transferência.
    out.println(token)
    return 0
}

private fun handleUpdateKeys(
    vaultDir: File,
    out: PrintStream,
): Int {
    val publicKeyBase64 = UpdateKeyVault(vaultDir).create()
    out.println(publicKeyBase64)
    return 0
}

private fun handleUpdateManifest(
    vaultDir: File,
    apkPath: String?,
    metadataPath: String?,
    downloadUrl: String?,
    diasRaw: String?,
    anteriorPath: String?,
    saidaPath: String?,
    chavePublica: String?,
    clock: () -> Instant,
    out: PrintStream,
    err: PrintStream,
): Int {
    val missing = buildList {
        if (apkPath == null) add("--apk")
        if (metadataPath == null) add("--metadata")
        if (downloadUrl == null) add("--url")
        if (saidaPath == null) add("--saida")
    }
    if (missing.isNotEmpty()) {
        err.println("Faltaram opções obrigatórias: ${missing.joinToString(", ")}.")
        return 1
    }
    val validityDays = if (diasRaw == null) {
        UpdateManifestPublisher.DEFAULT_VALIDITY_DAYS
    } else {
        diasRaw.toIntOrNull() ?: run {
            err.println("Valor inválido para --dias: '$diasRaw'. Informe um número inteiro de dias.")
            return 1
        }
    }

    val published = UpdateManifestPublisher(UpdateKeyVault(vaultDir), clock).publish(
        UpdateManifestRequest(
            apkFile = File(apkPath!!),
            metadataFile = File(metadataPath!!),
            downloadUrl = downloadUrl!!,
            outputFile = File(saidaPath!!),
            validityDays = validityDays,
            previousManifestFile = anteriorPath?.let(::File),
            expectedPublicKeyBase64 = chavePublica,
        ),
    )

    out.println("Manifesto gerado e auto-conferido com sucesso:")
    out.println("  Pacote: ${published.payload.packageName}")
    out.println("  Versão: ${published.payload.versionName} (${published.payload.versionCode})")
    out.println("  SHA-256: ${published.payload.sha256}")
    out.println("  Válido até: ${Instant.ofEpochMilli(published.payload.expiresAt)}")
    out.println("  Arquivo: ${published.outputFile.absolutePath}")
    return 0
}

private fun printUsage(err: PrintStream) {
    err.println("Uso:")
    err.println("  nova-chave <identificador> [--pasta <diretorio>]")
    err.println("  gerar <codigo-do-aparelho> [--cliente <nome>] [--pasta <diretorio>]")
    err.println("  atualizacao-chaves [--pasta <diretorio>]")
    err.println("  atualizacao-manifesto --apk <arquivo> --metadata <output-metadata.json> --url <downloadUrl> [--dias 120] [--anterior <manifest.json>] [--chave-publica <base64>] --saida <manifest.json> [--pasta <diretorio>]")
}
