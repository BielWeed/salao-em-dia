# Runbook de suporte

## Triagem segura

Solicite versão do app/Android/WhatsApp Business, fabricante, horário aproximado e exportação diagnóstica redigida. Nunca peça senha, chave de acesso, conteúdo integral, backup não criptografado ou chave privada.

O operador pode abrir Instalação › Funcionamento › Ferramentas de suporte → Salvar diagnóstico sem dados pessoais. O arquivo contém somente estados e contagens; não contém a versão do WhatsApp nem nomes de fabricantes. Contagem SENT inclui o simulador e não comprova entrega de mensagens reais.

## Bot não recebe

Verifique botão global/conversa, acesso a notificações no sistema, pacote configurado, notificações habilitadas no WhatsApp Business e diagnóstico. Revogue/conceda novamente apenas com consentimento. Teste com uma conversa fictícia.

## Bot recebe, mas não responde

Verifique presença da ação `RemoteInput`, estado humano, licença/cache, rate limit, circuit breaker e outbox. Variação do WhatsApp/fabricante pode tornar o recurso indisponível; não habilite Accessibility como atalho.

## Duplicação ou loop

Pause imediatamente, preserve exportação diagnóstica redigida, registre versão/horário, e não reative até verificar deduplicação/chave de resposta própria. Trate envio à conversa errada como incidente crítico.

## Agenda/conflito

Pause automação, não edite SQLite manualmente, exporte backup e reproduza com horários/profissional sem dados pessoais. Reserva dupla confirmada é crítica.

## Ativação/licença

Não conceda licença alterando armazenamento ou banco local. A ativação é offline por código assinado preso ao aparelho, sem backend nem webhook. Se houver erro na ativação, confira em Instalação › Ativação se o código foi colado completo, se foi gerado para aquele código de aparelho (que muda após restauração de fábrica ou troca de assinatura debug/venda) e se está no perfil principal (fora de Apps Duplos/Segundo Espaço). Quando necessário, o dono gera um código novo com `Gerar-Codigo-Salao-em-Dia.bat` (ou `:license-tool:run`).

## Dados

Antes de restaurar, exporte o estado atual, confira versão/formato e valide em cópia. Exclusão é irreversível e requer confirmação. Escale suspeita de vazamento, preserve evidência mínima e evite ampliar a exposição.

## Ambiente de desenvolvimento: Docker Desktop não inicia

Na retomada local, o Docker Desktop apresentou `sailor-ingest.sock: The file cannot be accessed by the system` ao iniciar. Isso bloqueou o Docker; não é evidência de falha do APK. A causa do acesso ao socket não foi diagnosticada. Feche pelo botão **Quit**. Não use **Reset to factory defaults** para executar os testes deste projeto.

Os testes antigos de migrations e RLS do servidor foram removidos em 15/12/2026 (operação sem servidor, com ativação offline permanente ou com prazo); o projeto não precisa mais de Docker nem de PostgreSQL.

