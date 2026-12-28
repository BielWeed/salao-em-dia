# Contrato de licença

Resta neste diretório apenas o esquema JSON do token de ativação assinado
(`license-claims.schema.json`). O produto funciona sem servidor e sem conta
(ativação permanente ou por prazo): não há mais contratos de webhook, checkout
ou cadastro remoto.

## Formato do token (`license-claims.schema.json` e `ActivationIssuer.kt`)

O código de ativação é um JWS compacto assinado com **ES256** (EC P-256 /
`secp256r1`, assinatura JOSE `r || s` de 64 bytes em formato P1363) no formato
`header.claims.signature` (Base64url sem padding):

- **Cabeçalho emitido (`ActivationIssuer.kt`):** formato JSON fixo
  `{"alg":"ES256","typ":"JWT","kid":"<id-da-chave>"}` (com `kid` não vazio,
  até 128 caracteres e sem caracteres de controle `< 0x20`).
  - O `ActivationController` exige o prefixo exato `{"alg":"ES256",`
    (Base64url `eyJhbGciOiJFUzI1NiIs`) ao normalizar o código colado; o
    `LicenseVerifier` é mais geral e aceita qualquer ordem das chaves
    `{"alg","typ","kid"}` com `alg="ES256"` e `typ="JWT"`.
- **Claims obrigatórios (sem campos extras):** `version` (`1`), `licenseId`,
  `businessId`, `deviceId`, `plan`, `status`, `issuedAt` e `expiresAt`.
  - Os UUIDs (`licenseId`, `businessId`, `deviceId`) são sempre emitidos em
    minúsculas (`toString().lowercase(Locale.ROOT)`).
  - Os carimbos de data/hora (`issuedAt` e `expiresAt`) são serializados com
    `Instant.toString()` em UTC (`Z`).
- **Ativação offline:** a ferramenta do dono (`:license-tool` / `ActivationIssuer`)
  emite tokens com `businessId == deviceId` (para aparelhos reais, UUID v8
  derivado de `ANDROID_ID` + `packageName` via `DeviceCode.deviceIdFor`) nas
  modalidades abaixo:
  - **Teste grátis (`--teste [--dias <1 a 30>]`):** `plan="trial"`,
    `status="trialing"` e `expiresAt` preenchido (fim do dia — 23:59:59 em
    `America/Sao_Paulo`; padrão de 7 dias, faixa de 1 a 30 dias).
  - **Plano pago com prazo (`--meses <1|3|6>`):** `plan="monthly"`,
    `status="active"` e `expiresAt` preenchido (fim do dia — 23:59:59 em
    `America/Sao_Paulo` — para durações de **1, 3 ou 6 meses**, somando sobre
    o vencimento pago ainda válido, salvo com `--do-zero`).
  - **Código do revisor do Google Play (`--revisor`):** usa o identificador
    fixo `DeviceCode.REVIEW_DEVICE_ID`
    (`7f4c9a2e-3b1d-4e85-9c6a-2d8f1b4e7a39`, **UUID v4** — nunca colide com
    `DeviceCode.deviceIdFor`, que gera sempre UUID v8), com `plan="monthly"`,
    `status="active"` e validade emitida de **12 meses** (sem soma de
    vencimento anterior e sem gravação no `registro.csv`). No aplicativo, o
    `ActivationController` só aceita esse código quando
    `acceptReviewCode = true` — habilitado **exclusivamente na variante Google
    Play** (`-Pdistribuicao=play` / `BuildConfig.PLAY_DISTRIBUTION`), impondo
    ainda o teto máximo de **400 dias** (`DeviceCode.REVIEW_MAX_DAYS`) entre
    `issuedAt` e `expiresAt`; no APK direto (`acceptReviewCode = false`), o
    código do revisor é recusado.
  - **Vitalício (venda única):** `plan="lifetime"`, `status="active"` e
    `expiresAt=null`.

## Código do aparelho (`DeviceCode.kt`)

- **Formato legível (`format` / `parse`):** 28 caracteres do alfabeto
  Crockford Base32 (`0123456789ABCDEFGHJKMNPQRSTVWXYZ`) exibidos em **7 grupos
  de 4** separados por hífen:
  - **26 caracteres de dados:** os 128 bits do UUID + 2 bits de preenchimento
    zero à direita;
  - **2 caracteres de conferência:** soma ponderada
    `(soma de (i + 1) * v_i, i = 0..25) mod 1021`, codificada em base 32
    big-endian. O `parse` ignora espaços, hífens/traços tipográficos,
    invisíveis e caixa ASCII, aceita `O -> 0` e `I/L -> 1`, e recusa tamanho,
    alfabeto, bits de preenchimento ou dígito verificador inválidos.
