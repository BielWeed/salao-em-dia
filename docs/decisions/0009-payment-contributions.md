# 0009 — Contribuição financeira por pagamento

> **Status:** substituído em 15/12/2026 pela venda única sem servidor (docs/superpowers/specs/2026-12-15-ativacao-offline-design.md).

O banco mantém snapshot versionado por payment ID e vínculo imutável com intenção, fatura e período. Eventos antigos não sobrescrevem o snapshot; empate conflitante falha fechado. A mesma entrega ou outra entrega do mesmo recurso não estende a licença.

Autorização de mandato não é pagamento. Mensal usa data da fatura mais um mês calendário em UTC, com limite no último dia do mês. Só períodos que já começaram e cobrem o presente podem conceder. Período futuro fica pendente para reconsulta após começar. O vencimento não atravessa lacunas futuras não pagas. Qualquer reembolso remove aquela contribuição; outra contribuição paga continua válida.

RPCs usam locks perfil → estabelecimento → intenção → evento, compatíveis com trial e checkout. Estado financeiro, assinatura/licença e evento processado são uma transação. Bloqueio administrativo e dispositivo revogado nunca são desfeitos por webhook. A antiga aplicação por watermark de assinatura perdeu permissão `service_role`.

Webhook e operador explícito compartilham normalizador e aplicação. Chamadas ao provedor são GET autenticado, com origem fixa, sem redirects, timeout e resposta limitada. Configuração inclui conta recebedora confiável; corpo do webhook nunca é prova de preço, titularidade ou status.

Permanece necessária validação sandbox dos formatos e revisão comercial da política antes de cobrança. Não foi criado mecanismo de cobrança nem repetição de POST em caso de checkout incerto. A licença assinada já entregue pode permanecer utilizável offline até sua expiração; vitalícia só observa revogação quando reconecta.
