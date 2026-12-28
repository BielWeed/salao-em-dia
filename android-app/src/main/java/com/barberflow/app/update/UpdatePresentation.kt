package com.barberflow.app.update

import com.barberflow.app.BuildConfig
import java.math.BigInteger

/**
 * Texto de apoio exibido antes do botão principal quando há atualização disponível.
 * Explica em uma frase simples o fluxo dentro do próprio aplicativo.
 */
internal const val UPDATE_INSTALL_HINT =
    "O app baixa e confere a versão nova aqui mesmo; depois é só tocar em Atualizar na tela do Android."

internal const val UPDATE_PRIVACY_NOTE =
    "Ao procurar atualização, nenhum dado do salão ou dos clientes é enviado."

internal const val UPDATE_NOT_CONFIGURED_MESSAGE =
    "As atualizações automáticas ainda não foram ligadas neste aparelho. Quando houver versão nova, o suporte te envia."

internal const val UPDATE_FROM_PLAY_MESSAGE =
    "As atualizações do Salão em Dia chegam pela Google Play."

internal const val UPDATE_IDLE_MESSAGE =
    "Toque abaixo para conferir se saiu uma versão nova."

internal const val UPDATE_CHECKING_MESSAGE =
    "Procurando versão nova…"

internal const val UPDATE_UP_TO_DATE_MESSAGE =
    "Você está na versão mais nova."

internal const val UPDATE_NETWORK_ERROR_MESSAGE =
    "Não deu para procurar agora. Confira a internet e tente de novo."

internal const val UPDATE_SECURITY_REJECTED_MESSAGE =
    "Esta atualização não passou na conferência de segurança e foi recusada."

internal const val UPDATE_EXPIRED_MESSAGE =
    "Essa consulta venceu. Toque em Tentar de novo para procurar outra vez."

internal const val UPDATE_OUT_OF_VALIDITY_MESSAGE =
    "Não deu para confirmar a atualização agora. Tente mais tarde."

internal const val UPDATE_BUTTON_UPDATE_NOW = "Atualizar agora"

internal const val UPDATE_PREPARING_MESSAGE = "Preparando atualização…"

internal const val UPDATE_VERIFYING_MESSAGE = "Conferindo o arquivo…"

internal const val UPDATE_PERMISSION_TITLE = "Falta uma permissão"

internal const val UPDATE_PERMISSION_HINT =
    "Permita que o Salão em Dia instale atualizações e depois volte para esta tela."

internal const val UPDATE_PERMISSION_STILL_DENIED_MESSAGE =
    "A permissão ainda não foi liberada. Em Ajustes, ative 'Permitir desta fonte' para o Salão em Dia."

internal const val UPDATE_PERMISSION_BUTTON_LABEL = "Permitir atualizações"

internal const val UPDATE_AWAITING_CONFIRMATION_MESSAGE =
    "Toque em Atualizar na tela do Android"

internal const val UPDATE_INSTALLED_MESSAGE = "Atualização concluída."

internal const val UPDATE_BANNER_TITLE = "Nova versão disponível"

internal const val UPDATE_ALERTS_OFF_TEXT =
    "Avisos desligados: quando sair versão nova, você não recebe notificação."

internal const val UPDATE_ALERTS_ACTION_LABEL = "Ligar avisos"

internal const val UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT =
    "Não foi possível abrir os ajustes de avisos. Abra Configurações › Apps › Salão em Dia › Notificações."

/** Mensagem interna lançada por [UpdateVerifier.verify] quando a verificação de segurança falha. */
private const val VERIFIER_REJECTION_MESSAGE = "Update manifest rejected"

/** Cor da bolinha de estado exibida no cartão "Versão do app". */
enum class UpdateStatusTone {
    GRAY,
    GREEN,
    ORANGE,
    RED,
}

/** Motivo de falha na consulta do manifesto, já separado sem detalhes técnicos. */
enum class UpdateErrorKind {
    NETWORK,
    SECURITY_REJECTED,
    EXPIRED,
    OUT_OF_VALIDITY,
}