- **Derivação (`deviceIdFor(androidId, packageName)`):** normaliza `androidId`
  com `trim().lowercase(Locale.ROOT)` e gera um UUID v8 (variante RFC 4122) a
  partir do SHA-256 de `"barber-flow/device/v1|<androidId>|<packageName>"`.
  Recusa (`IllegalArgumentException`) quando:
  - `ANDROID_ID` normalizado é vazio;
  - `ANDROID_ID` é o valor genérico conhecido `"9774d56d682e549c"`;
  - `ANDROID_ID` é formado por um único caractere repetido;
  - `packageName` está em branco.

## Verificação e controle no aplicativo

O aplicativo (`android-app`) embute somente chaves públicas SPKI
(`android-app/licensing-keys.json`). Há uma separação intencional entre a
camada criptográfica/estrutural (`LicenseVerifier`) e a camada operacional de
ativação (`ActivationController`, alinhada a `license-claims.schema.json`):

- **`LicenseVerifier.kt`:**
  - Exige `token.length in 1..16_384` e exatamente 3 segmentos separados por `.`.
  - Decodifica cada segmento com **Base64url canônico sem padding** (caracteres
    `A-Z`, `a-z`, `0-9`, `-`, `_` e re-codificação idêntica ao segmento original).
  - Decodifica header e claims como **UTF-8 estrito**
    (`CodingErrorAction.REPORT`) e **JSON estrito** (`StrictManifestJson`: sem
    chaves duplicadas, sem comentários e `version` inteiro literal `1` lido
    como `Long`).
  - Exige UUIDs canônicos em `licenseId`, `businessId` e `deviceId`
    (`result.toString() == raw.lowercase(Locale.ROOT)`, recusando formas curtas;
    tokens emitidos por `ActivationIssuer` vêm sempre em minúsculas) e carimbos
    aceitos por `Instant.parse` (somente UTC `Z`).
  - Confere a chave pública em `trustedKeys[kid]` como `ECPublicKey` na curva
    **EC P-256 (`secp256r1`)** (curva, gerador, ordem e cofator) e valida a
    assinatura JOSE `r || s` de 64 bytes convertida para DER via
    `SHA256withECDSA`.
  - Camada propositalmente mais permissiva nas combinações: aceita `plan` em
    `{"trial", "monthly", "lifetime"}` e `status` em
    `{"trialing", "active", "past_due"}`; aplica tolerância de até `300 s` no
    futuro (`issuedAt <= now + 300s`); para `lifetime`, exige `status="active"`
    e `expiresAt=null`; para `trial`/`monthly`, exige `expiresAt` não nulo e
    posterior a `issuedAt` e a `now`, sem impor os pares estritos
    `trial -> "trialing"` ou `monthly -> "active"`.
- **`ActivationController.kt` (porta única de `automationAllowed`):**
  - Impõe o contrato estrito do schema: não aceita `past_due`, exige
    `{"alg":"ES256",` ao normalizar a entrada (`normalizeActivationInput`), e
    exige `trial -> "trialing"` (`expiresAt != null`), `monthly -> "active"`
    (`expiresAt != null`) e `lifetime -> "active"` (`expiresAt=null`).
  - **Vitalício (`lifetime`):** sempre conferido primeiro e com o relógio fixo
    `9999-01-01T00:00:00Z` (`ACTIVATION_CLOCK`), isolando quem comprou para
    sempre de problemas de relógio.
  - **Planos com prazo (`trial` e `monthly`):** valida assinatura e aparelho
    passando `now = declared.issuedAt` ao `LicenseVerifier` e depois compara
    `expiresAt` contra `effectiveNow = max(relógio, seen, issuedAt)`. Saltos
    adiante maiores que `24 h` (`JUMP_LIMIT_MS`) exigem confirmação de `6 h`
    (`JUMP_CONFIRM_MS`) de `uptime` contínuo com tolerância de deriva de `2 min`
    (`JUMP_DRIFT_MS`) antes de avançar `seen` (sem `uptime`, todo instante é
    aceito na hora).
  - **Revogação local (`deactivate()`):** apaga o token guardado e, havendo
    licença válida identificada, grava seu `licenseId` em `RevokedLicenseStore`
    (preservando o relógio visto em `ActivationClockStore`), impedindo reuso do
    mesmo código revogado.
  - **Revisor Google Play (`REVIEW_DEVICE_ID`):** quando `acceptReviewCode`
    está ativo, aceita exclusivamente `plan="monthly"` + `status="active"` com
    duração entre `0` e `400` dias (`DeviceCode.REVIEW_MAX_DAYS`); `trial` para
    `REVIEW_DEVICE_ID` é recusado. Qualquer erro mantém a automação travada
    (*fail-closed*).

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
