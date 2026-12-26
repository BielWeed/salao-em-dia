# Contrato de licença

Resta neste diretório apenas o esquema JSON do token de ativação assinado
(`license-claims.schema.json`). O produto opera no modelo de venda única sem
servidor: não há mais contratos de webhook, checkout ou cadastro remoto.

## Formato do token (`license-claims.schema.json`)

O código de ativação é um JWS compacto assinado com **ES256** (EC P-256,
assinatura JOSE `r || s` de 64 bytes) no formato `header.claims.signature`
(Base64url sem padding):

- **Cabeçalho:** `{"alg":"ES256","typ":"JWT","kid":"<id-da-chave>"}`.
  - O `ActivationController` exige o prefixo exato `{"alg":"ES256",`
    (Base64url `eyJhbGciOiJFUzI1NiIs`) ao normalizar o código colado; o
    `LicenseVerifier` é mais geral e aceita qualquer ordem das chaves
    `{"alg","typ","kid"}` com `alg="ES256"` e `typ="JWT"`.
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
(`android-app/licensing-keys.json`) e verifica assinatura e
`businessId`/`deviceId`. O `LicenseVerifier` (camada mais geral) aceita `plan`
em `{"trial", "monthly", "lifetime"}` com `status` em
`{"trialing", "active", "past_due"}`: para `plan="lifetime"`, exige
`status="active"` e `expiresAt=null`; para `trial` e `monthly`, exige
`expiresAt` não nulo e posterior a `issuedAt` e ao instante atual. Já o
`ActivationController` (porta única de `automationAllowed`) é mais estrito:
exige o prefixo `{"alg":"ES256",` ao normalizar o código colado
(`normalizeActivationInput`), rejeita `past_due` (e os demais status fora do par
da modalidade) e aceita apenas `trial -> "trialing"`,
`monthly -> "active"` e `lifetime -> "active"` com `expiresAt=null`. Qualquer
falha de leitura, formato, assinatura, combinação `plan`/`status` ou expiração
mantém a automação travada (*fail-closed*).

## Verificação local

Na raiz do repositório, execute:

```bash
python3 -B -m unittest discover -s contracts/tests -v
```

Os testes validam as restrições do esquema `license-claims.schema.json`
(campos fechados, versão `1`, `status` restrito a `trialing`/`active` e
combinações `plan`/`status`/`expiresAt` para `lifetime`, `trial` e `monthly`).
