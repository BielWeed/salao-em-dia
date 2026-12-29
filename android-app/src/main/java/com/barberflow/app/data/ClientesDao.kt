package com.barberflow.app.data

import androidx.room.Dao
import androidx.room.Query

/**
 * Projeção mínima de `messaging_bindings` + `conversation_sessions` para o resumo do `RobotStatus`.
 *
 * Linhas com `blocked = true` chegam agregadas numa única linha (`rowCount = COUNT(*)`).
 * Linhas com `blocked = false` trazem apenas conversas pausadas, em corta-loop, em `HUMAN` ou com `clientId` compartilhado.
 */
data class RobotStatusAttentionRow(
    val blocked: Boolean,
    val clientId: String?,
    val paused: Boolean,
    val invalidStreak: Int,
    val pausedAt: Long,
    val sessionStep: String?,
    val rowCount: Int,
)

/**
 * Consultas da tela Clientes com conversas (cliente, horários, conversas e contatos do celular).
 *
 * NÃO cria entidade nem coluna: só lê e escreve nas tabelas que já existem. Por isso o banco continua na versão 15 e o
 * identity hash do Room não muda (DAO não entra nele). Está num arquivo à parte para ser copiado como está para o Salão em
 * Dia e a Adega Flow, que têm versões diferentes do banco.
 */
