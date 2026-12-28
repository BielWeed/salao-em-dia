# FAQ e solução de problemas

**Estado atual:** versão de desenvolvimento. Agenda, restauração, configuração, métricas e ativação são locais: o produto funciona sem servidor e sem conta (com ativação permanente ou por prazo). A integração operacional de WhatsApp exige a ativação do aparelho por código e tem implementação e testes locais; ainda faltam validações físicas. O teste técnico de resposta (`TestReplyProcessor`) é apenas interno/para testes automatizados, sem controle na interface.

## O celular disse que o app não é seguro. É vírus?

Não é vírus. O Google Play Protect (o vigia de segurança do Android) costuma mostrar esse aviso para aplicativo que vem por arquivo, fora da loja, e pede para ler notificações — que é o que o robô precisa para ver as mensagens do WhatsApp.

1. Na tela do aviso, toque em **Mais detalhes**.
2. Toque em **Instalar assim mesmo**.
3. Se você já tem o app e estiver atualizando, a tela mostra "Deseja atualizar este app?": toque em **Atualizar**.

## Apareceu “Acesso negado ao app” ao liberar as notificações

Em celulares com Android 13 ou mais novo, o sistema trava essa permissão por padrão quando o aplicativo é instalado por arquivo. Você libera uma vez nas configurações do celular:

1. Abra as **Configurações** do celular e busque por **Salão em Dia**.
2. Toque em **Informações do app**.
3. Toque nos **três pontinhos (⋮)** no canto de cima da tela.
4. Toque em **Permitir configurações restritas** e confirme com seu PIN ou digital.
5. Volte em **Acesso a notificações**, ligue o **Salão em Dia** (serviço **Salão em Dia — mensagens**) e toque em **Permitir**.

## Depois de atualizar, o serviço ficou desconectado

Depois de atualizar o app, o serviço de notificações pode ficar como "Desconectado". Fechar e abrir o aplicativo não resolve; é preciso religar a permissão:

1. Abra **Acesso a notificações** nas configurações do celular.
2. Desligue o **Salão em Dia** (serviço **Salão em Dia — mensagens**).
3. Ligue o **Salão em Dia** de novo e toque em **Permitir**.
4. Volte ao app e confira em **Instalação** se a linha **Funcionamento** mostra **"Tudo certo"** (ou abra **Instalação › Funcionamento** e confira se aparece **"Recebendo mensagens do WhatsApp"**).

**Importante:** atualizar por cima não apaga a agenda; **desinstalar** apaga. Se o celular oferecer desinstalar o app antigo, toque em **Cancelar**.

## O app lê todas as notificações?

O Android concede acesso amplo ao serviço, mas o Salão em Dia deve filtrar somente pacotes configurados do WhatsApp Business e processar o mínimo necessário. A permissão pode ser revogada a qualquer momento.

## Ele inicia mensagens ou campanhas?

Não. O MVP responde a conversas recebidas e não oferece disparo em massa.

## Funciona sem internet?

Agenda, motor e ativação são locais. A ativação é um código assinado conferido no próprio aparelho, sem internet, sem conta e sem servidor (pode ser permanente ou com prazo: teste grátis de 1 a 30 dias, plano pago de 1, 3 ou 6 meses, ou código de revisor de 12 meses na variante Play). No APK direto com canal configurado, além da consulta manual, o app faz checagem automática silenciosa ao abrir e em segundo plano — por alarme (~4 h, mesmo com o robô desligado) e via vigia do robô —, compartilhando o intervalo mínimo de 1 h após sucesso (e aguardando 15 min após falha em cada modo), enquanto na versão da Play Store não existe permissão `INTERNET` nem autoatualização (só o próprio WhatsApp usa a rede).

## Por que não respondeu?

Confira pausa, atendimento humano, acesso às notificações, bateria, ativação (Instalação › Ativação) e a tela de diagnóstico (Instalação › Funcionamento). Algumas notificações não oferecem ação de resposta; siga o runbook e não habilite permissões alternativas sem documentação.

## O código de ativação vence?

Depende do tipo de código emitido:

- **Código permanente** (identificador interno `lifetime`): não vence e vale para sempre no aparelho para o qual foi gerado (nem depende do relógio do celular).
- **Códigos com prazo**: vencem às 23:59:59 (horário de Brasília) do último dia — **teste grátis** (1 a 30 dias, padrão de 7 dias; no gerador, `--teste` ou `--teste --dias <1 a 30>`, sendo fixo em 7 dias pelo `.bat`), **plano pago** (1, 3 ou 6 meses — mensal, trimestral ou semestral; no gerador, `--meses 1|3|6`, que soma sobre plano pago ativo, salvo com `--do-zero`) e **código de revisor** da Google Play (12 meses; `--revisor` no gerador, aceito somente na versão da Play Store).

Sem ativação válida (código ausente, vencido, ilegível, de outro aparelho ou assinatura inválida), o robô do WhatsApp fica desligado por segurança (bloqueio seguro / `fail-closed` — na dúvida ou erro, não responde ninguém) enquanto a agenda e a exportação/cópia de segurança continuam funcionando. O processador verifica a ativação antes de alterar o estado e novamente antes do envio.

## Posso trocar de aparelho?

O código de ativação não passa de um aparelho para outro. No aparelho novo, abra Instalação › Ativação, copie o código do aparelho e mande para quem vendeu o Salão em Dia, que gera um código novo. O backup transfere catálogo e agenda separadamente e não transfere a ativação; conversas antigas não são reativadas. Limites de restauração: formatos 2–18, até 25 MB e 60 mil registros.

O código do aparelho muda depois de restaurar o celular de fábrica e também quando o app é instalado com outra assinatura (por exemplo, trocar a versão de teste pela versão de venda). Reinstalar o mesmo app no mesmo celular mantém o código, e o código de ativação guardado volta a valer. Instale no perfil principal do celular, fora de Apps Duplos ou Segundo Espaço.

## Onde ficam meus dados?

Agenda, catálogo e conversas ficam no aparelho. Não existe servidor, conta nem login: a tela Instalação › Ativação só guarda o código de ativação no armazenamento privado do app. No APK direto com canal de atualização configurado, o app acessa a rede na consulta manual e na checagem automática silenciosa (no máximo 1 vez por hora após sucesso; nova tentativa em 15 min após falha; e a cada ~4 h em segundo plano mesmo com o robô desligado), sem enviar dados de clientes. Na variante Google Play, a permissão `INTERNET` é removida. Veja `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md` para o desenho da ativação (desenho inicial de 15/12/2026, depois ampliado com teste grátis, planos pagos com prazo e código de revisor).
