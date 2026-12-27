# Plano de retomada — 15/09/2026

> Registro histórico (15/09/2026): documento anterior à mudança de nome para Salão em Dia e à remoção do backend Supabase (15/12/2026; o produto passou a venda única offline, com script atual `.\scripts\salao-em-dia.ps1 check` e sem Deno/pgTAP). Ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`.

Autorização: execução direta e isolamento aprovados pelo proprietário nesta conversa.
Origem preservada: `C:/Users/Gabriel/Documents/agente zcode`.
O estado anterior era uma fundação incompleta, sem APK local e com conflitos de cópia.

## Entregas e critérios

- [x] Copiar somente Barber Flow para repositório próprio, sem alterar a origem.
- [x] Resolver conflitos textuais e wrapper Windows na cópia.
- [x] Fundação: Gradle testDebugUnitTest, lintDebug e assembleDebug com SDK local.
- [x] Agendamento: catálogo persistente, intervalo válido, reserva idempotente, concorrência, cancelamento e reagendamento testados em Room.
- [x] Mensageria: parsing defensivo, dedupe persistente, consentimento e pausa persistentes, resposta de teste RemoteInput e diagnósticos seguros. Teste físico permanece pendente.
- [x] Motor local: pausa/atendimento humano, datas, transações de conversa/reserva/outbox, consulta, cancelamento e reagendamento no simulador; migrações Room até v4 testadas.
- [ ] Mensageria operacional: integração local e backoff sem efeito implementados com vínculo explícito, gates de licença/consentimento, snapshot atual, outbox e limite persistente. Resta validação física; não declarar operação automática comprovada no WhatsApp.
- [x] Aplicativo: substituir controles decorativos por catálogo/agenda reais e estado persistente; exportação/exclusão com confirmação. Validação visual externa pendente.
- [x] Backend: impedir adulteração de trial, autenticar webhooks, processar pagamentos de modo idempotente e validar RLS em banco local. Checkout e vínculo financeiro têm testes locais; validação externa e recuperação de checkout sem recurso persistido permanecem pendentes.
- [x] Componentes comerciais isolados: verificador ES256 Android e criação privilegiada/idempotente de checkout backend, com testes locais. Não equivalem à operação comercial integrada.
- [x] Conta Android: cadastro/login/refresh/logout, sessão cifrada, recuperação de barbearia/dispositivo, ativação de trial, cache verificado e tela de checkout; contratos e falhas testados localmente.
- [x] Reconciliação local: recursos autenticados normalizados, contribuição por pagamento, licença transacional, estornos, eventos fora de ordem, concorrência e operador de pendências sem nova cobrança.
- [ ] Comercial integrado: autorização do motor, transferência idempotente de aparelho e recuperação de checkout pronto implementadas e testadas localmente; validação sandbox permanece pendente. Checkout sem recurso persistido ainda exige investigação privilegiada.
- [x] Backup: restauração transacional de catálogo/agenda, rejeição de arquivos inválidos, preservação histórica e automação pausada; exportação completa com aviso de limites.
- [x] Recuperação local: retry limitado de ausência comprovada de efeito, prazo persistido e retomada com novo snapshot sem repetir transição; não há garantia de bombeamento autônomo após reboot.
- [x] Onboarding local: primeira abertura, prontidão de cadastros, atalhos, término persistido e reabertura; agenda continua acessível sem conta ou automação. Inspeção visual física pendente.
- [x] Diagnóstico local: tela Saúde e exportação agregada sem dados pessoais, com testes de conteúdo e estados. SAF físico pendente.
- [x] Operação local: métricas consentidas separadas do simulador, manifesto de atualização assinado e mensagens/timeout configuráveis, com testes e migração Room7. Canal e instalação físicos pendentes.
- [x] Entidades restantes: lembretes locais e auditoria de agendamento, com transações, replay, migração Room8, restauração e acompanhamento testados. Lembretes são conferidos na tela, sem alarme ou envio proativo.
- [x] Pacote local para validação: revisão independente, comandos/evidências, APK, hash e lista única de pendências externas em FINAL_REPORT_2026-09-16.md. PortãoF comercial continua aberto.

## Separação de trabalho

Coordenador: isolamento, scripts/Gradle, motor, interface e validação integrada.
Agente domínio: domain/data e testes correspondentes.
Agente mensageria: messaging e seus testes.
Agente backend: supabase/contracts e seus testes.
Nenhum deploy, mensagem externa, cobrança ou instalação física nesta execução.

## Verificação

Windows: `./scripts/barber-flow.ps1 check` com JAVA_HOME compatível e SDK em local.properties.
Backend: testes Deno e contratos Python; pgTAP requer PostgreSQL/Supabase local disponível.
Cada requisito permanece pendente até evidência executada. Teste físico: PENDING_PHYSICAL_VALIDATION.
