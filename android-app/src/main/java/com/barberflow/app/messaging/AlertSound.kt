package com.barberflow.app.messaging

import android.os.Build
import androidx.core.app.NotificationCompat

/** Grupo dos avisos que tocam. Sem resumo: quem junta a bandeja é o próprio Android, depois de o aviso tocar. */
private const val ALERT_GROUP = "avisos_que_tocam"

/**
 * Só para os avisos que devem TOCAR. No Android 16, um aviso sem grupo que chega com outro aviso do app na bandeja é
 * juntado pelo sistema antes de tocar e sai mudo; com grupo próprio e o toque em cada um, ele toca ao chegar.
 * Abaixo do 36 nada muda. Um `setSilent(true)` continua mudo: no `build()` o androidx passa o toque para o resumo, que
 * aqui não existe.
 */
internal fun NotificationCompat.Builder.keepSoundOnAndroid16(): NotificationCompat.Builder {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        setGroup(ALERT_GROUP)
        setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
    }
    return this
}
