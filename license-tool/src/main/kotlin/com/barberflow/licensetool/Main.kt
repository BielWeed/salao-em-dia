package com.barberflow.licensetool

import com.barberflow.licensing.DeviceCode
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.FileSystemException
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.system.exitProcess

private const val INVALID_DEVICE_CODE_MESSAGE =
    "Código do aparelho inválido. Peça para o cliente copiar de novo em Instalação > Ativação."

private const val REGISTER_LOCKED_MESSAGE =
    "O arquivo registro.csv está aberto em outro programa (ex.: Excel). Feche-o e tente de novo."
private const val REGISTER_BACKUP_FAILED_MESSAGE =
    "Não foi possível criar ou atualizar a cópia de segurança registro.csv.bak. Nenhum código foi gerado."
private const val REGISTER_FAILED_MESSAGE =
    "Não foi possível gravar o registro.csv. Nenhum código foi gerado."

private const val TEST_ONLY_GERAR_MESSAGE = "A opção --teste só se aplica ao comando gerar."
private const val TRIAL_DAYS_RANGE_MESSAGE = "Informe um número inteiro de 1 a 30 dias."
private const val TRIAL_CHECK_FAILED_PREFIX =
    "Não consegui conferir no registro.csv se este aparelho já fez teste antes."
private const val TRIAL_CHECK_FAILED_MESSAGE =
    "$TRIAL_CHECK_FAILED_PREFIX O código foi gerado mesmo assim."

private const val PAID_ONLY_GERAR_MESSAGE = "As opções --meses, --do-zero e --consultar só se aplicam ao comando gerar."
private const val PAID_MONTHS_MESSAGE = "Informe 1 (mensal), 3 (trimestral) ou 6 (semestral)."

private const val REVISOR_ONLY_GERAR_MESSAGE = "A opção --revisor só se aplica ao comando gerar."
private const val REVIEW_DEVICE_CODE_GERAR_MESSAGE =
    "Este código é reservado ao revisor do Google Play. Use: gerar --revisor"
private const val REVIEW_WARNING_MESSAGE =
    "Código do REVISOR do Google Play: vale em qualquer aparelho, só na versão da Play Store. Não entregue a cliente."

// Sem acento de propósito: é texto que o dono lê na tela do .bat (console do Windows), como o aviso de teste repetido.
private const val PAID_REGISTER_UNREADABLE_MESSAGE =
    "Nao consegui ler o registro de vendas. Feche o Excel e tente de novo."
private const val ALREADY_PERMANENT_WARNING_MESSAGE =
    "Este aparelho ja e permanente; o app vai recusar este codigo."

private const val MAX_DEVICE_CODE_INPUT_CHARS = 4_096

private val BR_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT)

/**
 * Uma sequência de 7 grupos de 4 caracteres alfanuméricos ASCII separados por hífen ou espaço/quebra de linha.
 * Usa fronteira alfanumérica (e não `\b`) para aceitar marcações do WhatsApp (`*`, `_`, `~`) ao redor do código.
 */