/** Motivo de falha durante download, conferência ou instalação dentro do app. */
enum class UpdateFailureReason {
    DOWNLOAD_NETWORK,
    DOWNLOAD_UNAVAILABLE,
    DOWNLOAD_TIMEOUT,
    DOWNLOAD_TOO_LARGE,
    DOWNLOAD_SECURITY,
    INTEGRITY_FAILED,
    INVALID_PACKAGE,
    INSTALL_CANCELLED,
    STORAGE_FULL,
    INSTALL_BLOCKED,
    INSTALL_INCOMPATIBLE,
    PERMISSION_SETTINGS_UNAVAILABLE,
    INSTALL_FAILED,
}

/** Ação do cartão principal exibido no painel de atualizações. */
internal enum class UpdateActionKind {
    START_UPDATE,
    OPEN_PERMISSION,
}

/** Estado completo da tela Atualizações. */
sealed interface UpdateCheckState {
    /** Manifesto ou chave pública ausentes/inválidos neste build. */
    data object NotConfigured : UpdateCheckState

    /** Canal configurado, aguardando o usuário tocar para procurar. */
    data object Idle : UpdateCheckState

    /** Busca em andamento. */
    data object Checking : UpdateCheckState

    /** Consulta concluída e não há versão mais nova que a instalada. */
    data object UpToDate : UpdateCheckState

    /** Versão mais nova verificada e pronta para baixar e instalar dentro do app. */
    data class Available(val update: VerifiedUpdate) : UpdateCheckState

    /** Preparando o download ou a instalação da atualização. */
    data class Preparing(val update: VerifiedUpdate) : UpdateCheckState

    /** Download do arquivo da atualização em andamento. */
    data class Downloading(
        val update: VerifiedUpdate,
        val bytesDownloaded: Long = 0L,
        val totalBytes: Long? = null,
    ) : UpdateCheckState

    /** Conferindo integridade, versão e origem do arquivo baixado. */
    data class Verifying(val update: VerifiedUpdate) : UpdateCheckState

    /** Falta liberar a permissão do Android para este app instalar atualizações. */
    data class NeedsPermission(
        val update: VerifiedUpdate,
        val permissionStillDenied: Boolean = false,
    ) : UpdateCheckState

    /** Tela de confirmação do Android aberta, aguardando toque em Atualizar. */
    data class AwaitingConfirmation(val update: VerifiedUpdate) : UpdateCheckState

    /** Instalação concluída com sucesso. */
    data class Installed(val update: VerifiedUpdate) : UpdateCheckState

    /** Falha ao consultar, recusa de segurança ou consulta vencida. */
    data class Failed(val kind: UpdateErrorKind) : UpdateCheckState

    /** Falha ao baixar, conferir ou instalar a atualização dentro do app. */
    data class InstallFailed(
        val reason: UpdateFailureReason,
        val update: VerifiedUpdate,
    ) : UpdateCheckState
}

/** Dados do bloco de ação quando existe uma ação principal (atualizar ou abrir permissão). */
internal data class UpdateInstallAction(
    val title: String,
    val hint: String,
    val buttonLabel: String,
    val kind: UpdateActionKind = UpdateActionKind.START_UPDATE,
)

/** Modelo puro de apresentação da tela Atualizações (estado -> textos, cor e ações). */
internal data class UpdatePresentation(
    val versionLabel: String,
    val statusMessage: String,
    val statusTone: UpdateStatusTone,
    val isChecking: Boolean,
    val progressFraction: Float?,
    val installAction: UpdateInstallAction?,
    val showCheckButton: Boolean,
    val checkButtonLabel: String,
    val checkButtonEnabled: Boolean,
    val showPrivacyNote: Boolean,
)

/** Formata a versão instalada para exibição em destaque no cartão "Versão do app". */
internal fun formatInstalledVersion(versionName: String): String =
    versionName.trim().ifEmpty { "—" }

/** Informa se o aviso de atualização já passou do prazo de validade. */
internal fun isUpdateExpired(update: VerifiedUpdate, nowEpochMs: Long): Boolean =
    nowEpochMs >= update.expiresAt

