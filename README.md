# Salão em Dia

**Retomada local:** esta cópia foi derivada do Barber Flow para virar o aplicativo de salão de beleza **Salão em Dia** (`com.salaoemdia.app`, repositório `BielWeed/salao-em-dia`). Agenda, catálogo, expediente, bloqueios e backup usam Room. A integração operacional conecta o motor às notificações por vínculo explícito, consentimento e ativação offline válida; seu funcionamento no WhatsApp continua **PENDING_PHYSICAL_VALIDATION**. O produto opera sem servidor, com ativação offline por código gerado localmente pelo dono (permanente `lifetime`, teste grátis `--teste` de 1 a 30 dias, plano pago `--meses 1|3|6` e código de revisor `--revisor` de 12 meses para a Play Store). Consulte `AVISO-SALAO.md`, `docs/RESUMPTION_PLAN.md`, `docs/VALIDATION_2026-09-16.md` e `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`.

Salão em Dia is an offline-first Android application for deterministic beauty salon scheduling through WhatsApp Business notification replies. All business scheduling data remains local, and licensing uses one-time offline activation codes bound to the device—no backend server is required.

> **Project status:** under active development. Real WhatsApp notification behavior, battery-management scenarios, and release signing require the external validations listed in the project documentation. No production credentials or private signing keys are included.

## Repository map

| Path | Purpose |
| --- | --- |
| `android-app/` | Kotlin/Compose application, local persistence, conversation engine, and messaging adapters |
| `licensing-core/` | Shared JVM module for deterministic device IDs and Crockford Base32 device codes |
| `license-tool/` | Owner-side JVM CLI to generate signing keys and issue offline ES256 activation codes |
| `contracts/` | Signed license token JSON schema (`license-claims.schema.json`) |
| `docs/` | Product, architecture, decisions, physical tests, release, and support guidance |
| `scripts/` | Repeatable Linux/macOS shell commands and a Windows PowerShell entry point |
| `.github/workflows/` | CI build, tests, lint, APK artifacts, and secret scanning |

## Prerequisites

- JDK 17 (the supported Android build runtime)
- Android SDK matching the compile SDK declared by `android-app`
- Git; use the checked-in Gradle wrapper when available
- Optional: ADB and an authorized physical Android device

On Linux/macOS, inspect the environment with:

```bash
./scripts/check-prerequisites.sh
./scripts/setup-local.sh
```

On Windows PowerShell:

```powershell
.\scripts\salao-em-dia.ps1 prerequisites
.\scripts\salao-em-dia.ps1 setup
```

`setup-local.sh`/`setup` copies `.env.example` to the ignored `.env` file without overwriting an existing file. Empty external configuration must not prevent local Android builds or domain tests.

## Build and verification

```bash
./scripts/build.sh                 # assemble debug
./scripts/test.sh                  # JVM licensing, Android unit, and contract tests
./scripts/lint.sh                  # Android lint
./scripts/check.sh                 # tests + lint + debug build
./scripts/generate-debug-apk.sh    # build and print APK path
./scripts/clean.sh                 # remove generated build/report outputs only
```

PowerShell `.\scripts\salao-em-dia.ps1 check` and Bash `./scripts/check.sh` run the JVM licensing tests (`:licensing-core:test` and `:license-tool:test`), Android unit tests (`testDebugUnitTest`), Python contract tests (`contracts/tests`), Android lint (`lintDebug`), and debug build (`:android-app:assembleDebug`). In `.github/workflows/ci.yml`, CI runs `android-tests` (4 shards for `TEST_GRUPO=comum`) and `android-tests-nativos` (6 shards for `TEST_GRUPO=nativo`) verified together by `android-tests-completas`; `android` (`TEST_SOMENTE=outros ./scripts/test.sh`, `./scripts/lint.sh`, `:android-app:lintVitalRelease`, `./scripts/build.sh`, uploading reports and debug APKs); `play` (`-Pdistribuicao=play` with `targetSdk` 36 distribution tests, `lintDebug`, `lintVitalRelease`, `assembleDebug`, and merged manifest verification); and `secrets` (`gitleaks` v8.30.1).

## Install and physically validate

With exactly one authorized device visible in `adb devices`:

```bash
./scripts/install-debug-apk.sh
```

Then follow [`docs/PHYSICAL_TEST_PLAN.md`](docs/PHYSICAL_TEST_PLAN.md). Grant notification access explicitly in Android settings. Do not enable hidden permissions or infer that WhatsApp Business behavior passed from emulator/unit results.

## Offline licensing (no server)

