# Keep rules intentionally empty until release hardening (isMinifyEnabled = false).
#
# Checklist de prontidão R8 antes de ligar `isMinifyEnabled = true` em android-app/build.gradle.kts:
# (NÃO ative nenhuma regra antes de validar um APK release minificado em aparelho/testes e guardar o mapping.txt.)
#
# 1. Enums recuperados por nome (valueOf / entries.firstOrNull { it.name == ... }):
#    - com.barberflow.app.conversation.Step (PersistentConversationCoordinator.kt:2386)
#    - com.barberflow.app.conversation.ConversationMode (PersistentConversationCoordinator.kt:2386)
#    - com.barberflow.app.contatos.FiltroContatos (ContatosListaTela.kt:212,217)
#    - com.barberflow.app.instalacao.TelaAjustePasso2 (BateriaScreen.kt:105,115)
#    - com.barberflow.app.ui.shell.MainTab (MainActivity.kt:108,154; AppNavigationState.kt:85,94)
#    - com.barberflow.app.ui.shell.BarbeariaSection (AppNavigationState.kt:86)
#    - com.barberflow.app.ui.shell.InstallItem (AppNavigationState.kt:95)
#    - com.barberflow.app.ui.FeedbackKind (Feedback.kt:65)
#    - Conferir também: com.barberflow.app.agenda.AgendaViewMode (AgendaLogic.kt:43)
#      e com.barberflow.app.agenda.RemarcarSheetStep (RemarcarSheet.kt:156)
#
# 2. Stack traces legíveis em diagnóstico/relatórios:
#    - Avaliar `-keepattributes SourceFile,LineNumberTable` (e `-renamesourcefileattribute SourceFile`).
#
# 3. ViewModel:
#    - com.barberflow.app.contatos.ContatosFluxo (ContatosFluxo.kt:62) — conferir cobertura das regras
#      padrão do androidx.lifecycle (construtor sem argumentos mantido para criação por reflexão).
#
# 4. Nomes de exceções usados em logs de diagnóstico (`error.javaClass.simpleName`):
#    - BarberRequestAlerts.kt, BatteryReminder.kt, BlindWindowNotice.kt, KeepAlive.kt,
#      OwnerNotices.kt, PaidReminder.kt, RoboLigadoService.kt, RobotAlerts.kt,
#      RobotWatchdog.kt, StoppedWithoutWarning.kt, TrialReminder.kt,
#      WhatsAppNotificationService.kt, UpdateBackgroundCheck.kt, UpdateNotification.kt.
#    - Decidir entre preservar nomes de subclasses de Throwable ou usar o mapping.txt na triagem.
