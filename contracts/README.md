# Contrato de licença

Resta neste diretório apenas o esquema JSON do token de ativação assinado
(`license-claims.schema.json`). O produto opera no modelo de venda única sem
servidor: não há mais contratos de webhook, checkout ou cadastro remoto.

## Formato do token (`license-claims.schema.json`)

O código de ativação é um JWS compacto assinado com **ES256** (EC P-256,
assinatura JOSE `r || s` de 64 bytes) no formato `header.claims.signature`
(Base64url sem padding):

- **Cabeçalho:** `{"alg":"ES256","typ":"JWT","kid":"<id-da-chave>"}`.
- **Claims obrigatórios (sem campos extras):** `version` (`1`), `licenseId`,
  `businessId`, `deviceId`, `plan`, `status`, `issuedAt` e `expiresAt`.
- **Ativação offline:** a ferramenta do dono (`:license-tool`) emite tokens
  com `businessId == deviceId` (UUID v8 derivado de `ANDROID_ID` + `packageName`)
  para três modalidades:
  - **Teste grátis:** `plan="trial"`, `status="trialing"` e `expiresAt`
    preenchido (fim do dia no fuso do negócio).
  - **Plano pago com prazo:** `plan="monthly"`, `status="active"` e `expiresAt`
    preenchido.
  - **Vitalício (venda única):** `plan="lifetime"`, `status="active"` e
    `expiresAt=null`.

O aplicativo (`android-app`) embute somente chaves públicas SPKI
(`android-app/licensing-keys.json`), verifica assinatura, `businessId`/`deviceId`
e o `LicenseVerifier` aceita `plan` em `{"trial", "monthly", "lifetime"}` com
`status` em `{"trialing", "active", "past_due"}`: para `plan="lifetime"`, exige
`status="active"` e `expiresAt=null`; para `trial` e `monthly`, exige
`expiresAt` não nulo e posterior a `issuedAt` e ao instante atual. Qualquer
falha de leitura, assinatura ou expiração mantém a automação travada
(*fail-closed*).

## Verificação local

Na raiz do repositório, execute:

```bash
python3 -B -m unittest discover -s contracts/tests -v
```

Os testes validam as restrições do esquema `license-claims.schema.json`
(campos fechados, versão `1` e regra de `plan="lifetime"` com `expiresAt=null`
e `status="active"`).
