# Plano ponta a ponta — Barber Flow

> Registro histórico (19/09/2026): este documento e os arquivos em `docs/plano/passos/` são anteriores à mudança de nome para Salão em Dia e à transição para venda única offline sem servidor (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). Referências a Barber Flow, Supabase, trial e Mercado Pago refletem o plano da época.

Criado em 19/09/2026 pela galeria ZCode (execução `1336ad74141e46a48403709f7e669eaf`),
no modo **ponta a ponta sobre projeto existente**, com aprovação do dono. Os passos foram
derivados das pendências reais registradas em `PROXIMO-PASSO.md`, `docs/ROADMAP.md` e
`docs/DEFINITION_OF_DONE.md` — nenhuma pendência foi inventada nem descartada.

## Visão

Barber Flow é um aplicativo Android offline-first (Kotlin/Compose + Room) para agendamento
determinístico em barbearias, respondendo clientes pelo WhatsApp Business através de acesso a
notificações com consentimento explícito e licença válida. Dados de agendamento permanecem
locais; o backend Supabase mínimo cuida de conta, trial, licença assinada, dispositivos,
assinaturas e eventos de pagamento (Mercado Pago).

Estado atual: versão 0.3.0/código 4 preparada (jornada semanal, calendário, login e menu
lateral), 280+ testes JVM verdes, lint e build aprovados. O produto não está pronto para
comercialização: restam validações físicas no aparelho, sandbox do Mercado Pago, assinatura de
release, revisão jurídica e piloto.

Objetivo deste plano: levar o projeto do estado atual até o **portão F (release candidato)** do
roadmap, com cada etapa só marcada como concluída mediante evidência datada, conforme a
definição de pronto do projeto.

## Arquiteturas da galeria escolhidas

As quatro arquiteturas abaixo já estão instaladas neste repositório (instalação em
`somente-instalar`, commit `8478a22`) e são usadas conforme a natureza de cada passo:

| Slug | Papel neste plano | Entrada no ZCode |
|---|---|---|
| `feature-dev` | Validações no aparelho e correções pontuais de defeitos encontrados (explorar, propor, implementar, revisar). | `/feature-dev` |
| `cc-sdd` | Trabalho especificado com revisor e investigador em paralelo: matriz física de mensagens e correções difíceis. | Fluxo cc-sdd (especificação → tarefas → implementação com revisão) |
| `github-spec-kit` | Integrações contratuais e processos técnicos que exigem requisitos/design/tarefas formais: Mercado Pago sandbox, assinatura de release. | `/spec-init`, `/spec-requirements`, `/spec-design`, `/spec-tasks`, `/spec-impl` |
| `bmad-method` | Etapas de negócio e fechamento: jurídico, piloto e release candidato (personas analista, PM, UX, arquiteto, dev). | `/bmad-method` e personas `bmad-analyst`, `bmad-pm`, `bmad-architect`, `bmad-dev` |

O dono optou por **não instalar** arquiteturas adicionais nesta sessão (superpowers e
code-modernization permanecem fora).

## Guia de uso por trabalho restante (pesquisa de 20/09/2026)

Pesquisa profunda com 4 subagentes (estado de setembro/2026, fontes públicas) confirmou com
aprovação do dono: **nenhuma arquitetura nova supera as já instaladas nesta fase**. O mapa
abaixo orienta qual ferramenta usar em cada tipo de trabalho que falta — quando a dúvida
persistir, vale mais execução direta do que ritual de especificação:

