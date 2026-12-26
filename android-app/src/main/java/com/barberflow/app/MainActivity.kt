package com.barberflow.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var database: AppDatabase
    private var openUpdatesRequest by mutableIntStateOf(0)
    private var openActivationRequest by mutableIntStateOf(0)
    private var openRoboGuiaRequest by mutableIntStateOf(0)
    private var openBateriaRequest by mutableIntStateOf(0)
    private var openTabRequest by mutableIntStateOf(0)
    private var openTabName by mutableStateOf<String?>(null)
    private var consumedNotificationKey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Pedidos de aviso recebidos com o app aberto sobrevivem à recriação (ex.: giro durante gravação).
        if (savedInstanceState != null) {
            openUpdatesRequest = savedInstanceState.getInt(STATE_OPEN_UPDATES_REQUEST, 0)
            openActivationRequest = savedInstanceState.getInt(STATE_OPEN_ACTIVATION_REQUEST, 0)
            openRoboGuiaRequest = savedInstanceState.getInt(STATE_OPEN_ROBO_GUIA_REQUEST, 0)
            openBateriaRequest = savedInstanceState.getInt(STATE_OPEN_BATERIA_REQUEST, 0)
            openTabRequest = savedInstanceState.getInt(STATE_OPEN_TAB_REQUEST, 0)
            openTabName = savedInstanceState.getString(STATE_OPEN_TAB_NAME)
            consumedNotificationKey = savedInstanceState.getString(STATE_CONSUMED_NOTIFICATION_KEY)
        }
        val request = readNotificationRequest(intent, checkHistoryFlag = true)
        val initialOpenUpdates = savedInstanceState == null && request?.openUpdates == true
        val initialOpenActivation = savedInstanceState == null && request?.openActivation == true
        val initialOpenRoboGuia = savedInstanceState == null && request?.openRoboGuia == true
        val initialOpenBateria = savedInstanceState == null && request?.openBateria == true
        val initialOpenTab = if (savedInstanceState == null) request?.openTab else null
        if (request != null) {
            clearNotificationExtras(intent)
            if (savedInstanceState == null || request.key != consumedNotificationKey) {
                consumedNotificationKey = request.key
                // Após morte de processo (savedInstanceState != null), OperationalApp restaura `nav` salvo
                // e ignora `initialDestination`: o destino precisa chegar pelos contadores de pedido.
                if (savedInstanceState != null) {
                    applyNotificationRequest(request)
                }
            }
        }
        addOnNewIntentListener { newIntent ->
            setIntent(newIntent)
            val incoming = readNotificationRequest(newIntent, checkHistoryFlag = false)
            if (incoming != null) {
                clearNotificationExtras(newIntent)
                consumedNotificationKey = incoming.key
                applyNotificationRequest(incoming)
            }
        }
        // Android 15 já desenha sob as barras do sistema. O app só tem tema claro: ícones escuros nas duas barras.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent {
            AppEntry(
                db = database,
                initialDestination = when {
                    initialOpenUpdates -> Destination.InstalacaoItem(InstallItem.ATUALIZACOES)
                    initialOpenActivation -> Destination.InstalacaoItem(InstallItem.ATIVACAO)
                    initialOpenRoboGuia -> Destination.RoboGuia
                    initialOpenBateria -> Destination.Bateria
                    initialOpenTab != null -> Destination.Tab(initialOpenTab)
                    else -> null
                },
                openUpdatesRequest = openUpdatesRequest,
                openActivationRequest = openActivationRequest,
                openTabRequest = openTabRequest,
                openTab = openTabName?.let { name -> MainTab.entries.firstOrNull { it.name == name } },
                openRoboGuiaRequest = openRoboGuiaRequest,
                openBateriaRequest = openBateriaRequest,
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_OPEN_UPDATES_REQUEST, openUpdatesRequest)
        outState.putInt(STATE_OPEN_ACTIVATION_REQUEST, openActivationRequest)
        outState.putInt(STATE_OPEN_ROBO_GUIA_REQUEST, openRoboGuiaRequest)
        outState.putInt(STATE_OPEN_BATERIA_REQUEST, openBateriaRequest)
        outState.putInt(STATE_OPEN_TAB_REQUEST, openTabRequest)
        outState.putString(STATE_OPEN_TAB_NAME, openTabName)
        outState.putString(STATE_CONSUMED_NOTIFICATION_KEY, consumedNotificationKey)
    }

    private fun applyNotificationRequest(request: NotificationRequest) {
        if (request.openUpdates) {
            openUpdatesRequest += 1
        }
        if (request.openActivation) {
            openActivationRequest += 1
        }
        if (request.openRoboGuia) {
            openRoboGuiaRequest += 1
        }
        if (request.openBateria) {
            openBateriaRequest += 1
        }
        if (request.openTab != null) {
            openTabName = request.openTab.name
            openTabRequest += 1
        }
    }

    companion object {
        private const val STATE_OPEN_UPDATES_REQUEST = "open_updates_request"
        private const val STATE_OPEN_ACTIVATION_REQUEST = "open_activation_request"
        private const val STATE_OPEN_ROBO_GUIA_REQUEST = "open_robo_guia_request"
        private const val STATE_OPEN_BATERIA_REQUEST = "open_bateria_request"
        private const val STATE_OPEN_TAB_REQUEST = "open_tab_request"
        private const val STATE_OPEN_TAB_NAME = "open_tab_name"
        private const val STATE_CONSUMED_NOTIFICATION_KEY = "consumed_notification_key"

        private data class NotificationRequest(
            val openUpdates: Boolean,
            val openActivation: Boolean,
            val openRoboGuia: Boolean,
            val openBateria: Boolean,
            val openTab: MainTab?,
            val dataString: String?,
        ) {
            val key: String
                get() = "u=$openUpdates|a=$openActivation|r=$openRoboGuia|b=$openBateria|t=${openTab?.name.orEmpty()}|d=${dataString.orEmpty()}"
        }

        private fun readNotificationRequest(intent: Intent?, checkHistoryFlag: Boolean): NotificationRequest? {
            if (intent == null) return null
            if (checkHistoryFlag && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
                return null
            }
            val openUpdates = wantsOpenUpdates(intent)
            val openActivation = wantsOpenActivation(intent)
            val openRoboGuia = wantsOpenRoboGuia(intent)
            val openBateria = wantsOpenBateria(intent)
            val openTab = requestedTab(intent)
            if (!openUpdates && !openActivation && !openRoboGuia && !openBateria && openTab == null) {
                return null
            }
            return NotificationRequest(
                openUpdates = openUpdates,
                openActivation = openActivation,
                openRoboGuia = openRoboGuia,
                openBateria = openBateria,
                openTab = openTab,
                dataString = intent.dataString,
            )
        }

        private fun clearNotificationExtras(intent: Intent?) {
            intent?.removeExtra(EXTRA_OPEN_UPDATES)
            intent?.removeExtra(EXTRA_OPEN_ACTIVATION)
            intent?.removeExtra(EXTRA_OPEN_ROBO_GUIA)
            intent?.removeExtra(EXTRA_OPEN_BATERIA)
            intent?.removeExtra(EXTRA_OPEN_TAB)
        }

        const val EXTRA_OPEN_UPDATES: String = "com.salaoemdia.app.EXTRA_OPEN_UPDATES"
        const val EXTRA_OPEN_ACTIVATION: String = "com.salaoemdia.app.EXTRA_OPEN_ACTIVATION"
        const val EXTRA_OPEN_ROBO_GUIA: String = "com.salaoemdia.app.EXTRA_OPEN_ROBO_GUIA"
        const val EXTRA_OPEN_BATERIA: String = "com.salaoemdia.app.EXTRA_OPEN_BATERIA"

        /** Nome de uma aba ([MainTab.name]) que a notificação quer abrir (Clientes para o pedido do barbeiro, Hoje para horários). */
        const val EXTRA_OPEN_TAB: String = "com.barberflow.app.EXTRA_OPEN_TAB"

        /** Abre o app numa aba. [data] só torna a intenção única por notificação (o Android compara por ela e não pelos extras). */
        fun openTabIntent(context: Context, tab: MainTab, data: Uri? = null): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_TAB, tab.name)
                .setData(data)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun requestedTab(intent: Intent?): MainTab? {
            val name = intent?.getStringExtra(EXTRA_OPEN_TAB) ?: return null
            return MainTab.entries.firstOrNull { it.name == name }
        }

        private fun notificationUri(source: String?, fallback: String): Uri {
            val segment = source?.trim()?.trim('/')?.takeIf { it.isNotEmpty() } ?: fallback
            return Uri.parse("salao://notif/$segment")
        }

        fun openUpdatesIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_UPDATES, true)
                .setData(notificationUri(null, "update"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenUpdates(intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_OPEN_UPDATES, false) == true

        fun openActivationIntent(context: Context, source: String? = null): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_ACTIVATION, true)
                .setData(notificationUri(source, "activation"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenActivation(intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_OPEN_ACTIVATION, false) == true

        fun openRoboGuiaIntent(context: Context, source: String? = null): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_ROBO_GUIA, true)
                .setData(notificationUri(source, "robo-guia"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenRoboGuia(intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_OPEN_ROBO_GUIA, false) == true

        fun openBateriaIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_BATERIA, true)
                .setData(notificationUri(null, "battery"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenBateria(intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_OPEN_BATERIA, false) == true
    }
}
