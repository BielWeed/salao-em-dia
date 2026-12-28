# Operação, backup e atualização

## Continuidade

Estado de conversa, deduplicação, vínculo operacional e outbox são persistidos em Room. A mensageria operacional e o `TestReplyProcessor` (interno, exercitado apenas por testes automatizados e sem controle na interface) ficam separados; o modo real requer consentimento, cliente conferido e licença válida. Três falhas consecutivas pausam o modo e há limites persistentes de 12 tentativas por conversa/minuto, 45 respostas por conversa/hora e 300 respostas/hora no total (global). Ausência comprovada de efeito admite até três tentativas com esperas de 1 e 5 segundos; resultado incerto nunca é repetido. Após reinício, recuperação exige nova notificação compatível e depende das regras do Android, ainda sem validação física. ADR0010/0011 descrevem snapshots, intervenção humana e limites de recuperação.

## Backup e restauração

O backup local é versionado. Exporte para destino escolhido conscientemente pelo operador e proteja o arquivo, que contém dados pessoais. A restauração aceita formatos 2–18 com até 25 MB e 60 mil registros, valida antes de gravar, substitui catálogo/agenda e fuso horário em uma transação do banco e atualiza a configuração de encaixe (`permitirEncaixe`) em seguida, fora da transação (após o commit do Room). Vínculos de mensagens (com `automationSince` reiniciado e sem reenviar respostas antigas), sessões aguardando atendimento humano (`HUMAN`), marcações de vínculo/dona e preferências de conversa (nome do salão, jeito de falar, pagamento e tempo de espera) são restaurados; sessões automáticas em andamento, fila de saída (`outbox`), eventos antigos de entrada, lembretes e auditoria local não são restaurados nem reativados. Textos legados voltam aos padrões, consentimento/contagens de métricas não são importados e os consentimentos locais do robô são limpos, mantendo-o pausado. Preserve uma exportação atual antes de substituir e confira a agenda antes de ativar novamente. Arquivos exportados acima dos limites continuam completos, mas a interface informa que esta versão não os restaura. Nunca edite o banco à mão.

## Atualização segura

A tela Instalação › Atualizações permite consulta manual de manifesto assinado por chave pública independente via HTTPS. Configuração e formato estão em `UPDATE_CHANNEL.md`; sem chave/endereço configurados não há consulta. Com canal configurado no APK direto, o app também checa silenciosamente (ao abrir, no máximo 1 vez por hora após sucesso ou nova tentativa em 15 min após falha; e em segundo plano, a cada ~4 h, mesmo com o robô desligado). Versão, pacote, validade, assinatura e origem do link são verificados. Após toque em **Atualizar agora**, o app baixa o APK (HTTPS, até 5 redirecionamentos e 150 MB), valida o **SHA-256** em streaming, confere pacote/versão/assinatura (`UpdateApkValidator`) e entrega a instalação ao `PackageInstaller` do Android com confirmação explícita do usuário (nunca silenciosa). A variante Google Play (`-Pdistribuicao=play`) desliga o atualizador e sai sem a permissão `INTERNET`. Migrações Room são aplicadas ao abrir o banco.

## Configuração e métricas

A tela **Instalação › Mensagens do robô** configura **Seu salão** (nome opcional exibido nas boas-vindas, até 59 caracteres), **Jeito de falar** (4 estilos prontos com prévia em **"Ver exemplo"**), **Pagamento** (**"Pagar no salão"** ou **"Pix"** com validação da chave Pix) e, dentro de **Mais opções** (recolhido), **Tempo de espera da conversa** (1 a 120 minutos sem resposta, padrão 30, com botão **"Voltar para 30 minutos"**) e **Contagens neste aparelho**. Alterações valem para as próximas mensagens; ajustar ou restaurar o tempo padrão não ativa o robô nem altera estilo ou consentimento.

Métricas são locais e desligadas inicialmente. Consentimento habilita contagens agregadas de início, confirmação/recusa de nova reserva e transferência humana (exibidas na interface em **Atendimentos no WhatsApp**, lendo a origem `operational` no esquema local — não há mais simulador na interface). Dedupe e pausa não contam; cancelamento/reagendamento não são novas reservas. As contagens não provam entrega de resposta. Revogar consentimento apaga as contagens após confirmação; restaurar backup não reativa coleta. Nenhum upload de métricas existe.

## Exportação diagnóstica

A tela **Instalação › Funcionamento** apresenta o estado do robô, o último aviso registrado, **Horário da agenda** e, dentro do cartão recolhido **Ferramentas de suporte**, permissões, ativação/licença local, estado da automação, consentimentos (operacional e teste) e contagens da `outbox`. “Salvar diagnóstico sem dados pessoais” grava somente versões, estados booleanos e contagens, sem conteúdo, nomes, telefones, identificadores ou chaves de acesso. O destino é escolhido pelo operador; nenhum upload é feito. A exportação JSON de **Instalação › Cópia de segurança** contém dados comerciais, vínculos e modelos de mensagem: **não deve ser tratada como diagnóstico anonimizado** nem enviada integralmente ao suporte.

## Acompanhamento e histórico

A tela Instalação › Histórico e lembretes permite criar lembretes locais para agendamentos futuros. Eles são uma lista de conferência nesta tela: não disparam alarme nem iniciam mensagens. O operador atualiza a lista e marca conferido ou cancela. Repetir o mesmo pedido não duplica o lembrete nem reativa um registro encerrado. Cancelar ou reagendar a reserva cancela os lembretes pendentes; crie outro para o novo horário.

Reserva, cancelamento e reagendamento geram auditoria local mínima na mesma transação, com tipo, referência interna e instante. Falha de auditoria reverte a operação inteira. A tela mostra até 100 eventos recentes (`local_audit_events`, que permanece vazia na exportação de cópia de segurança). Não há histórico retroativo de versões anteriores, comprovação de mensagem entregue ou importação de auditoria antiga na restauração.

## Limpeza segura

Use apenas scripts documentados que removam artefatos gerados. Backup, keystore, configuração do operador e bancos nunca devem ser alvos de limpeza automática.
