# Roadmap e estado dos portões

> Atualização 15/12/2026: o produto passou a operação sem servidor, com ativação offline permanente ou com prazo; a fase 5 (Auth, licença, trial e RLS no Supabase) foi substituída pela ativação offline por código ([`docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`](superpowers/specs/2026-12-15-ativacao-offline-design.md)). **Aviso:** esta página inteira (tabela, atualizações de set/2026 e portões A–F) é mantida apenas como registro histórico de setembro/2026 — consulte [`PROXIMO-PASSO.md`](../PROXIMO-PASSO.md) e [`docs/RELEASE_CHECKLIST.md`](RELEASE_CHECKLIST.md) para o estado atual.

Estados são atualizados apenas com evidência de build/teste. Documentação criada não implica implementação.

Atualização após os testes guiados de 16/09: [continuidade do produto atual](CURRENT_PRODUCT_FOLLOWUP.md) registra o trial exibido no aparelho e os relatos/capturas de agendamento, cancelamento e reagendamento. As pendências físicas abaixo descrevem o checkpoint anterior e não devem apagar essa evidência parcial. O próximo incremento é melhorar menus e mensagens com etiquetas visuais. A pesquisa de [mensageria por QR/enquetes](FUTURE_QR_MESSAGING.md) foi explicitamente adiada; não bloqueia o adaptador atual.

Incremento 0.2.0: menus numerados e editor implementados, 269 testes Android e lint aprovados, APK instalado por atualização com hash conferido. [Relatório e pendências físicas do incremento](MESSAGES_VALIDATION_2026-09-16.md).

| Fase | Entrega | Estado local em 16/09/2026 |
|---|---|---|
| 0 | Fundação, projeto, CI, scripts e documentação | Build local reproduzido; CI configurada, execução remota pendente |
| 1 | Spike e integração operacional de notificações/RemoteInput | Testes automatizados e APK; PENDING_PHYSICAL_VALIDATION |
| 2 | Domínio e persistência local | Catálogo/agenda/conflitos/lembretes/auditoria testados; migrações até Room8 |
| 3 | Motor determinístico e outbox | Implementado/testado, com atendimento humano e retry limitado |
| 4 | Aplicativo operacional | Fluxos locais implementados; revisão visual/física pendente |
| 5 | Auth, licença, trial, dispositivos e RLS | Contratos e banco local testados; Supabase hospedado/Keystore físico pendentes |
| 6 | Contrato Mercado Pago e webhooks | Implementado/testado localmente; sandbox e credenciais pendentes |
| 7 | Confiabilidade e operação | Backup, recuperação limitada, diagnóstico, métricas e atualização implementados; canal físico pendente |
| 8 | Qualidade, CI e segurança | 233 testes Android e lint sem erros na árvore final; banco isolado testado; stack Supabase integral indisponível |
| 9 | Preparação comercial | Documentos e piloto preparados; assinatura, jurídico e piloto externos pendentes |

## Portões

- **A — Fundação:** build e testes básicos reproduzíveis.
- **B — Mensageria:** fake testado, Android compilado, APK debug e roteiro físico; teste real nunca presumido.
- **C — Agendamento:** persistência/máquina testadas; conflito, cancelamento e reagendamento.
- **D — Aplicativo:** fluxos administrativos funcionais e estados de erro.
- **E — Comercial:** licença local/RLS verificadas; Mercado Pago contratual, com validação externa identificada.
- **F — RC:** todas as verificações verdes, APK e checklist; bloqueios externos listados.

O resultado dos comandos em `VALIDATION_2026-09-16.md` e no relatório final sustenta cada portão. Requisitos locais de A, B, C, D e E têm evidência; B e D não significam teste físico/visual aprovado. F permanece condicionado às verificações externas: stack Supabase integral, aparelho, assinatura e distribuição comercial não foram validados.

## Pós-MVP

Somente após os portões: backup remoto opt-in, publicação em loja, observabilidade consentida e eventual adaptador oficial de mensageria.
