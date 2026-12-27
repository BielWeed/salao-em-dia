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
- **Ativação offline:** a ferramenta do dono (`:license-tool` / `ActivationIssuer`) emite tokens
  com `businessId == deviceId` (para aparelhos reais, UUID v8 derivado de `ANDROID_ID` +
  `packageName` via `DeviceCode.deviceIdFor`) nas modalidades abaixo:
  - **Teste grátis (`--teste [--dias <1 a 30>]`):** `plan="trial"`, `status="trialing"` e
    `expiresAt` preenchido (fim do dia — 23:59:59 em `America/Sao_Paulo`; padrão de 7 dias,
    faixa de 1 a 30 dias).
  - **Plano pago com prazo (`--meses <1|3|6>`):** `plan="monthly"`, `status="active"` e
    `expiresAt` preenchido (fim do dia — 23:59:59 em `America/Sao_Paulo` — para durações de
    **1, 3 ou 6 meses**, somando sobre o vencimento pago ainda válido salvo com `--do-zero`).
  - **Código do revisor do Google Play (`--revisor`):** usa o identificador fixo
    `DeviceCode.REVIEW_DEVICE_ID` (`7f4c9a2e-3b1d-4e85-9c6a-2d8f1b4e7a39`, **UUID v4** —
    nunca colide com `DeviceCode.deviceIdFor`, que gera sempre UUID v8), com `plan="monthly"`,
    `status="active"` e validade emitida de **12 meses** (sem soma de vencimento anterior e sem
    gravação no `registro.csv`). No aplicativo, o `ActivationController` só aceita esse código
    quando `acceptReviewCode = true` — habilitado **exclusivamente na variante Google Play**
    (`-Pdistribuicao=play` / `BuildConfig.PLAY_DISTRIBUTION`), impondo ainda o teto máximo de
    **400 dias** (`DeviceCode.REVIEW_MAX_DAYS`) entre `issuedAt` e `expiresAt`; no APK direto
    (`acceptReviewCode = false`), o código do revisor é recusado.
  - **Vitalício (venda única):** `plan="lifetime"`, `status="active"` e `expiresAt=null`.

O aplicativo (`android-app`) embute somente chaves públicas SPKI
(`android-app/licensing-keys.json`) e verifica assinatura e `businessId`/`deviceId`. Há uma
diferença intencional entre a camada de verificação de assinatura/tempo (`LicenseVerifier`) e
o contrato operacional de emissão e ativação (`ActivationIssuer` / `ActivationController`,
espelhados por `license-claims.schema.json`):

- **`LicenseVerifier`** (camada mais geral): aceita `plan` em `{"trial", "monthly", "lifetime"}`
  e `status` em `{"trialing", "active", "past_due"}`; aplica tolerância de relógio de até 300 s
  no passado do relógio local (`issuedAt <= now + 300s`); para `plan="lifetime"`, exige
  `status="active"` e `expiresAt=null`; para `trial` e `monthly`, exige `expiresAt` não nulo e
  posterior a `issuedAt` e a `now`, **sem exigir o par estrito** `trial -> "trialing"` ou
  `monthly -> "active"` (isto é, o verificador sozinho aceitaria `past_due` ou `trial`+`active` /
  `monthly`+`trialing`).
- **`ActivationIssuer` e `ActivationController`** (espelhados por `license-claims.schema.json`,
  porta única de `automationAllowed`): não emitem nem aceitam `past_due`; exigem o prefixo
  `{"alg":"ES256",` ao normalizar o código colado (`normalizeActivationInput`); e exigem o par
  estrito de cada modalidade — `trial -> "trialing"` (`expiresAt != null`), `monthly -> "active"`
  (`expiresAt != null`) e `lifetime -> "active"` (`expiresAt=null`). Qualquer falha de leitura,
  formato, assinatura, combinação `plan`/`status`, validade do código do revisor ou expiração
  mantém a automação travada (*fail-closed*).

## Verificação local

Na raiz do repositório, execute:

```bash
python3 -B -m unittest discover -s contracts/tests -v
```

No Windows, quando `python3` não estiver disponível, use `python` ou `py -3`:

```powershell
py -3 -B -m unittest discover -s contracts/tests -v
# ou: python -B -m unittest discover -s contracts/tests -v
```

Os testes validam tanto a estrutura quanto payloads reais contra `license-claims.schema.json`
usando apenas a biblioteca padrão do Python (campos fechados, `version == 1`, `status` restrito
a `trialing`/`active` sem `past_due`, combinações `plan`/`status`/`expiresAt` para `trial`,
`monthly` de 1/3/6 meses, `lifetime` e `REVIEW_DEVICE_ID` UUID v4). O `$id` de
`license-claims.schema.json` é preservado por compatibilidade.
