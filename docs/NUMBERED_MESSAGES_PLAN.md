# Menus numerados e mensagens editáveis — plano aprovado

> Registro histórico (16/09/2026): documento anterior à mudança de nome para Salão em Dia e à substituição do backend Supabase pela ativação offline (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). As referências abaixo a `CURRENT_PRODUCT_FOLLOWUP.md`, `MessageTemplatesPanel.kt`, `SettingsPanel.kt` e Supabase refletem o plano da época; para o uso atual das mensagens, consulte `docs/MESSAGES_USER_GUIDE.md`.

Especificação: CURRENT_PRODUCT_FOLLOWUP.md e aprovação do proprietário nesta conversa.
Arquitetura: manter notificações/RemoteInput, máquina determinística e transações de agenda/outbox. Acrescentar snapshots persistentes de escolhas e modelos de mensagem locais. Kotlin, Room e Compose existentes; nenhuma alteração Supabase, pagamento ou conexão WhatsApp.

## 1. Menus (frente independente)
- [x] Testes primeiro: seleção por número, reinício, mudança de catálogo, reserva removida/mudada, expiração, confirmação e replay.
- [x] ConversationMenu.kt: entidade conversation_menus(conversationId PK, kind, itemsJson, createdAt), DAO e snapshots da lista apresentada.
- [x] ConversationEngine.kt/PersistentConversationCoordinator.kt: menu inicial 1 agendar/2 consultar/3 atendente; listas numeradas; seleção seguida de cancelar/reagendar; confirmação explícita; nenhuma emissão de IDs.
- [x] Revalidar identidade, propriedade e disponibilidade ao consumir escolhas; mudanças nunca deslocam silenciosamente o destino de um número.

## 2. Modelos e editor (frente independente)
- [x] Testes primeiro: renderização, tags válidas por contexto, inserção e exclusão atômicas, prévia e persistência.
- [x] MessageTemplates.kt: catálogo de mensagens, tokens internos, renderização e entidade message_templates(key PK, body) com DAO.
- [x] MessageTemplatesPanel.kt/SettingsPanel.kt: edição com etiquetas por toque e arraste, cursor, prévia fictícia, salvar e restaurar com tratamento de erros. Nenhuma sintaxe de marcador exigida do usuário.
- [x] Preservar saudação/entrada inválida legadas quando não houver substituição explícita; instruções e dados essenciais acrescentados pelo motor.

## 3. Integração de dados e entrega (coordenador)
- [x] Testes de criação/migração Room8→9 preservando agenda, sessão e outbox.
- [x] AppDatabase.kt: registrar as duas entidades/DAOs e migração aditiva; atualizar cadeias de migração dos testes.
- [x] LocalDataTransfer.kt: exportar novas tabelas; restauração aceita v9, limpa modelos e snapshots seguindo política existente de reiniciar configuração/conversas.
- [x] Integrar modelos nas respostas do coordenador, sem permitir edição remover informação indispensável, confirmar ações prematuramente ou liberar envio pausado.
- [x] Coordenador executa testes Android, lint e APK; scripts/check.sh e demais resultados registrados honestamente.
- [x] Revisão independente de código e verificação do conjunto; corrigir achados antes de commit/entrega.
- [ ] Concluir validação física do editor e fluxo numerado com o proprietário. APK instalado por atualização e hash verificado; Android bloqueia gestos ADB, sem alteração de permissões.

Registro RED/GREEN e validação final serão anexados após execução. Não declarar este plano concluído pela existência dos arquivos.

## Execução registrada

Implementação dos três blocos concluída e revisão de código realizada. Os 269 testes Android, lint e APK passaram; a instalação por atualização foi verificada por versão e hash. Inspeção física do editor e repetição do fluxo numerado continuam pendentes. Evidência e limites em [MESSAGES_VALIDATION_2026-09-16.md](MESSAGES_VALIDATION_2026-09-16.md); esse relatório distingue o que passou do roteiro ainda não executado.
