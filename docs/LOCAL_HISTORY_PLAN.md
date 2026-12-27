# Lembretes e auditoria locais

> Registro histórico (16/09/2026): documento anterior à mudança de nome para Salão em Dia e à substituição do backend Supabase pela ativação offline (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). As referências abaixo a Room 8, tela Acompanhamento e divisão de territórios refletem aquele incremento.

Lacunas da Fase2 confirmadas pelo diretor. Implementar após o marco Room7, em commit separado.

1. Room8: lembrete estável relacionado a agendamento, prazo UTC e estado PENDING/DONE/CANCELLED; chave única de solicitação evita duplicação. Evento de auditoria somente tipo, identificador interno do agendamento e instante, sem texto livre ou dados pessoais completos.
2. BookingStore grava evento na mesma transação de reserva/cancelamento/reagendamento. Replay não duplica auditoria; falha de auditoria reverte mutação. Cancelamento/reagendamento cancelam lembretes pendentes para não manter aviso do horário anterior.
3. ReminderStore permite criação explícita somente para reserva confirmada futura, com vencimento entre agora e o início. Idempotência por chave e rejeição de payload divergente. Concluir/cancelar não revive um lembrete encerrado.
4. Tela Acompanhamento: selecionar agendamento futuro, informar antecedência, criar aviso local e ver pendentes/vencidos/concluídos. Operador marca feito/cancelado; confirmação para cancelamento. Mostrar histórico local de operações. Não há envio WhatsApp nem alarme de segundo plano; a tela explica esse limite.
5. Exportação inclui lembretes/auditoria; restauração aceita versão8 mas não reativa esses registros, substituindo somente catálogo/agenda como antes. Migrações antigas preservam dados. Testes de rollback, idempotência, prazo, cancelamento/reagendamento e migração7_8, seguidos de suíte completa e revisão independente.

Agente: AppDatabase, LocalDataTransfer, Room8/schema e testes de dados. Coordenador: nova tela e integração em OperationalApp, testes/Gradle e documentação. Nenhum conflito de edição. Cronograma de lembretes externos não integra este incremento.

Fechamento técnico obrigatório: coordenador integra Hilt no bootstrap Android, mantendo motor independente. Versão2.52 existe na release oficial e exige KSP mínimo1.9.24-1.0.20; projeto usa2.0.21-1.0.28. Compatibilidade concreta deve ser provada pelo Gradle, não presumida. Território separado: Gradle, Manifest, Application/Module, MainActivity e assinatura de OperationalApp. Não alterar dados pelo grafo.
