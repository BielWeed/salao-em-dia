# Plano de teste físico — SPIKE-001

**Estado:** `PENDING_PHYSICAL_VALIDATION`. Nenhum aparelho ou comportamento real do WhatsApp Business foi validado apenas pela criação deste roteiro.

## Pré-requisitos

Use aparelho de teste, conta/conversa sem dados reais, WhatsApp Business suportado e APK debug do build atual. Registre modelo, Android, fabricante, versão do WhatsApp Business, versão/hash do APK, data e testador. Conceda acesso a notificações somente pela tela oficial do Android.

## Procedimento base

> Nota: o antigo painel de **"Teste técnico"** (`testRepliesEnabled`) foi removido da interface no redesenho; hoje o `TestReplyProcessor` (`teste salão em dia` / `teste salao em dia`) é exercitado apenas via testes automatizados ou modo interno (aceitar o termo em **Instalação › Ligar o robô do WhatsApp** grava `operationalEnabled = true` e força `test_replies = false` em `MessagingSettings.kt`). A validação física no aparelho segue diretamente pelo fluxo operacional real abaixo (ver também **Modo operacional — pendente em aparelho**).

1. Instale o APK, abra **Instalação › Ativação** e **Instalação › Ligar o robô do WhatsApp** e confira o estado inicial pausado (também visível em **Instalação › Funcionamento**).
2. Conceda acesso às notificações ao **Salão em Dia** (serviço **Salão em Dia — mensagens**) nas configurações do Android; confirme estado na UI.
3. Ative o aparelho em **Instalação › Ativação** e conclua os 3 passos de **Instalação › Ligar o robô do WhatsApp** (1. aceitar o termo do robô, 2. liberar as notificações, 3. conectar o serviço) até tocar em **Ligar o robô agora**. O pacote permitido é `com.whatsapp.w4b`.
4. Em conversa individual de outro aparelho (com o robô ligado em **Instalação › Ligar o robô do WhatsApp**; se a conversa estiver pausada ou aguardando atendimento humano em **Clientes**, devolva-a ao robô tocando em **Devolver ao robô**), envie uma mensagem inicial (`menu` ou `oi`) pelo testador autorizado (nunca pelo agente de desenvolvimento).
5. Confirme no máximo uma resposta determinística do fluxo operacional e que o diagnóstico em **Instalação › Funcionamento** não inclui nome, telefone ou conteúdo de mensagem.
6. Repita a mesma notificação/atualização e confirme deduplicação.
7. Pause; envie mensagem; confirme ausência de resposta e preservação do diagnóstico seguro.

## Matriz obrigatória

Executar e registrar: tela ligada; tela apagada; app em segundo plano; encerramento do processo; reinício do aparelho; otimização de bateria ativa e desativada; conversa única; múltiplas conversas; notificação agrupada; mensagens rápidas e repetidas; payload incompleto; notificação atualizada; ausência de ação de resposta; resposta manual concorrente do atendente; `PendingIntent` cancelado quando reproduzível.

## Critérios de aprovação

- Somente pacotes autorizados são processados.
- Nenhum loop, duplicação ou resposta após pausa/transferência humana.
- Recuperação preserva deduplicação do SPIKE. Conversa/outbox operacional têm persistência local, mas a recuperação com notificações reais deve ser validada separadamente.
- Falhas são visíveis e redigidas; conteúdo/telefone completo não aparece em logs.
- Nenhuma Accessibility é solicitada.

Notificações ambíguas, grupos e resumos são ignorados. O parser exige MessagingStyle com remetente e timestamp da mensagem. Mensagens que chegam ao robô com mais de 5 minutos de idade são ignoradas (quem chega dentro do prazo pode ser respondido em até 30 min na fila, ou 60 min em janela de cegueira); no fluxo interno de teste técnico (`TestReplyProcessor`, sem controle na interface), o intervalo mínimo é de 60 segundos por conversa e três falhas de envio pausam esse modo (os limites do modo operacional estão no passo 9 abaixo).