| Trabalho | Usar | Observações |
|---|---|---|
| Validações físicas residuais (C3, C1, D1-reteste), polimento de textos | Nenhum framework | Procedimento determinístico: execução direta com `adb-copiloto` + runbook. |
| Onboarding guiado sem ADB (feature média de produto) | `/feature-dev` | Ressalvas da pesquisa: revisores não executam `git diff`/testes (bug #4235 do catálogo oficial) — rodar a suíte JVM na conversa principal após a revisão; 2 exploradores bastam; pedir explicitamente suspeitas de menor confiança. |
| Mercado Pago sandbox (passo 4) | `github-spec-kit` em fluxo mínimo | `/spec-init` → requisitos → design → tarefas → implementação; pular constituição nova e extensões. |
| Assinatura de release (passo 5) | Runbook (sem spec pesada) | Procedimento determinístico; só use spec formal se o dono quiser requisitos registrados. |
| Passos 6–7 (jurídico, piloto, portão F) | `bmad-method` | Como já mapeado na tabela de passos. |

Avisos de manutenção das arquiteturas já instaladas (da mesma pesquisa):

- `cc-sdd`: a instalação local é da geração v2 (comandos `spec-*`); o upstream está na v3
  (skills `kiro-*`, com implementador/revisor/auto-debug por tarefa). Não atualizar sem
  preparação nova por parte da galeria.
- `bmad-method`: não atualizar agora — instalador upstream em transição e v7 com quebras
  anunciadas; o loop autônomo (bmad-loop) não roda no Windows local.
- Disciplina adotada: após cada feature ou correção não trivial, registrar o aprendizado em
  `docs/solutions/` (ver o README da pasta) — captura o único valor comprovado do padrão
  "compound engineering" sem instalar plugin nenhum.

## Resumo dos passos

| Passo | Título | Arquitetura |
|---|---|---|
| 1 | Validação no aparelho da versão 0.3.0 | `feature-dev` |
| 2 | Fluxo de reserva real com catálogo e horários reais | `feature-dev` |
| 3 | Matriz física completa das mensagens WhatsApp | `cc-sdd` |
| 4 | Mercado Pago em sandbox ponta a ponta | `github-spec-kit` |
| 5 | Assinatura de release e canal de atualização | `github-spec-kit` |
| 6 | Revisão jurídica e piloto controlado | `bmad-method` |
| 7 | Fechamento do portão F — release candidato | `bmad-method` |

## Regras de segurança do projeto (valem para todos os passos)

- Aparelho de uso do dono: **nunca** `connectedDebugAndroidTest`, `uninstall`, `pm clear` ou
  reset de dados. Atualização somente com `adb install -r`, conferindo antes a preservação de
  conta, licença e registros.
- Trabalhar **somente na branch de trabalho** (`codex/jornada-navegacao`). Integração à `main`
  somente no passo 7, com revisão de históricos e autorização explícita do dono.
- Nenhum segredo (chaves Supabase sensíveis, credenciais Mercado Pago, chave privada de
  licença) em código, Gradle, APK, logs ou commits; segredos ficam em ambiente de backend
  protegido.
- Estado de cada entrega só pode ser `CONCLUÍDO`, `CONCLUÍDO COM VALIDAÇÕES EXTERNAS
  PENDENTES` ou `BLOQUEADO`, sempre com evidência datada (teste automatizado, saída de
  comando, inspeção registrada ou teste físico documentado).
- Documentação criada não implica implementação; validação presencial do dono não é presumida
  a partir de testes de unidade ou emulador.

## Critérios de conclusão do plano

O plano termina quando **todos** os itens abaixo têm evidência registrada:

1. UI da 0.3.0 validada visualmente no aparelho (menu, login, calendário, relógio, teclado,
   rotação, fonte ampliada) e defeito da mensagem duplicada confirmado corrigido pelo dono.
2. Instalação por atualização preservando conta, licença e registros; fluxo de reserva real
   (saudação, seleção, confirmação, cancelamento, reagendamento) executado com dados reais.
3. Matriz física de mensagens WhatsApp executada (vínculo, consentimento, licença, RemoteInput,
   cenários de bateria), encerrando o estado `PENDING_PHYSICAL_VALIDATION` da fase 1 do roadmap.
4. Mercado Pago sandbox validado ponta a ponta: credenciais emitidas, segredos em Edge
   Functions, webhook autêntico/idempotente/tolerante a reordenação, trial, checkout e
   recuperação de checkout testados em sandbox.
5. APK/AAB de release assinado com keystore controlado por humano, hash registrado e checklist
   de release preenchido.
6. Privacidade e termos revisados juridicamente e piloto executado conforme `docs/PILOT_PLAN.md`.
7. Portão F fechado: verificações verdes, integração à `main` autorizada pelo dono e release
   candidato declarado com estado honesto conforme a definição de pronto.