@Dao interface ClientesDao {
    /** Todas as linhas de horário do cliente, de qualquer estado (passado, futuro, cancelado). Quem tem alguma não pode ser removido. */
    @Query("SELECT COUNT(*) FROM appointments WHERE clientId=:clientId") suspend fun appointmentRowCount(clientId: String): Int
    /** Chaves de lembretes não cancelados no intervalo [de] (inclusive) até [ate] (exclusive), pelo índice único de `requestKey`. */
    @Query("SELECT requestKey FROM reminders WHERE requestKey >= :de AND requestKey < :ate AND status != 'CANCELLED'") suspend fun reminderKeysInRange(de: String, ate: String): List<String>
    /** Os ids dos horários já gravados do cliente (para o desfazer distinguir horários marcados depois da importação). */
    @Query("SELECT id FROM appointments WHERE clientId=:clientId") suspend fun appointmentIds(clientId: String): List<String>
    /** Os ids dos horários não cancelados do cliente (mesmo critério do resto do app: só `CONFIRMED` conta como ativo). */
    @Query("SELECT id FROM appointments WHERE clientId=:clientId AND status='CONFIRMED'") suspend fun confirmedAppointmentIds(clientId: String): List<String>
    /** O próximo horário confirmado do cliente (mesma regra de `BarberDao.upcoming`: começa agora ou depois). */
    @Query("SELECT * FROM appointments WHERE clientId=:clientId AND status='CONFIRMED' AND startsAtEpochMs>=:now ORDER BY startsAtEpochMs,id LIMIT 1")
    suspend fun firstFutureConfirmed(clientId: String, now: Long): AppointmentEntity?
    @Query("DELETE FROM clients WHERE id=:id") suspend fun deleteClient(id: String): Int
    /** As conversas do cliente, INCLUSIVE as bloqueadas (`BarberDao.bindingsForClient` esconde as bloqueadas). */
    @Query("SELECT * FROM messaging_bindings WHERE clientId=:clientId ORDER BY conversationId") suspend fun bindingsOfClientAll(clientId: String): List<MessagingBindingEntity>
    @Query("DELETE FROM conversation_sessions WHERE clientId=:clientId") suspend fun deleteSessionsOfClient(clientId: String): Int
    @Query("SELECT COUNT(*) FROM conversation_sessions WHERE clientId=:clientId") suspend fun sessionCountOfClient(clientId: String): Int
    @Query("DELETE FROM messaging_bindings WHERE conversationId=:id") suspend fun deleteMessagingBinding(id: String): Int
    /** Marcadores de "bloquear antes de escrever": bloqueados e com `lastSeenAt = 0` (conversa de verdade sempre tem hora). */
    @Query("SELECT * FROM messaging_bindings WHERE blocked=1 AND lastSeenAt=0 ORDER BY conversationId") suspend fun contactPreBlocks(): List<MessagingBindingEntity>
    /** Clientes trazidos dos contatos: `source` é exatamente "contatos" ou começa com "contatos" + separador invisível (U+2063). */
    @Query("SELECT * FROM clients WHERE source = 'contatos' OR (source >= 'contatos\u2063' AND source < 'contatos\u2064') ORDER BY name, id")
    suspend fun clientsFromContacts(): List<ClientEntity>
    /**
     * Apenas o `source` de clientes trazidos dos contatos que ainda têm `nomeNoWhatsApp` ou `apelido` preenchido:
     * usa o índice de cobertura `index_clients_source` (exclui `'contatos'` puro e `'contatos\u2063\u2063\u2063...'`,
     * sem filtrar por `messaging_bindings` para preservar a detecção de ambiguidade entre homônimos).
     */
    @Query(
        "SELECT source FROM clients " +
            "WHERE source > 'contatos\u2063' AND source < 'contatos\u2064' " +
            "AND NOT (source >= 'contatos\u2063\u2063\u2063' AND source < 'contatos\u2063\u2063\u2064')",
    )
    suspend fun contactSourcesWithNames(): List<String>
    /** Busca clientes pelo `source` exato via `index_clients_source` após localizar um candidato único. */
    @Query("SELECT * FROM clients WHERE source = :source")
    suspend fun clientsBySource(source: String): List<ClientEntity>
    /** Todos os clientes e todas as linhas de conversa (marcadores inclusive), para checar se um nome já é de outra pessoa. */
    @Query("SELECT * FROM clients") suspend fun allClients(): List<ClientEntity>
    @Query("SELECT * FROM messaging_bindings") suspend fun allMessagingBindings(): List<MessagingBindingEntity>
    /**
     * Vínculos bloqueados (`blocked != 0`), usando duas buscas disjuntas (`blocked < 0` e `blocked > 0`) em
     * `index_messaging_bindings_blocked_lastSeenAt` com `UNION ALL` (sem `SCAN` de tabela e preservando valores crus não-1, como `2` e negativos).
     */
    @Query(
        "SELECT * FROM messaging_bindings WHERE blocked < 0 " +
            "UNION ALL " +
            "SELECT * FROM messaging_bindings WHERE blocked > 0",
    )
    suspend fun blockedMessagingBindings(): List<MessagingBindingEntity>
    /** Vínculos ativos (`blocked = 0`), usando `index_messaging_bindings_blocked_lastSeenAt`. */
    @Query("SELECT * FROM messaging_bindings WHERE blocked = 0")
    suspend fun activeMessagingBindings(): List<MessagingBindingEntity>
    /** Ids distintos de clientes com sessão aberta, usando o índice de cobertura `index_conversation_sessions_clientId`. */
    @Query("SELECT DISTINCT clientId FROM conversation_sessions")
    suspend fun sessionClientIds(): List<String>
    /** Vínculos pelos `conversationId` informados (quem chama checa `isEmpty()` e fatia em `chunked(500)`). */
    @Query("SELECT * FROM messaging_bindings WHERE conversationId IN (:ids)")
    suspend fun messagingBindingsByIds(ids: List<String>): List<MessagingBindingEntity>
    /** Ids distintos de clientes que possuem algum vínculo (ativo ou bloqueado) no lote informado (quem chama checa `isEmpty()` e fatia em `chunked(500)`). */
    @Query("SELECT DISTINCT clientId FROM messaging_bindings WHERE clientId IN (:clientIds)")
    suspend fun bindingClientIdsForClients(clientIds: List<String>): List<String>
    /** Vínculos ativos (`blocked = 0`) dos clientes no lote informado (quem chama checa `isEmpty()` e fatia em `chunked(500)`). */
    @Query("SELECT * FROM messaging_bindings WHERE clientId IN (:clientIds) AND blocked = 0")
    suspend fun bindingsForClients(clientIds: List<String>): List<MessagingBindingEntity>
    /**
     * Linhas enxutas para calcular `(needsYou, blocked)` sem ler `displayLabel`, `bookingKey`,
     * conversas ativas comuns nem sessões fora de `HUMAN` (como `COMPLETE`).
     *
     * Usa CTE + `UNION` (`dup_clients` e `matched_ids`) para eliminar a subconsulta correlacionada
     * `EXISTS` e o `LEFT JOIN` sobre todas as linhas ativas:
     * - Ramo 1 varre `blocked = 0` uma única vez para `paused != 0` ou `invalidStreak >= :loopBreakerLimit`.
     * - Ramo 2 dirige por `conversation_sessions.step = 'HUMAN'` (`index_conversation_sessions_step`)
     *   com `CROSS JOIN` em `messaging_bindings` por chave primária.
     * - Ramo 3 calcula `dup_clients` no índice de cobertura `index_messaging_bindings_clientId_blocked`
     *   (`+blocked = 0` evita temp B-tree para `GROUP BY` sem `ANALYZE`) e busca apenas os duplicados.
     * - O `UNION ALL` soma duas buscas disjuntas (`blocked < 0` e `blocked > 0`) no índice de cobertura
     *   `index_messaging_bindings_blocked_lastSeenAt` preservando valores crus não-zero (ex.: `2` e negativos).
     */
    @Query(
        "WITH dup_clients AS (" +
            "SELECT clientId FROM messaging_bindings " +
            "WHERE clientId IS NOT NULL AND +blocked = 0 " +
            "GROUP BY clientId HAVING COUNT(*) > 1" +
            "), " +
            "matched_ids AS (" +
            "SELECT conversationId FROM messaging_bindings " +
            "WHERE blocked = 0 AND (paused != 0 OR invalidStreak >= :loopBreakerLimit) " +
            "UNION " +
            "SELECT b.conversationId FROM conversation_sessions s " +
            "CROSS JOIN messaging_bindings b " +
            "WHERE s.step = 'HUMAN' AND b.conversationId = s.conversationId AND b.blocked = 0 " +
            "UNION " +
            "SELECT b.conversationId FROM dup_clients d " +
            "CROSS JOIN messaging_bindings b " +
            "WHERE b.clientId = d.clientId AND b.blocked = 0" +
            ") " +
            "SELECT b.blocked AS blocked, b.clientId AS clientId, b.paused AS paused, b.invalidStreak AS invalidStreak, " +
            "b.pausedAt AS pausedAt, s.step AS sessionStep, 1 AS rowCount " +
            "FROM matched_ids m " +
            "INNER JOIN messaging_bindings b ON b.conversationId = m.conversationId " +
            "LEFT JOIN conversation_sessions s ON s.conversationId = b.conversationId AND s.step = 'HUMAN' " +
            "UNION ALL " +
            "SELECT 1 AS blocked, CAST(NULL AS TEXT) AS clientId, 0 AS paused, 0 AS invalidStreak, " +
            "0 AS pausedAt, CAST(NULL AS TEXT) AS sessionStep, " +
            "(SELECT COUNT(*) FROM messaging_bindings WHERE blocked < 0) + " +
            "(SELECT COUNT(*) FROM messaging_bindings WHERE blocked > 0) AS rowCount",
    )
    suspend fun robotStatusAttentionRows(loopBreakerLimit: Int): List<RobotStatusAttentionRow>
    @Query("UPDATE clients SET phone=:phone WHERE id=:id") suspend fun updateClientPhone(id: String, phone: String): Int
    @Query("UPDATE clients SET source=:source WHERE id=:id") suspend fun updateClientSource(id: String, source: String?): Int
}