Salão em Dia uses **offline activation** with no backend server, user login/account, or in-app payment gateway. Codes are issued locally by the owner in permanent (`lifetime`) or time-limited variants (`--teste` 1–30 days with a 7-day default, `--meses 1|3|6`, and `--revisor` 12 months for Google Play review).

1. The salon installs the app and opens **Instalação › Ativação** to copy its **device code** (derived from `ANDROID_ID` and `packageName` in Crockford Base32: 28 characters in 7×4 groups, including 2 check characters).
2. Outside the app (for example, after Pix payment or for a trial), the owner runs `Gerar-Codigo-Salao-em-Dia.bat` on Windows, picks `1`–`5` (`1` permanent `lifetime`, `2` 7-day free trial, `3` 1-month, `4` 3-month, or `5` 6-month; for `3`–`5`, it checks existing validity and asks `S/N` when renewing), pastes the customer's device code, and gets a signed ES256 **activation code** (copied automatically to the clipboard and logged in `%USERPROFILE%\Documents\SalaoEmDia-Licencas\registro.csv`). Via `license-tool` CLI, the owner can also pass `--teste [--dias <1..30>]`, `--meses <1|3|6>`, or `--revisor` (12-month Google Play reviewer code, not logged to `registro.csv`).
3. The salon pastes the activation code in **Instalação › Ativação** and taps **Ativar**. The app verifies the signature offline against the public key committed in `android-app/licensing-keys.json` and unlocks WhatsApp automation for that device (permanently for `lifetime`, or until expiry for time-limited plans). Reinstalling on the same device keeps the same device code, so the same activation code remains valid.

Without a valid activation code for the current device (permanent `lifetime`, active `trial`, active paid `monthly` plan, or a valid 12-month reviewer code on Play builds), WhatsApp automation remains locked (fail-closed) while local scheduling, catalog, and backup/export remain usable. Conversations are managed under the **Clientes** tab and require explicit consent, notification access, and a valid activation; physical WhatsApp validation remains pending.

The owner's private signing key (`chave-venda.pk8`) and release keystore live exclusively outside the repository in `%USERPROFILE%\Documents\SalaoEmDia-Licencas\` (backed up offline by the owner) and must never enter the repository, Gradle resources, logs, or an APK.

## Environment variables

`.env.example` defines the 3 optional project environment variables read by `android-app/build.gradle.kts` (all left empty by default):

- `SALAO_EM_DIA_RELEASE_DIR`: optional path to the owner's local release vault directory (`release.keystore`, `keystore.properties`, and for direct APK builds `chave-atualizacao.pub`; required only for release tasks such as `assembleRelease`/`bundleRelease`, never for `assembleDebug`). The Gradle build refuses any path containing `BarberFlow` so a Barber Flow key can never sign Salão em Dia.
- `SALAO_EM_DIA_UPDATE_MANIFEST_URL`: optional manual update channel URL for direct APK builds (`docs/UPDATE_CHANNEL.md`, default manifest `https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json`; ignored on Play builds `-Pdistribuicao=play`).
- `SALAO_EM_DIA_UPDATE_PUBLIC_KEY`: optional EC P-256 SPKI base64 public key (fallback for direct APK release builds when `chave-atualizacao.pub` is not in `SALAO_EM_DIA_RELEASE_DIR`; never place a private key here).

Separately, `JAVA_HOME` and `ANDROID_HOME` are optional system environment variables (not entries in `.env.example`) for local JDK 17 and Android SDK paths.

No server URLs, backend secrets, or payment credentials are used by this project.

## Safety and product scope

- Salão em Dia responds only through user-consented Android notification access; it does not send campaigns or spam.
- `RemoteInput` is the primary reply path. Accessibility is not a fallback hidden from users and must remain isolated and optional if ever introduced.
- Local diagnostics redact phone numbers, message content, and access keys.
- Scheduling, services, professionals, availability, customers, and conversation state remain usable offline.
- Consult [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md), [`docs/DEFINITION_OF_DONE.md`](docs/DEFINITION_OF_DONE.md), and [`docs/RELEASE_CHECKLIST.md`](docs/RELEASE_CHECKLIST.md) before declaring a release ready.

## Release boundary

Debug APKs are generated artifacts and are not committed. A distributable release (`com.salaoemdia.app`, repository `BielWeed/salao-em-dia`) additionally requires a human-controlled keystore (via `SALAO_EM_DIA_RELEASE_DIR`), the Salão em Dia production public licensing key in `android-app/licensing-keys.json`, legal review of privacy/terms, and real-device validation. The application never installs updates silently.
