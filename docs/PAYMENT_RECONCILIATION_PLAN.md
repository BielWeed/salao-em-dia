# Reconciliação comercial — próximo incremento

> Registro histórico (16/09/2026): documento anterior à mudança de nome para Salão em Dia e à substituição do backend Supabase e cobrança online pela ativação offline (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). As referências abaixo a webhook, provedor, faturas/preapproval, RLS e servidor refletem o estado da época.

Execução autorizada pelo plano principal. Nenhum pagamento, email ou deploy real será efetuado. Contratos são validados com fixtures e PostgreSQL isolado; sandbox continua obrigatório antes da cobrança.

1. Normalizar recursos obtidos por GET autenticado do provedor, nunca o status fornecido no webhook. Conferir conta recebedora, moeda, preço exato, referência da intenção e cadeia de recursos: fatura/preapproval/pagamento mensal; pedido/preferência/pagamento vitalício.
2. Persistir contribuição por pagamento, com vínculo imutável à intenção e à fatura quando mensal. Ordenação é por recurso, não por assinatura inteira. Repetição não estende período; empate com conteúdo conflitante falha fechado. Aplicação e marcação de evento são uma transação.
3. Autorização do mandato não concede período. Pagamento mensal aprovado concede somente o intervalo identificado pela fatura: `debit_date` até um mês calendário em UTC, preservando hora e limitando ao último dia do mês quando necessário. Essa regra técnica será explicitada na oferta antes do piloto; não há cobrança nesta execução.
4. Qualquer reembolso ou chargeback remove a contribuição desse pagamento. Pagamento recusado/pendente e cancelamento da recorrência não apagam outro período quitado. Recalcular pelos demais pagamentos válidos. Bloqueio administrativo e dispositivo revogado nunca são revertidos por pagamento.
5. A licença vitalícia exige pagamento integral aprovado e sem reembolso. A intenção local fornece estabelecimento/dispositivo/plano/valor. IDs do cliente não são aceitos do payload do webhook.
6. Recursos ainda sem vínculo verificável permanecem pendentes, sem concessão. Não repetir POST de checkout incerto. Reconsulta privilegiada é distinta de nova cobrança.
7. Substituir o caminho legado de aplicação para impedir concessão paralela. Testar RLS, concorrência, duplicatas, eventos invertidos, reversões, preço/moeda/referência divergentes, rollback e licença única.

Este plano não altera preço fundador (1990 centavos) nem define preço vitalício. Prazo offline não pode extrapolar o período pago até política comercial explícita; a validação do cache existente permanece conservadora.
