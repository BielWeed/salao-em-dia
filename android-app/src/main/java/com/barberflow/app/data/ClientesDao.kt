package com.barberflow.app.data

import androidx.room.Dao
import androidx.room.Query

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
    /** Todos os clientes e todas as linhas de conversa (marcadores inclusive), para checar se um nome já é de outra pessoa. */
    @Query("SELECT * FROM clients") suspend fun allClients(): List<ClientEntity>
    @Query("SELECT * FROM messaging_bindings") suspend fun allMessagingBindings(): List<MessagingBindingEntity>
    @Query("UPDATE clients SET phone=:phone WHERE id=:id") suspend fun updateClientPhone(id: String, phone: String): Int
    @Query("UPDATE clients SET source=:source WHERE id=:id") suspend fun updateClientSource(id: String, source: String?): Int
}
