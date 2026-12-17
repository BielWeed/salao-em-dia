# ADR-0011 — Recuperação sem efeito e orientação inicial

Complementa ADR0010: resultado Unavailable pode ser recuperado com até três claims totais, esperas persistidas de 1 e 5 segundos e prazo de frescor de cinco minutos do snapshot. Essa classificação significa que o adaptador não disparou a ação Android. Failed, exceção, cancelamento ou estado UNCERTAIN nunca são repetidos.

Room v6 adiciona nextAttemptAt à outbox. Recuperar exige o mesmo vínculo/geração, última entrada correspondente à resposta e timestamp igual ao watermark persistido. Não é uma nova execução da máquina de estados. Se o processo morrer, somente uma nova notificação compatível permite recuperação; não há serviço escondido, PendingIntent em disco ou garantia de execução periódica. O consumidor espera no máximo duas pausas curtas, respeitando todos os gates a cada tentativa. Isso pode atrasar outra conversa em até seis segundos; a fila limitada pausa em sobrecarga.

O contrato MessagingAdapter reserva Unavailable para ausência comprovada de efeito. Adaptadores futuros devem usar Failed ou lançar quando o efeito puder ter acontecido. O envio aceito pelo Android continua sem recibo de entrega no WhatsApp.

Onboarding lê estados reais de catálogo, expediente, clientes, conta e notificações; não modifica esses estados. Sair para agenda local não ativa automação, inicia trial ou cria demonstração. A conclusão é persistida apenas por ação explícita e a orientação pode ser reaberta pelo Painel. Conta e licença permanecem opcionais para administração local.

Verificação local inclui limite/backoff, proibição de repetir falha incerta, recuperação após reabrir Room sem repetir transição, migrações legadas até v6 e quatro testes de prontidão do onboarding. Validação de interface e notificações físicas permanece pendente.

## Emenda 17/12/2026: a regra "sem serviço escondido" mudou

O texto acima diz "não há serviço escondido, PendingIntent em disco ou garantia de execução periódica". Isso valia para a recuperação de envio e **continua valendo para ela**: um envio incerto nunca é repetido. O que mudou, por decisão da dona e spec aprovada em 17/12/2026, é a **sobrevivência do processo do robô**, em três peças independentes:

1. **Aviso no celular (`RobotAlerts`).** Quando o robô para (3 falhas reais, ouvinte desligado pelo celular, permissão tirada, limite de 300 respostas por hora) a dona recebe uma notificação com texto fixo, sem nome de cliente. Toca uma vez por parada; nunca por relógio; nunca quando ela mesma pausou. A trava de segurança (`operationalLock`) só **grava** o sinal junto com a pausa; quem fala com o sistema é quem chama, fora dela.
2. **Vigia (`RobotWatchdog`).** Um alarme inexato (`setAndAllowWhileIdle`, ~10 min) que só religa o ouvinte quando está desconectado (`AppStartup.recover`, que nunca mexe em ouvinte conectado) e avisa se na rodada seguinte ainda está desconectado. Sem WorkManager nem dependência nova. Funciona com ou sem o modo abaixo.
3. **Modo "robô ligado" (`KeepAlive` + `RoboLigadoService`).** Um serviço em primeiro plano, **visível, declarado no manifesto (`specialUse`) e com um único propósito**: manter vivo o processo do ouvinte de notificações. Não é mais "escondido". É **removível por uma flag** (`BuildConfig.KEEP_ALIVE_FGS`): `KeepAlive` é o único ponto de chamada e o único que lê a flag, e nenhum outro código depende do serviço existir (`ManifestContractTest` varre as fontes). **A versão da Play Store não terá este serviço**: com a flag desligada o robô liga, responde, é religado pelo vigia e avisa a dona, e isso é provado por teste (`RobotWithoutKeepAliveTest`).

Medição: a tela Funcionamento mostra "parou sem avisar" (quantas vezes o processo morreu com o robô conectado e ligado), separado por modo (com e sem o serviço), para a decisão de manter ou não o modo na versão por arquivo.

Permissões novas no manifesto: `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`. Ainda **sem prova em aparelho real**: início do serviço a partir do ouvinte no Android 12+, atraso do alarme no modo soneca, comportamento de fabricantes (MIUI e similares), janela de permissão, som e tela bloqueada, e entrega do receptor de boot.
