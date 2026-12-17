package com.barberflow.app.instalacao

/**
 * Guia de acesso a notificações (lógica pura, sem dependências Android).
 *
 * Cobre dois problemas medidos em aparelho real:
 * - No Xiaomi/HyperOS, após atualizar o app o serviço de notificações pode ficar desconectado e
 *   fechar/abrir o app não reconecta — é preciso desligar e ligar novamente o acesso nas Configurações.
 * - No Android 13+ (API 33+), apps instalados por arquivo (fora da loja) recebem bloqueio de
 *   "Configurações restritas" ao tentar ligar o acesso, exigindo liberar primeiro em Informações do app.
 */
enum class NotificationAccessProblem { NONE, PERMISSION_MISSING, DISCONNECTED }

fun notificationAccessProblem(permission: Boolean, connected: Boolean): NotificationAccessProblem = when {
    !permission -> NotificationAccessProblem.PERMISSION_MISSING
    !connected -> NotificationAccessProblem.DISCONNECTED
    else -> NotificationAccessProblem.NONE
}

fun notificationAccessTitle(problem: NotificationAccessProblem): String = when (problem) {
    NotificationAccessProblem.PERMISSION_MISSING -> "Como liberar as notificações"
    NotificationAccessProblem.DISCONNECTED -> "Como religar o serviço"
    NotificationAccessProblem.NONE -> ""
}

fun notificationAccessSteps(problem: NotificationAccessProblem, sdkInt: Int): List<String> = when (problem) {
    NotificationAccessProblem.PERMISSION_MISSING -> buildList {
        add("Toque em “Abrir acesso a notificações” e ligue o Salão em Dia.")
        if (sdkInt >= 33) {
            add("Se aparecer “Acesso negado ao app”, toque em Fechar e depois em “Abrir informações do app”.")
            add("Toque nos três pontinhos (⋮) no canto de cima e em “Permitir configurações restritas”. Confirme com seu PIN ou digital.")
            add("Volte em “Abrir acesso a notificações” e ligue o Salão em Dia.")
        }
    }
    NotificationAccessProblem.DISCONNECTED -> listOf(
        "Toque em “Abrir acesso a notificações”.",
        "Desligue o Salão em Dia e ligue de novo. Se pedir, toque em Permitir.",
        "Volte para o app: em alguns segundos o serviço aparece como conectado.",
    )
    NotificationAccessProblem.NONE -> emptyList()
}
