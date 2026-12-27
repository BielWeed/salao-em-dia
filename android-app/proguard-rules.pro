# Regras R8 preparadas para release hardening. `isMinifyEnabled = false` continua desligado em
# android-app/build.gradle.kts até validar um APK release minificado em aparelho/testes e guardar mapping.txt.
#
# Checklist antes de ligar `isMinifyEnabled = true`:
# 1. Validar APK release minificado com as regras abaixo e guardar mapping.txt de cada release.
# 2. Conferir criação reflexiva de ViewModel e persistência/restauração de todos os enums abaixo.
# 3. Conferir legibilidade de stack traces e `error.javaClass.simpleName` nos logs de diagnóstico:
#    BarberRequestAlerts.kt, BatteryReminder.kt, BlindWindowNotice.kt, KeepAlive.kt,
#    OwnerNotices.kt, PaidReminder.kt, RoboLigadoService.kt, RobotAlerts.kt,
#    RobotWatchdog.kt, StoppedWithoutWarning.kt, TrialReminder.kt,
#    WhatsAppNotificationService.kt, UpdateBackgroundCheck.kt, UpdateNotification.kt.

# Stack traces legíveis em diagnóstico/relatórios.
-keepattributes SourceFile,LineNumberTable

# Nomes de exceções usados em logs (`error.javaClass.simpleName`); `-keepnames` ainda permite podar classes mortas.
-keepnames class * extends java.lang.Throwable

# R8 não encontra RuntimeEnvironment no APK de produção (`Class.forName` em AndroidKeyStoreSecretBox para Robolectric 4.14).
-dontwarn org.robolectric.RuntimeEnvironment

# ViewModel criado por reflexão (`SavedStateHandle` ou fallback sem argumentos).
-keep class com.barberflow.app.contatos.ContatosFluxo {
    <init>();
    <init>(androidx.lifecycle.SavedStateHandle);
}

# Enums persistidos/restaurados por nome (`valueOf` / `entries.firstOrNull { it.name == ... }`).
-keep enum com.barberflow.app.conversation.Step { *; }
-keep enum com.barberflow.app.conversation.ConversationMode { *; }
-keep enum com.barberflow.app.contatos.FiltroContatos { *; }
-keep enum com.barberflow.app.contatos.EtapaContatos { *; }
-keep enum com.barberflow.app.contatos.ContatosCaminho { *; }
-keep enum com.barberflow.app.instalacao.TelaAjustePasso2 { *; }
-keep enum com.barberflow.app.ui.shell.MainTab { *; }
-keep enum com.barberflow.app.ui.shell.BarbeariaSection { *; }
-keep enum com.barberflow.app.ui.shell.InstallItem { *; }
-keep enum com.barberflow.app.ui.FeedbackKind { *; }
-keep enum com.barberflow.app.agenda.AgendaViewMode { *; }
-keep enum com.barberflow.app.agenda.RemarcarSheetStep { *; }

# Enums persistidos/usados como chave por nome (`.name` em RobotAlerts/RobotWatchState e ActivationPanel.activeLicenseKey).
-keep enum com.barberflow.app.messaging.RobotAlertKind { *; }
-keep enum com.barberflow.app.activation.ActivationPlan { *; }

# Enums persistidos/hasheados por nome ou serializados no Bundle (rememberSaveable):
-keep enum com.barberflow.app.messaging.OperationalIdentitySource { *; }
-keep enum com.barberflow.app.clientesconversas.FiltroClientes { *; }
