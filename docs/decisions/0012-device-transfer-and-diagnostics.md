# Transferência de aparelho e diagnóstico mínimo

> **Status:** substituído em 15/12/2026 pela venda única sem servidor (docs/superpowers/specs/2026-12-15-ativacao-offline-design.md).

Transferência exige proprietário autenticado e confirmação explícita. A chave de solicitação é persistida antes da chamada; resposta perdida mantém a mesma chave e invalida o cache antigo. O backend serializa perfil e estabelecimento, revalida o dispositivo após os locks e move licenças e todas as intenções de checkout, inclusive encerradas, para preservar estornos posteriores. Não inicia nem renova trial. Instalações anteriores podem conservar autorização offline até o vencimento do cache ou consulta online; a confirmação informa esse limite.

O aplicativo pausa a automação e remove vínculos operacionais antes da transferência, preservando a agenda. Recuperação de checkout apenas devolve recurso pronto existente; nunca repete criação incerta. Registro cifrado v1 permanece legível pelo formato v2.

Saúde exporta somente versões, booleanos e contagens por uma lista fixa de campos. Não exporta nomes, mensagens, telefones, tokens ou identificadores. Contagens de outbox incluem o simulador e não comprovam entrega no WhatsApp. Exportação integral de dados pessoais continua sendo uma operação separada.

Verificação local: 204 testes Android, 180 asserções pgTAP e três cenários concorrentes aprovados. A nova concorrência exercita transferência adquirindo locks antes de trial/checkout/pagamento; a ordem inversa não foi demonstrada pelo script. Backend hospedado, Android Keystore e SAF físicos continuam pendentes.
