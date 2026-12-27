# ADR 0006 — verificação local de licença assinada

> **Status:** substituído em 15/12/2026 pela venda única sem servidor (docs/superpowers/specs/2026-12-15-ativacao-offline-design.md).

O backend emite JWS ES256 usando P-256. O verificador Android recebe um mapa de chaves públicas confiáveis por `kid`, IDs esperados de estabelecimento/dispositivo e o instante de verificação. Não busca chaves em URLs recebidas, não aceita algoritmo selecionado livremente e não usa claims antes de validar a assinatura. Nenhuma chave privada participa do aplicativo.

Assinaturas WebCrypto usam 64 bytes `r || s`; a API Java/Android `SHA256withECDSA` recebe DER. A conversão trata zeros iniciais e o bit de sinal. Os testes geram assinaturas pela implementação JVM P1363, independentemente da conversão de produção.

Tokens têm limite de 16 KiB e três segmentos Base64url canônicos. Cabeçalho, versão, IDs, plano, situação e instantes devem corresponder ao contrato. Trial/mensal requerem expiração futura; vitalício aceita somente situação ativa com expiração nula. Situações bloqueada, revogada ou expirada são recusadas. Estabelecimento e aparelho devem coincidir com a instalação esperada.

Este incremento entrega o verificador isolado. Ainda faltam cliente de autenticação, ativação, cache protegido, armazenamento do último horário confiável, tratamento de relógio retrocedido, revogação online e ligação à pausa da automação. Sua existência não significa que o aplicativo já imponha licença. Dados locais e exportação nunca devem ser bloqueados pelo resultado da verificação.
