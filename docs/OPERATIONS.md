# Operação, backup e atualização

## Continuidade

Estado de conversa, deduplicação, vínculo operacional e outbox são persistidos em Room. Simulador e mensageria operacional têm controles separados; o modo real requer consentimento, cliente conferido e licença válida. Três falhas consecutivas pausam o modo e há limite persistente de 12 tentativas por conversa/minuto. Ausência comprovada de efeito admite até três tentativas com esperas de 1 e 5 segundos; resultado incerto nunca é repetido. Após reinício, recuperação exige nova notificação compatível e depende das regras do Android, ainda sem validação física. ADR0010/0011 descrevem snapshots, intervenção humana e limites de recuperação.

## Backup e restauração

O backup local é versionado. Exporte para destino escolhido conscientemente pelo operador e proteja o arquivo, que contém dados pessoais. A restauração aceita formatos 2–17 com até 25 MB e 60 mil registros, valida antes de gravar e substitui catálogo/agenda em uma transação. Vínculos, sessões, respostas, lembretes e auditoria local não são reativados. Configurações de conversa voltam aos padrões e consentimento/contagens de métricas não são importados. Preserve uma exportação atual antes de substituir e confira a agenda antes de ativar novamente. Arquivos exportados acima dos limites continuam completos, mas a interface informa que esta versão não os restaura. Nunca edite o banco à mão.

## Atualização segura

A tela Instalação › Atualizações permite consulta manual de manifesto assinado por chave pública independente via HTTPS. Configuração e formato estão em `UPDATE_CHANNEL.md`; sem chave/endereço configurados não há consulta. Com canal configurado no APK direto, o app também checa silenciosamente (ao abrir, no máximo 1 vez por hora após sucesso ou nova tentativa em 15 min após falha; e em segundo plano, a cada ~4 h, mesmo com o robô desligado). Versão, pacote, validade, assinatura e origem do link são verificados. Após toque em **Atualizar agora**, o app baixa o APK (HTTPS, até 5 redirecionamentos e 150 MB), valida o **SHA-256** em streaming, confere pacote/versão/assinatura (`UpdateApkValidator`) e entrega a instalação ao `PackageInstaller` do Android com confirmação explícita do usuário (nunca silenciosa). A variante Google Play (`-Pdistribuicao=play`) desliga o atualizador e sai sem a permissão `INTERNET`. Migrações Room são aplicadas ao abrir o banco.

## Configuração e métricas

A tela Instalação › Mensagens do robô salva timeout de 1 a 120 minutos, saudação e texto de entrada inválida (até 240 caracteres cada). O motor preserva instruções necessárias; alterações valem para a próxima entrada. Restaurar padrões desses campos não ativa automação nem altera consentimento.

Métricas são locais e desligadas inicialmente. Consentimento habilita contagens agregadas de início, confirmação/recusa de nova reserva e transferência humana, separadas entre operação e simulador. Dedupe e pausa não contam; cancelamento/reagendamento não são novas reservas. As contagens não provam entrega de resposta. Revogar consentimento apaga ambas as fontes, com confirmação; restaurar backup não reativa coleta. Nenhum upload de métricas existe.

## Exportação diagnóstica

A tela Instalação › Funcionamento apresenta permissões, licença local, estado da automação e contagens da outbox, incluindo o simulador. “Salvar diagnóstico sem dados pessoais” grava somente versões, estados booleanos e contagens, sem conteúdo, nomes, telefones, identificadores ou tokens. O destino é escolhido pelo operador; nenhum upload é feito. A exportação JSON de Instalação › Cópia de segurança contém dados comerciais e respostas: **não deve ser tratada como diagnóstico anonimizado** nem enviada integralmente ao suporte.

## Acompanhamento e histórico

A tela Instalação › Histórico e lembretes permite criar lembretes locais para agendamentos futuros. Eles são uma lista de conferência nesta tela: não disparam alarme nem iniciam mensagens. O operador atualiza a lista e marca conferido ou cancela. Repetir o mesmo pedido não duplica o lembrete nem reativa um registro encerrado. Cancelar ou reagendar a reserva cancela os lembretes pendentes; crie outro para o novo horário.

Reserva, cancelamento e reagendamento geram auditoria local mínima na mesma transação, com tipo, referência interna e instante. Falha de auditoria reverte a operação inteira. A tela mostra até 100 eventos recentes; a exportação contém todos. Não há histórico retroativo de versões anteriores, comprovação de mensagem entregue ou importação de auditoria antiga na restauração.

## Limpeza segura

Use apenas scripts documentados que removam artefatos gerados. Backup, keystore, configuração do operador e bancos nunca devem ser alvos de limpeza automática.