/** Formata progresso do download para o usuário ("Baixando… 42%" ou "Baixando…"). */
internal fun formatDownloadProgress(bytesDownloaded: Long, totalBytes: Long?): Pair<String, Float?> {
    if (totalBytes == null || totalBytes <= 0L) {
        return "Baixando…" to null
    }
    val clamped = bytesDownloaded.coerceIn(0L, totalBytes)
    val percent = if (clamped <= Long.MAX_VALUE / 100L) {
        ((clamped * 100L) / totalBytes).toInt()
    } else {
        BigInteger.valueOf(clamped)
            .multiply(BigInteger.valueOf(100L))
            .divide(BigInteger.valueOf(totalBytes))
            .toInt()
    }.coerceIn(0, 100)
    return "Baixando… $percent%" to (percent / 100f)
}

/** Formata falha de download/instalação no padrão "Não deu certo: <motivo simples>". */
internal fun formatInstallFailureMessage(reason: UpdateFailureReason): String {
    val detail = when (reason) {
        UpdateFailureReason.DOWNLOAD_NETWORK -> "a internet falhou ao baixar a atualização."
        UpdateFailureReason.DOWNLOAD_UNAVAILABLE ->
            "o arquivo da atualização não está disponível agora. Toque em Tentar de novo para procurar outra vez."
        UpdateFailureReason.DOWNLOAD_TIMEOUT -> "demorou demais para baixar."
        UpdateFailureReason.DOWNLOAD_TOO_LARGE ->
            "o arquivo passou do tamanho permitido. Toque em Tentar de novo para procurar outra vez."
        UpdateFailureReason.DOWNLOAD_SECURITY ->
            "o endereço foi recusado por segurança. Toque em Tentar de novo para procurar outra vez."
        UpdateFailureReason.INTEGRITY_FAILED ->
            "o arquivo baixado não passou na conferência de segurança. Toque em Tentar de novo para procurar outra vez."
        UpdateFailureReason.INVALID_PACKAGE ->
            "o arquivo baixado não é do Salão em Dia. Toque em Tentar de novo para procurar outra vez."
        UpdateFailureReason.INSTALL_CANCELLED -> "a instalação foi cancelada."
        UpdateFailureReason.STORAGE_FULL ->
            "falta espaço livre no celular. Libere espaço e tente de novo."
        UpdateFailureReason.INSTALL_BLOCKED ->
            "o celular bloqueou a instalação. Toque em Tentar de novo para procurar outra vez."
        UpdateFailureReason.INSTALL_INCOMPATIBLE ->
            "esta versão não funciona neste celular. Toque em Tentar de novo para procurar outra versão."
        UpdateFailureReason.PERMISSION_SETTINGS_UNAVAILABLE ->
            "não foi possível abrir a tela de permissão. Abra Configurações › Apps › Salão em Dia e ative 'Permitir desta fonte'."
        UpdateFailureReason.INSTALL_FAILED ->
            "o Android não conseguiu concluir a instalação. Toque em Tentar de novo para procurar outra vez."
    }
    return "Não deu certo: $detail"
}

/**
 * Classifica o erro vindo de [UpdateClient.check] / [UpdateVerifier.verify]:
 * manifesto íntegro fora da validade vira [UpdateErrorKind.OUT_OF_VALIDITY];
 * rejeições de assinatura/estrutura viram [UpdateErrorKind.SECURITY_REJECTED];
 * demais falhas viram [UpdateErrorKind.NETWORK].
 */
internal fun classifyUpdateError(error: Throwable): UpdateErrorKind = when {
    error is UpdateManifestValidityException -> UpdateErrorKind.OUT_OF_VALIDITY
    error is IllegalArgumentException && error.message == VERIFIER_REJECTION_MESSAGE ->
        UpdateErrorKind.SECURITY_REJECTED
    else -> UpdateErrorKind.NETWORK
}

