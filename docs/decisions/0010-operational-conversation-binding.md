# ADR-0010 — Vínculo explícito de conversas e envio conservador

Status: implementação local; comportamento do WhatsApp permanece PENDING_PHYSICAL_VALIDATION.

O nome em uma notificação não autentica um cliente. A identidade operacional é um hash com escopo de pacote, número serial do perfil Android e shortcut ou chave/URI Person. Sem metadados suficientes, o adaptador recusa a notificação. Mesmo com shortcut, o parser exige remetente identificável e um único interlocutor. Isso pode limitar a compatibilidade até a matriz física ser executada.

O operador confere a conversa original e vincula um cliente cadastrado. Vincular mantém a conversa pausada; retomar inicia uma geração com limite temporal estritamente crescente. Notificações anteriores à ativação e entradas atrasadas não avançam a máquina de estados. Nomes iguais nunca mesclam clientes. Desvincular cancela respostas pendentes e remove a sessão, preservando agendamentos e evidência de tentativas. Room v5 persiste esse contexto; restauração não reativa vínculos. Desde o vínculo automático (Room v11), a restauração preserva o estado de pausa salvo em cada vínculo em vez de pausar todos.

O controle do simulador é separado do modo operacional. Consentimento, pausa, licença assinada local, vínculo e snapshot atual são verificados antes das transições e antes do efeito. Mudança do snapshot durante uma transação provoca rollback do lote. Uma mensagem própria inédita pausa a conversa, inclusive quando revelada com atraso. Como não há recibo confiável que distinga eco do bot de resposta humana, não inferimos autoria apenas pelo texto: um eco também pode exigir retomada manual. Essa limitação está exposta na interface.

O envio exige ação semântica REPLY (Android 9+), RemoteInput de texto livre e pacote/perfil criador compatíveis. A ação é resolvida novamente na notificação ativa e nunca persistida. A claim UNCERTAIN da outbox é gravada antes do efeito. A última validação de cliente/geração e o efeito síncrono são serializados com as transações de vínculo; isso mantém uma transação curta durante a chamada Binder, tradeoff para evitar envio concorrente com desvinculação. A aceitação pelo Android não prova entrega ao WhatsApp.

Limite local persistente: até 12 tentativas de resposta por conversa em janela fixa de 60 segundos. Três falhas consecutivas pausam a automação; sucesso reinicia a contagem. O índice de janelas é limitado. Fila cheia ou falha inesperada interrompe o modo operacional com diagnóstico redigido.

Este marco mantém política sem reenvio automático: Unavailable e Failed encerram a tentativa; exceção ou morte do processo preserva UNCERTAIN. Backoff para ausência comprovada de ação continua no plano e ainda não foi implementado. Nenhuma alegação de exactly-once na rede, entrega real, proteção contra mensagens não expostas nas notificações ou compatibilidade física é feita.