A tentativa é persistida antes do RemoteInput. Isso evita repetição, mas uma queda entre gravar e enviar pode perder a resposta. `Sent` indica aceite do PendingIntent, não entrega confirmada pelo WhatsApp.

## Registro

Para cada cenário: `PASS/FAIL/BLOCKED`, horário, passos, captura/log redigido e issue. Uma falha de loop, envio a conversa errada ou vazamento é crítica e impede a aprovação física.

## Modo operacional — pendente em aparelho

1. Em **Instalação › Ativação**, copie o código do aparelho, gere o código de ativação com `Gerar-Codigo-Salao-em-Dia.bat` e ative. Antes disso, com um código gerado para outro aparelho ("Este código é de outro aparelho") ou ao tentar avançar em **Instalação › Ligar o robô do WhatsApp** sem ativação ("Ative o aparelho primeiro"), a automação operacional deve permanecer bloqueada.
2. Com o robô ligado e ativação válida (não existe botão de "autorizar observação" em **Clientes**), receba uma mensagem individual de texto de um contato sem cadastro nem vínculo prévio; confirme que a conversa aparece em **Clientes** (cadastrada automaticamente pelo robô quando não há vínculo nem reconhecimento pelos contatos do aparelho, respeitado o teto de 100 desconhecidos — mensagens só de mídia/reação sem vínculo prévio não criam vínculo novo) e que grupos, remetentes sem chave/URI, perfis sem serial e Android anterior ao 9 não provocam envio operacional.
3. Na aba **Clientes**, vincule uma conversa a um cliente fictício cadastrado — usando **Corrigir → É outro cliente** quando o robô já tiver criado um cadastro provisório (ou **É um cliente que já tenho** se a conversa ainda estiver sem cliente) — e confira que a troca preserva o estado atual da conversa: se estava pausada ou aguardando você, continua pausada e exige **Devolver ao robô** para responder; se já estava ativa com o robô, segue ativa sem exibir **Devolver ao robô**. Com a conversa ativa e a ativação válida, envie mensagens novas para serviço, profissional, data, horário, revisão e confirmação; confira a agenda local e o recebimento real, separadamente.
4. Repita com duas pessoas de mesmo nome e com mudança de nome. Nenhuma troca automática de cliente deve acontecer. Mudança do identificador deve exigir novo vínculo.
5. Teste mensagem própria/manual e eco de resposta. A política atual pausa diante de mensagem própria inédita, podendo exigir retomada após eco; registre a compatibilidade observada. Pedido de atendente seguido de outra mensagem rápida deve permanecer em atendimento humano.
6. Pause globalmente e receba uma confirmação. Reative e receba outra mensagem: a confirmação antiga não pode ser executada. Repita após pausa por conversa, desvinculação, troca de cliente e restauração.
7. Atualize/remova a notificação enquanto um lote aguarda; nenhuma resposta pode usar a ação anterior. Verifique ausência de alteração de agenda por snapshot já superado e de envio para vínculo alterado.
8. Retire o consentimento entre processamento e envio. Confira pausa sem apagar agenda ou bloquear exportação. Após reiniciar o aparelho, a ativação continua válida sem internet (código vitalício, conferido localmente); um aparelho sem ativação mantém o robô travado.
9. Exceda 12 tentativas por minuto numa conversa de teste; confira bloqueio e independência de outra conversa. Três falhas consecutivas devem pausar globalmente. Não repetir automaticamente estado UNCERTAIN.

10. Retire temporariamente a ação de resposta quando reproduzível e restaure-a no mesmo snapshot. Verifique até três claims totais, esperas de 1 e 5 segundos, frescor de cinco minutos e ausência de transições/reservas repetidas. Remoção ou alteração do snapshot deve impedir a recuperação. Mate o processo com PENDING e com UNCERTAIN separadamente: somente PENDING com nova notificação compatível pode ser retomado.

Registrar também a existência de shortcut/Person key ou URI de forma redigida, sem copiar valores pessoais. Notificações não revelam necessariamente todas as mensagens: não alegar recuperação de conteúdo ausente. ADR0011 descreve o backoff limitado; resultado incerto nunca é repetido.