internal fun classifyDownloadFailure(error: Throwable): UpdateFailureReason = when (error) {
    is UpdateDownloadException -> when (error.failure) {
        UpdateDownloadFailure.INVALID_URL,
        UpdateDownloadFailure.TOO_MANY_REDIRECTS -> UpdateFailureReason.DOWNLOAD_SECURITY
        UpdateDownloadFailure.TOO_LARGE -> UpdateFailureReason.DOWNLOAD_TOO_LARGE
        UpdateDownloadFailure.TIMEOUT -> UpdateFailureReason.DOWNLOAD_TIMEOUT
        UpdateDownloadFailure.HASH_MISMATCH -> UpdateFailureReason.INTEGRITY_FAILED
        UpdateDownloadFailure.STORAGE_ERROR -> UpdateFailureReason.STORAGE_FULL
        UpdateDownloadFailure.HTTP_ERROR -> UpdateFailureReason.DOWNLOAD_UNAVAILABLE
        UpdateDownloadFailure.NETWORK_ERROR,
        UpdateDownloadFailure.CANCELLED -> UpdateFailureReason.DOWNLOAD_NETWORK
    }
    else -> UpdateFailureReason.DOWNLOAD_NETWORK
}

internal fun classifyApkValidationFailure(error: ApkValidationError): UpdateFailureReason = when (error) {
    ApkValidationError.PACKAGE_MISMATCH,
    ApkValidationError.SIGNING_CERTIFICATE_MISMATCH,
    ApkValidationError.MISSING_SIGNATURE -> UpdateFailureReason.INVALID_PACKAGE
    ApkValidationError.UNREADABLE_APK,
    ApkValidationError.VERSION_NOT_NEWER,
    ApkValidationError.VERSION_MANIFEST_MISMATCH -> UpdateFailureReason.INTEGRITY_FAILED
}