// Lookahead de largura zero: devolve TODAS as janelas candidatas, inclusive sobrepostas ("aqui 1111 ... 7777"
// gera "aqui ... 6666" e "1111 ... 7777"); só vale a que passar na conferência de DeviceCode.parse.
private val EMBEDDED_DEVICE_CODE_REGEX = Regex(
    "(?<![A-Za-z0-9])(?<![A-Za-z0-9]-)(?=([A-Za-z0-9]{4}(?:(?:[\\s\\u00A0\\u2007\\u202F\\u200B\\uFEFF]*-[\\s\\u00A0\\u2007\\u202F\\u200B\\uFEFF]*|[\\s\\u00A0\\u2007\\u202F\\u200B\\uFEFF]+)[A-Za-z0-9]{4}){6})(?![A-Za-z0-9])(?![-][A-Za-z0-9]))",
)
private val DEVICE_CODE_SEPARATORS_REGEX = Regex("[-\\s\\u00A0\\u2007\\u202F\\u200B\\uFEFF]+")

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
    var teste = false
    var revisor = false
    var mesesRaw: String? = null
    var doZero = false
    var consultar = false
    var apkPath: String? = null
    var metadataPath: String? = null
    var downloadUrl: String? = null
    var diasRaw: String? = null
    var anteriorPath: String? = null
    var canalPath: String? = null
    var primeira = false
    var saidaPath: String? = null
    var chavePublica: String? = null
    val positional = mutableListOf<String>()

    var optionsEnded = false
    var index = 0
    while (index < args.size) {
        val arg = args[index]
        if (optionsEnded) {
            positional.add(arg)
            index += 1
            continue
        }
        when {
            arg == "--" -> {
                optionsEnded = true
                index += 1
            }
            arg == "--pasta" -> {
                if (customDir != null) {
                    err.println("A opção --pasta foi informada mais de uma vez.")
                    return 1
                }
                if (index + 1 >= args.size || args[index + 1].isBlank() || args[index + 1].startsWith("--")) {
                    err.println("Faltou informar a pasta depois de --pasta.")
                    return 1
                }
                customDir = File(args[index + 1])
                index += 2
            }
            arg.startsWith("--pasta=") -> {
                if (customDir != null) {
                    err.println("A opção --pasta foi informada mais de uma vez.")
                    return 1
                }
                val path = arg.removePrefix("--pasta=")
                if (path.isBlank()) {
                    err.println("Faltou informar a pasta depois de --pasta=.")
                    return 1
                }
                customDir = File(path)
                index += 1
            }
            arg == "--cliente" -> {
                if (cliente != null) {
                    err.println("A opção --cliente foi informada mais de uma vez.")
                    return 1
                }
                if (index + 1 >= args.size || args[index + 1].startsWith("--")) {
                    err.println("Faltou informar o nome do cliente depois de --cliente.")
                    return 1
                }
                cliente = args[index + 1]
                index += 2
            }
            arg.startsWith("--cliente=") -> {
                if (cliente != null) {
                    err.println("A opção --cliente foi informada mais de uma vez.")
                    return 1
                }
                cliente = arg.removePrefix("--cliente=")
                index += 1
            }
            arg == "--teste" -> {
                if (teste) {
                    err.println("A opção --teste foi informada mais de uma vez.")
                    return 1
                }
                teste = true
                index += 1
            }
            arg == "--revisor" -> {
                if (revisor) {
                    err.println("A opção --revisor foi informada mais de uma vez.")
                    return 1
                }
                revisor = true
                index += 1
            }
            arg == "--do-zero" -> {
                if (doZero) {
                    err.println("A opção --do-zero foi informada mais de uma vez.")
                    return 1
                }
                doZero = true
                index += 1
            }
            arg == "--consultar" -> {
                if (consultar) {
                    err.println("A opção --consultar foi informada mais de uma vez.")
                    return 1
                }
                consultar = true
                index += 1
            }
            arg == "--primeira" -> {
                if (primeira) {
                    err.println("A opção --primeira foi informada mais de uma vez.")
                    return 1
                }
                primeira = true
                index += 1
            }
            arg == "--meses" -> {
                if (mesesRaw != null) {
                    err.println("A opção --meses foi informada mais de uma vez.")
                    return 1
                }
                if (index + 1 >= args.size || args[index + 1].isBlank() || args[index + 1].startsWith("--")) {
                    err.println("Faltou informar o valor depois de --meses.")
                    return 1
                }
                mesesRaw = args[index + 1]
                index += 2
            }
            arg.startsWith("--meses=") -> {
                if (mesesRaw != null) {
                    err.println("A opção --meses foi informada mais de uma vez.")
                    return 1
                }
                val value = arg.removePrefix("--meses=")
                if (value.isBlank()) {
                    err.println("Faltou informar o valor depois de --meses=.")
                    return 1
                }
                mesesRaw = value
                index += 1
            }
            arg == "--apk" || arg == "--metadata" || arg == "--url" ||
                arg == "--dias" || arg == "--anterior" || arg == "--canal" || arg == "--saida" ||
                arg == "--chave-publica" -> {
                val alreadySet = when (arg) {
                    "--apk" -> apkPath != null
                    "--metadata" -> metadataPath != null
                    "--url" -> downloadUrl != null
                    "--dias" -> diasRaw != null
                    "--anterior" -> anteriorPath != null
                    "--canal" -> canalPath != null
                    "--saida" -> saidaPath != null
                    "--chave-publica" -> chavePublica != null
                    else -> false
                }
                if (alreadySet) {
                    err.println("A opção $arg foi informada mais de uma vez.")
                    return 1
                }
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
                    "--canal" -> canalPath = value
                    "--saida" -> saidaPath = value
                    "--chave-publica" -> chavePublica = value
                }
                index += 2
            }
            arg.startsWith("--apk=") || arg.startsWith("--metadata=") || arg.startsWith("--url=") ||
                arg.startsWith("--dias=") || arg.startsWith("--anterior=") || arg.startsWith("--canal=") || arg.startsWith("--saida=") ||
                arg.startsWith("--chave-publica=") -> {
                val eq = arg.indexOf('=')
                val name = arg.substring(0, eq)
                val alreadySet = when (name) {
                    "--apk" -> apkPath != null
                    "--metadata" -> metadataPath != null
                    "--url" -> downloadUrl != null
                    "--dias" -> diasRaw != null
                    "--anterior" -> anteriorPath != null
                    "--canal" -> canalPath != null
                    "--saida" -> saidaPath != null
                    "--chave-publica" -> chavePublica != null
                    else -> false
                }
                if (alreadySet) {
                    err.println("A opção $name foi informada mais de uma vez.")
                    return 1
                }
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
                    "--canal" -> canalPath = value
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
    val hasManifestOnlyOptions = apkPath != null || metadataPath != null || downloadUrl != null ||
        anteriorPath != null || canalPath != null || primeira || saidaPath != null || chavePublica != null
    val hasManifestOptions = hasManifestOnlyOptions || diasRaw != null
    val hasPaidOptions = mesesRaw != null || doZero || consultar

    return try {
        when (positional[0]) {
            "nova-chave" -> {
                if (teste) {
                    err.println(TEST_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (revisor) {
                    err.println(REVISOR_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (hasPaidOptions) {
                    err.println(PAID_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (hasManifestOptions) {
                    err.println("Opções de manifesto não se aplicam ao comando nova-chave.")
                    return 1
                }
                if (cliente != null) {
                    err.println("A opção --cliente só se aplica ao comando gerar.")
                    return 1
                }
                handleNewKey(positional, vaultDir, vault, out, err)
            }
            "gerar" -> {
                if (hasManifestOnlyOptions) {
                    err.println("Opções de manifesto não se aplicam ao comando gerar.")
                    return 1
                }
                if (revisor) {
                    if (teste || diasRaw != null || hasPaidOptions || cliente != null) {
                        err.println("A opção --revisor não pode ser combinada com --teste, --dias, --meses, --do-zero, --consultar ou --cliente.")
                        return 1
                    }
                    if (positional.size != 1) {
                        err.println("A opção --revisor não recebe código de aparelho.")
                        return 1
                    }
                    return handleGenerateReview(vault = vault, clock = clock, out = out, err = err)
                }
                if (mesesRaw != null && teste) {
                    err.println("Não é possível usar --meses junto com --teste.")
                    return 1
                }
                if (mesesRaw != null && diasRaw != null) {
                    err.println("Não é possível usar --meses junto com --dias.")
                    return 1
                }
                // `--dias` em `gerar` só existe junto com `--teste` (no manifesto ele continua com outro sentido).
                if (diasRaw != null && !teste) {
                    err.println("A opção --dias no comando gerar só pode ser usada junto com --teste.")
                    return 1
                }
                if ((consultar || doZero) && mesesRaw == null) {
                    err.println("As opções --consultar e --do-zero só podem ser usadas junto com --meses.")
                    return 1
                }
                if (consultar && doZero) {
                    err.println("Não é possível usar --consultar junto com --do-zero.")
                    return 1
                }
                handleGenerate(
                    positional = positional,
                    cliente = cliente.orEmpty(),
                    teste = teste,
                    diasRaw = diasRaw,
                    mesesRaw = mesesRaw,
                    doZero = doZero,
                    consultar = consultar,
                    vault = vault,
                    clock = clock,
                    out = out,
                    err = err,
                )
            }
            "atualizacao-chaves" -> {
                if (teste) {
                    err.println(TEST_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (revisor) {
                    err.println(REVISOR_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (hasPaidOptions) {
                    err.println(PAID_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (positional.size != 1 || cliente != null || hasManifestOptions) {
                    err.println("Uso: atualizacao-chaves [--pasta <diretorio>]")
                    return 1
                }
                handleUpdateKeys(vaultDir, out)
            }
            "atualizacao-manifesto" -> {
                if (teste) {
                    err.println(TEST_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (revisor) {
                    err.println(REVISOR_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (hasPaidOptions) {
                    err.println(PAID_ONLY_GERAR_MESSAGE)
                    return 1
                }
                if (positional.size != 1 || cliente != null) {
                    err.println("Uso: atualizacao-manifesto --apk <arquivo> --metadata <output-metadata.json> --url <downloadUrl> (--anterior <manifest.json> [--canal <manifest.json>] | --canal <manifest.json> | --primeira) [--dias 120] [--chave-publica <base64>] --saida <manifest.json> [--pasta <diretorio>]")
                    return 1
                }
                handleUpdateManifest(
                    vaultDir = vaultDir,
                    apkPath = apkPath,
                    metadataPath = metadataPath,
                    downloadUrl = downloadUrl,
                    diasRaw = diasRaw,
                    anteriorPath = anteriorPath,
                    canalPath = canalPath,
                    primeira = primeira,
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
    } catch (_: FileSystemException) {
        err.println("Não foi possível acessar ou gravar o arquivo ou pasta informado.")
        1
    } catch (_: IOException) {
        err.println("Não foi possível ler ou gravar um arquivo necessário para concluir a operação.")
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
    teste: Boolean,
    diasRaw: String?,
    mesesRaw: String?,
    doZero: Boolean,
    consultar: Boolean,
    vault: KeyVault,
    clock: () -> Instant,
    out: PrintStream,
    err: PrintStream,
): Int {
    // Validar a duração ANTES de qualquer coisa: valor ruim não emite, não registra e não lê o cofre.
    val trialDays: Int? = if (!teste) {
        null
    } else if (diasRaw == null) {
        ActivationIssuer.DEFAULT_TRIAL_DAYS
    } else {
        val days = parseStrictPositiveInt(diasRaw)
        if (days == null || days !in ActivationIssuer.MIN_TRIAL_DAYS..ActivationIssuer.MAX_TRIAL_DAYS) {
            err.println("Valor inválido para --dias: '$diasRaw'. $TRIAL_DAYS_RANGE_MESSAGE")
            return 1
        }
        days
    }

    // Só "1", "3" ou "6", escritos assim: "01", "+1" e " 1" não valem (toIntOrNull aceitaria os três).
    val paidMonths: Int? = if (mesesRaw == null) {
        null
    } else if (mesesRaw in PAID_MONTHS_TEXT) {
        mesesRaw.toInt()
    } else {
        err.println("Valor inválido para --meses: '$mesesRaw'. $PAID_MONTHS_MESSAGE")
        return 1
    }

    if (positional.size < 2) {
        err.println(INVALID_DEVICE_CODE_MESSAGE)
        return 2
    }
    val rawDeviceCode = positional.drop(1).joinToString(" ")
    val deviceId = parseDeviceCodeInput(rawDeviceCode)
    if (deviceId == null) {
        err.println(INVALID_DEVICE_CODE_MESSAGE)
        return 2
    }
    if (deviceId == DeviceCode.REVIEW_DEVICE_ID) {
        err.println(REVIEW_DEVICE_CODE_GERAR_MESSAGE)
        return 1
    }

    // Plano pago: SEM saber o que o registro já diz do aparelho, nada é gerado (diferente do teste, que só avisa).
    // Registro inexistente é "sem histórico"; trancado pelo Excel, ilegível ou grande demais é recusa.
    val paidHistory: PaidHistory.Loaded? = if (paidMonths == null) {
        null
    } else {
        when (val history = vault.paidHistory(deviceId)) {
            PaidHistory.Unreadable -> {
                err.println(PAID_REGISTER_UNREADABLE_MESSAGE)
                return 1
            }
            is PaidHistory.Loaded -> history
        }
    }

    if (paidMonths != null && consultar) {
        // Só olha: não carrega a chave, não emite e não grava. O .bat lê estas duas linhas para perguntar S/N.
        val now = clock()
        val previous = paidHistory?.latestPaidExpiresAt?.takeIf { it.isAfter(now) }
        if (paidHistory?.hasLifetime == true) {
            err.println(ALREADY_PERMANENT_WARNING_MESSAGE)
        }
        out.println("ATE=${previous?.let { BR_DATE.format(it.atZone(ActivationIssuer.BUSINESS_ZONE)) }.orEmpty()}")
        out.println("NOVO=${BR_DATE.format(paidExpiresAt(now, paidMonths, previous).atZone(ActivationIssuer.BUSINESS_ZONE))}")
        return 0
    }

    val (kid, privateKey) = vault.load()
    val licenseId = UUID.randomUUID()
    val issuer = ActivationIssuer(
        kid = kid,
        privateKey = privateKey,
        clock = clock,
        ids = { licenseId },
    )

    val token: String
    val issuedAt: Instant
    var expiresAt: Instant? = null
    val recordType: String
    var repeatedTrial: TrialHistory.Found? = null
    var unknownTrialHistory = false
    if (paidMonths != null) {
        // Renovação SOMA a partir do plano pago ainda válido do aparelho; `--do-zero` conta de hoje. O que já
        // venceu é descartado dentro de paidExpiresAt, e a sobra de TESTE nunca entra (o leitor só olha "monthly").
        val previous = if (doZero) null else paidHistory?.latestPaidExpiresAt
        val paid = issuer.issuePaid(deviceId, paidMonths, previous)
        token = paid.token
        issuedAt = paid.issuedAt
        expiresAt = paid.expiresAt
        recordType = paidRecordType(paidMonths)
    } else if (trialDays == null) {
        val lifetime = issuer.issueLifetime(deviceId)
        token = lifetime.token
        issuedAt = lifetime.issuedAt
        recordType = KeyVault.TYPE_PERMANENT
    } else {
        // A conferência vem ANTES de gravar a linha nova, senão o teste de agora se acusaria a si mesmo.
        // Só avisa, nunca bloqueia: o dono decide. A frase de que o código foi gerado só sai depois que
        // record() concluir com sucesso, para não contradizer uma falha na gravação; se record() falhar,
        // sai apenas o prefixo factual junto do erro real.
        when (val history = vault.previousTrials(deviceId)) {
            TrialHistory.None -> Unit
            TrialHistory.Unknown -> unknownTrialHistory = true
            is TrialHistory.Found -> repeatedTrial = history
        }
        val trial = issuer.issueTrial(deviceId, trialDays)
        token = trial.token
        issuedAt = trial.issuedAt
        expiresAt = trial.expiresAt
        recordType = KeyVault.TYPE_TRIAL
    }

    // O registro é a memória do que foi vendido: sem gravá-lo, nenhum código sai (o token só existe
    // em memória até aqui). Excel aberto no registro.csv trava a gravação no Windows.
    try {
        vault.record(
            deviceCode = DeviceCode.format(deviceId),
            licenseId = licenseId.toString(),
            token = token,
            cliente = cliente,
            tipo = recordType,
            vence = expiresAt?.toString().orEmpty(),
            emitidoEm = issuedAt,
        )
    } catch (_: RegisterBackupException) {
        if (unknownTrialHistory) err.println(TRIAL_CHECK_FAILED_PREFIX)
        err.println(REGISTER_BACKUP_FAILED_MESSAGE)
        return 1
    } catch (_: FileSystemException) {
        if (unknownTrialHistory) err.println(TRIAL_CHECK_FAILED_PREFIX)
        err.println(REGISTER_LOCKED_MESSAGE)
        return 1
    } catch (_: IOException) {
        if (unknownTrialHistory) err.println(TRIAL_CHECK_FAILED_PREFIX)
        err.println(REGISTER_FAILED_MESSAGE)
        return 1
    } catch (e: Exception) {
        if (unknownTrialHistory) err.println(TRIAL_CHECK_FAILED_PREFIX)
        throw e
    }

    // stderr, não stdout: o .bat copia o stdout inteiro para a área de transferência.
    if (unknownTrialHistory) {
        err.println(TRIAL_CHECK_FAILED_MESSAGE)
    }
    repeatedTrial?.let { history ->
        val last = BR_DATE.format(history.latestIssuedAt.atZone(ActivationIssuer.BUSINESS_ZONE))
        err.println(
            if (history.count == 1) {
                "Atenção: este aparelho já fez teste em $last. O código foi gerado mesmo assim."
            } else {
                "Atenção: este aparelho já fez teste ${history.count} vezes (o último em $last). " +
                    "O código foi gerado mesmo assim."
            },
        )
    }
    if (paidMonths != null && paidHistory?.hasLifetime == true) {
        err.println(ALREADY_PERMANENT_WARNING_MESSAGE)
    }
    if (expiresAt != null) {
        val expiryDate = BR_DATE.format(expiresAt.atZone(ActivationIssuer.BUSINESS_ZONE))
        if (paidMonths != null) {
            err.println("Plano pago vence em $expiryDate as 23:59")
        } else {
            err.println("Teste grátis vence em $expiryDate às 23:59 (horário de Brasília).")
        }
    }
    // Imprime apenas o código de ativação para o .bat copiar limpo para a área de transferência.
    out.println(token)
    return 0
}

private fun handleGenerateReview(
    vault: KeyVault,
    clock: () -> Instant,
    out: PrintStream,
    err: PrintStream,
): Int {
    val (kid, privateKey) = vault.load()
    val issuer = ActivationIssuer(
        kid = kid,
        privateKey = privateKey,
        clock = clock,
    )
    val paid = issuer.issuePaid(DeviceCode.REVIEW_DEVICE_ID, months = ActivationIssuer.REVIEW_MONTHS)
    val expiryDate = BR_DATE.format(paid.expiresAt.atZone(ActivationIssuer.BUSINESS_ZONE))
    // Não grava no registro.csv: não é venda de cliente. Aviso em stderr mantém stdout limpo só com o token.
    err.println(REVIEW_WARNING_MESSAGE)
    err.println("Código do revisor vence em $expiryDate às 23:59 (horário de Brasília).")
    out.println(paid.token)
    return 0
}

private val PAID_MONTHS_TEXT = ActivationIssuer.ALLOWED_PAID_MONTHS.map { it.toString() }.toSet()

// Dígitos ASCII estritos, sem sinal nem zero à esquerda (toIntOrNull aceitaria "+7" e "07").
private val STRICT_POSITIVE_INT_REGEX = Regex("[1-9][0-9]*")

private fun parseStrictPositiveInt(raw: String): Int? =
    if (STRICT_POSITIVE_INT_REGEX.matches(raw)) raw.toIntOrNull() else null

private fun paidRecordType(months: Int): String = when (months) {
    1 -> KeyVault.TYPE_MONTHLY
    3 -> KeyVault.TYPE_QUARTERLY
    6 -> KeyVault.TYPE_SEMIANNUAL
    else -> throw IllegalArgumentException("Duração de plano pago inválida: $months.")
}

/**
 * Lê o código do aparelho colado pelo dono no gerador. Primeiro tenta o formato estrito ([DeviceCode.parse]); se
 * vier colado dentro de uma mensagem do WhatsApp (como a de "Enviar pelo WhatsApp" ou com `*`/`_`/`~`/quebra de linha),
 * extrai uma única sequência de 7 grupos de 4 alfanuméricos e entrega para [DeviceCode.parse]. Com duas ou mais
 * sequências diferentes no mesmo texto, continua inválido.
 */
private fun isAlternateDash(ch: Char): Boolean =
    ch in '\u2010'..'\u2015' || ch == '\u2212' || ch == '\uFE58' || ch == '\uFE63' || ch == '\uFF0D'

private fun normalizeDeviceCodeText(raw: String): String {
    val cleaned = StringBuilder(raw.length)
    for (ch in raw) {
        // Preserva \u200B e \uFEFF para EMBEDDED_DEVICE_CODE_REGEX continuar tratando-os como separadores entre grupos.
        if (ch.category == CharCategory.FORMAT && ch != '\u200B' && ch != '\uFEFF') continue
        cleaned.append(
            when {
                isAlternateDash(ch) -> '-'
                ch == '\n' || ch == '\r' -> ch
                ch == '\u2028' || ch == '\u2029' -> '\n'
                ch.isWhitespace() || Character.isSpaceChar(ch) -> ' '
                else -> ch
            },
        )
    }
    return cleaned.toString()
}

private fun isCodeLikeCandidate(rawWindow: String): Boolean =
    rawWindow.any { it == '-' || it == '\u200B' || it == '\uFEFF' || it in '0'..'9' }

private data class CandidateWindow(val range: IntRange, val raw: String, val compact: String)

internal fun parseDeviceCodeInput(raw: String): UUID? {
    DeviceCode.parse(raw)?.let { return it }
    if (raw.length > MAX_DEVICE_CODE_INPUT_CHARS) return null
    val normalized = normalizeDeviceCodeText(raw)
    DeviceCode.parse(normalized)?.let { return it }
    // Todas as janelas candidatas (sobrepostas) dentro do limite passam pela conferência; aceita só se
    // exatamente UM aparelho sobrar. Janela não sobreposta que pareça código (hífen, separador invisível
    // ou dígito) e traga outra sequência deixa tudo inválido; 7 palavras comuns separadas só por espaço
    // não bloqueiam um código válido no mesmo texto.
    val windows = EMBEDDED_DEVICE_CODE_REGEX.findAll(normalized)
        .mapNotNull { match ->
            val group = match.groups[1] ?: return@mapNotNull null
            val compact = group.value.replace(DEVICE_CODE_SEPARATORS_REGEX, "").uppercase(Locale.ROOT)
            CandidateWindow(group.range, group.value, compact)
        }
        .toList()
    val parsedCache = HashMap<String, UUID?>()
    val accepted = windows.mapNotNull { window ->
        val parsed = if (parsedCache.containsKey(window.compact)) {
            parsedCache[window.compact]
        } else {
            DeviceCode.parse(window.compact).also { parsedCache[window.compact] = it }
        }
        parsed?.let { window to it }
    }
    val device = accepted.map { it.second }.distinct().singleOrNull() ?: return null
    val winnerTexts = HashSet<String>()
    val mergedWinnerRanges = ArrayList<IntRange>()
    for ((window, parsed) in accepted) {
        if (parsed != device) continue
        winnerTexts.add(window.compact)
        val range = window.range
        val last = mergedWinnerRanges.lastOrNull()
        if (last != null && range.first <= last.last) {
            mergedWinnerRanges[mergedWinnerRanges.lastIndex] = last.first..maxOf(last.last, range.last)
        } else {
            mergedWinnerRanges.add(range)
        }
    }
    var winnerIdx = 0
    val conflicting = windows.any { window ->
        while (winnerIdx < mergedWinnerRanges.size && mergedWinnerRanges[winnerIdx].last < window.range.first) {
            winnerIdx++
        }
        val overlapsWinner = winnerIdx < mergedWinnerRanges.size &&
            mergedWinnerRanges[winnerIdx].first <= window.range.last
        !overlapsWinner && window.compact !in winnerTexts && isCodeLikeCandidate(window.raw)
    }
    return if (conflicting) null else device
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
    canalPath: String?,
    primeira: Boolean,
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
        parseStrictPositiveInt(diasRaw) ?: run {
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
            channelManifestFile = canalPath?.let(::File),
            firstPublication = primeira,
            expectedPackageName = UpdateManifestPublisher.SALAO_PACKAGE_NAME,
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
    err.println("  gerar [--teste [--dias <1 a 30>] | --meses <1|3|6> [--do-zero | --consultar]] <codigo-do-aparelho> [--cliente <nome>] [--pasta <diretorio>]")
    err.println("  gerar --revisor [--pasta <diretorio>]")
    err.println("  atualizacao-chaves [--pasta <diretorio>]")
    err.println("  atualizacao-manifesto --apk <arquivo> --metadata <output-metadata.json> --url <downloadUrl> (--anterior <manifest.json> [--canal <manifest.json>] | --canal <manifest.json> | --primeira) [--dias 120] [--chave-publica <base64>] --saida <manifest.json> [--pasta <diretorio>]")
}
