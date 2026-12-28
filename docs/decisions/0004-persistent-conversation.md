# ADR 0004 — conversa persistente e resultado de envio incerto

> **Status:** implementação transacional preservada; o simulador e o catálogo de demonstração foram removidos da interface (`FakeMessagingAdapter` ficou só nos testes) e o coordenador já opera integrado às notificações reais (validação física pendente — ver [ADR-0010](0010-operational-conversation-binding.md) e [ADR-0011](0011-bounded-recovery-and-onboarding.md)).

Sessão Room, deduplicação de entrada, reserva e criação de outbox compartilham a mesma transação SQLite. A máquina pura produz intenção de confirmação; somente o coordenador pode responder “confirmado” depois da reserva transacional.

A migração 2→3 acrescenta sessões sem apagar catálogo, agenda ou filas. Pausa persistida é obrigatória e ausência de configuração significa pausado. Mensagens recebidas não podem reativar uma conversa sob atendimento humano.

A migração 3→4 acrescenta modo de operação (reserva, cancelamento, reagendamento) e o identificador da reserva alvo. Consulta e alterações restringem-se ao cliente vinculado à conversa; a confirmação revalida titularidade e situação do agendamento dentro da transação. Reagendamento preserva duração original e somente substitui o intervalo quando o novo horário está disponível. A chave persistida da operação impede que repetição tardia reverta uma alteração posterior. Um comando de seleção inválido descarta a revisão anterior para impedir confirmação do alvo errado.

O envio é separado da transação de negócio: a outbox muda de PENDING para UNCERTAIN antes do efeito externo. Sucesso aceito pelo adaptador vira SENT; falha conhecida vira FAILED; interrupção ou resultado desconhecido permanece UNCERTAIN, sem repetição automática. Isso evita duplicações inseguras mas não garante entrega. Retry automático, confirmação de entrega e reconciliação operacional permanecem pendentes.

Cada entrada nova substitui respostas ainda PENDING da conversa na mesma transação; entradas duplicadas não invalidam sua resposta. Transferência humana e retomada cancelam pendências obsoletas, sem alterar evidências SENT/FAILED/UNCERTAIN. A transferência não enfileira confirmação automática enquanto HUMAN bloqueia o envio.

O aplicativo usa esse fluxo somente no simulador claramente identificado, com FakeMessagingAdapter. Uma confirmação nesse simulador cria uma reserva local real do cliente escolhido. Catálogos de demonstração são opt-in, rotulados e separados por IDs. A integração do coordenador com notificações reais continua pendente.
