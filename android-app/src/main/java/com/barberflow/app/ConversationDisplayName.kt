package com.barberflow.app

import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity

/**
 * O nome que aparece para uma conversa (nunca o código técnico `wa:...`). Morava em OperationalConversationsPanel.kt, que saiu
 * quando as conversas passaram para Clientes; ficou porque RobotStatusTest confere a regra de nome por aqui.
 */
internal fun conversationDisplayName(conversation: MessagingBindingEntity, client: ClientEntity?): String =
    safeConversationName(conversation, client)