/** Converte o estado atual da verificação/instalação na apresentação simples exibida ao usuário. */
internal fun presentUpdateState(
    state: UpdateCheckState,
    installedVersionName: String,
    playDistribution: Boolean = BuildConfig.PLAY_DISTRIBUTION,
): UpdatePresentation {
    val version = formatInstalledVersion(installedVersionName)
    return when (state) {
        UpdateCheckState.NotConfigured -> UpdatePresentation(
            versionLabel = version,
            statusMessage = if (playDistribution) UPDATE_FROM_PLAY_MESSAGE else UPDATE_NOT_CONFIGURED_MESSAGE,
            statusTone = UpdateStatusTone.GRAY,
            isChecking = false,
            progressFraction = null,
            installAction = null,
            showCheckButton = false,
            checkButtonLabel = "",
            checkButtonEnabled = false,
            showPrivacyNote = false,
        )

        UpdateCheckState.Idle -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_IDLE_MESSAGE,
            statusTone = UpdateStatusTone.GRAY,
            isChecking = false,
            progressFraction = null,
            installAction = null,
            showCheckButton = true,
            checkButtonLabel = "Procurar atualização",
            checkButtonEnabled = true,
            showPrivacyNote = true,
        )

        UpdateCheckState.Checking -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_CHECKING_MESSAGE,
            statusTone = UpdateStatusTone.GRAY,
            isChecking = true,
            progressFraction = null,
            installAction = null,
            showCheckButton = true,
            checkButtonLabel = "Procurar atualização",
            checkButtonEnabled = false,
            showPrivacyNote = true,
        )

        UpdateCheckState.UpToDate -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_UP_TO_DATE_MESSAGE,
            statusTone = UpdateStatusTone.GREEN,
            isChecking = false,
            progressFraction = null,
            installAction = null,
            showCheckButton = true,
            checkButtonLabel = "Procurar atualização",
            checkButtonEnabled = true,
            showPrivacyNote = true,
        )

        is UpdateCheckState.Available -> {
            val candidateName = state.update.versionName.trim()
            UpdatePresentation(
                versionLabel = version,
                statusMessage = "Versão nova disponível: $candidateName",
                statusTone = UpdateStatusTone.ORANGE,
                isChecking = false,
                progressFraction = null,
                installAction = UpdateInstallAction(
                    title = "Atualizar para $candidateName",
                    hint = UPDATE_INSTALL_HINT,
                    buttonLabel = UPDATE_BUTTON_UPDATE_NOW,
                    kind = UpdateActionKind.START_UPDATE,
                ),
                showCheckButton = true,
                checkButtonLabel = "Procurar atualização",
                checkButtonEnabled = true,
                showPrivacyNote = false,
            )
        }

        is UpdateCheckState.Preparing -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_PREPARING_MESSAGE,
            statusTone = UpdateStatusTone.GRAY,
            isChecking = true,
            progressFraction = null,
            installAction = null,
            showCheckButton = false,
            checkButtonLabel = "",
            checkButtonEnabled = false,
            showPrivacyNote = false,
        )

        is UpdateCheckState.Downloading -> {
            val (message, fraction) = formatDownloadProgress(state.bytesDownloaded, state.totalBytes)
            UpdatePresentation(
                versionLabel = version,
                statusMessage = message,
                statusTone = UpdateStatusTone.GRAY,
                isChecking = true,
                progressFraction = fraction,
                installAction = null,
                showCheckButton = false,
                checkButtonLabel = "",
                checkButtonEnabled = false,
                showPrivacyNote = false,
            )
        }

        is UpdateCheckState.Verifying -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_VERIFYING_MESSAGE,
            statusTone = UpdateStatusTone.GRAY,
            isChecking = true,
            progressFraction = null,
            installAction = null,
            showCheckButton = false,
            checkButtonLabel = "",
            checkButtonEnabled = false,
            showPrivacyNote = false,
        )

        is UpdateCheckState.NeedsPermission -> UpdatePresentation(
            versionLabel = version,
            statusMessage = if (state.permissionStillDenied) {
                UPDATE_PERMISSION_STILL_DENIED_MESSAGE
            } else {
                UPDATE_PERMISSION_TITLE
            },
            statusTone = UpdateStatusTone.ORANGE,
            isChecking = false,
            progressFraction = null,
            installAction = UpdateInstallAction(
                title = UPDATE_PERMISSION_TITLE,
                hint = UPDATE_PERMISSION_HINT,
                buttonLabel = UPDATE_PERMISSION_BUTTON_LABEL,
                kind = UpdateActionKind.OPEN_PERMISSION,
            ),
            showCheckButton = true,
            checkButtonLabel = "Procurar atualização",
            checkButtonEnabled = true,
            showPrivacyNote = false,
        )

        is UpdateCheckState.AwaitingConfirmation -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_AWAITING_CONFIRMATION_MESSAGE,
            statusTone = UpdateStatusTone.ORANGE,
            isChecking = false,
            progressFraction = null,
            installAction = null,
            showCheckButton = true,
            checkButtonLabel = "Tentar de novo",
            checkButtonEnabled = true,
            showPrivacyNote = false,
        )

        is UpdateCheckState.Installed -> UpdatePresentation(
            versionLabel = version,
            statusMessage = UPDATE_INSTALLED_MESSAGE,
            statusTone = UpdateStatusTone.GREEN,
            isChecking = false,
            progressFraction = null,
            installAction = null,
            showCheckButton = true,
            checkButtonLabel = "Procurar atualização",
            checkButtonEnabled = true,
            showPrivacyNote = false,
        )

        is UpdateCheckState.Failed -> {
            val message = when (state.kind) {
                UpdateErrorKind.NETWORK -> UPDATE_NETWORK_ERROR_MESSAGE
                UpdateErrorKind.SECURITY_REJECTED -> UPDATE_SECURITY_REJECTED_MESSAGE
                UpdateErrorKind.EXPIRED -> UPDATE_EXPIRED_MESSAGE
                UpdateErrorKind.OUT_OF_VALIDITY -> UPDATE_OUT_OF_VALIDITY_MESSAGE
            }
            val tone = when (state.kind) {
                UpdateErrorKind.OUT_OF_VALIDITY -> UpdateStatusTone.GRAY
                else -> UpdateStatusTone.RED
            }
            UpdatePresentation(
                versionLabel = version,
                statusMessage = message,
                statusTone = tone,
                isChecking = false,
                progressFraction = null,
                installAction = null,
                showCheckButton = true,
                checkButtonLabel = "Tentar de novo",
                checkButtonEnabled = true,
                showPrivacyNote = false,
            )
        }

        is UpdateCheckState.InstallFailed -> UpdatePresentation(
            versionLabel = version,
            statusMessage = formatInstallFailureMessage(state.reason),
            statusTone = UpdateStatusTone.RED,
            isChecking = false,
            progressFraction = null,
            installAction = null,
            showCheckButton = true,
            checkButtonLabel = "Tentar de novo",
            checkButtonEnabled = true,
            showPrivacyNote = false,
        )
    }
}
