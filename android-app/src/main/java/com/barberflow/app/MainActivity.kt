package com.barberflow.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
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
import java.security.MessageDigest
import java.util.UUID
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
    private var nextNotificationRequestSeq = 0
    private var pendingInitialDestinationKey by mutableStateOf<String?>(null)
    private var launchNotificationKey: String? = null
    private val consumedNotificationKeys = LinkedHashSet<String>()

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
            nextNotificationRequestSeq = maxOf(
                savedInstanceState.getInt(STATE_NOTIFICATION_REQUEST_SEQ, 0),
                openUpdatesRequest,
                openActivationRequest,
                openRoboGuiaRequest,
                openBateriaRequest,
                openTabRequest,
            )
            pendingInitialDestinationKey = savedInstanceState.getString(STATE_PENDING_INITIAL_DESTINATION)
            restoreConsumedNotificationKeys(savedInstanceState)
        }
        val request = readNotificationRequest(intent, checkHistoryFlag = true)
        if (request != null) {
            clearNotificationExtras(intent)
            val requestKey = request.key
            if (savedInstanceState == null || !isNotificationKeyConsumed(requestKey)) {
                if (launchNotificationKey == null) {
                    launchNotificationKey = requestKey
                }
                recordConsumedNotificationKey(requestKey)
                if (savedInstanceState == null) {
                    // Persiste o destino inicial até OperationalApp montar `nav` (evita perder o destino ao girar sobre DadosDanificadosTela).
                    pendingInitialDestinationKey = encodeInitialDestination(request)
                } else {
                    // Após morte de processo (savedInstanceState != null), OperationalApp restaura `nav` salvo
                    // e ignora `initialDestination`: o destino precisa chegar pelos contadores de pedido.
                    applyNotificationRequest(request)
                }
            }
        }
        addOnNewIntentListener { newIntent ->
            setIntent(newIntent)
            val incoming = readNotificationRequest(newIntent, checkHistoryFlag = false)
            if (incoming != null) {
                clearNotificationExtras(newIntent)
                recordConsumedNotificationKey(incoming.key)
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
                initialDestination = decodeInitialDestination(pendingInitialDestinationKey),
                openUpdatesRequest = openUpdatesRequest,
                openActivationRequest = openActivationRequest,
                openTabRequest = openTabRequest,
                openTab = openTabName?.let { name -> MainTab.entries.firstOrNull { it.name == name } },
                openRoboGuiaRequest = openRoboGuiaRequest,
                openBateriaRequest = openBateriaRequest,
                onInitialStateConsumed = {
                    if (pendingInitialDestinationKey != null) {
                        pendingInitialDestinationKey = null
                    }
                },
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
        outState.putInt(STATE_NOTIFICATION_REQUEST_SEQ, nextNotificationRequestSeq)
        outState.putString(STATE_PENDING_INITIAL_DESTINATION, pendingInitialDestinationKey)
        outState.putString(STATE_LAUNCH_NOTIFICATION_KEY, launchNotificationKey)
        outState.putStringArrayList(STATE_CONSUMED_NOTIFICATION_KEYS, ArrayList(consumedNotificationKeys))
    }

    private fun restoreConsumedNotificationKeys(savedInstanceState: Bundle) {
        launchNotificationKey = normalizeStoredNotificationKey(
            savedInstanceState.getString(STATE_LAUNCH_NOTIFICATION_KEY),
        )
        consumedNotificationKeys.clear()
        val savedKeys = savedInstanceState.getStringArrayList(STATE_CONSUMED_NOTIFICATION_KEYS)
        if (savedKeys != null) {
            for (key in savedKeys) {
                normalizeStoredNotificationKey(key)?.let(::recordConsumedNotificationKey)
            }
        } else {
            savedInstanceState.getString(STATE_CONSUMED_NOTIFICATION_KEY)
                ?.takeIf { it.isNotEmpty() }
                ?.let { recordConsumedNotificationKey(hashNotificationKey(it)) }
        }
        val pinned = launchNotificationKey
        if (pinned != null && pinned !in consumedNotificationKeys) {
            recordConsumedNotificationKey(pinned)
        }
    }

    private fun isNotificationKeyConsumed(key: String): Boolean =
        key == launchNotificationKey || key in consumedNotificationKeys

    private fun recordConsumedNotificationKey(key: String) {
        // Remove e reinsere para preservar a ordem da mais antiga para a mais recente.
        consumedNotificationKeys.remove(key)
        consumedNotificationKeys.add(key)
        val pinned = launchNotificationKey
        val iterator = consumedNotificationKeys.iterator()
        while (consumedNotificationKeys.size > MAX_CONSUMED_NOTIFICATION_KEYS && iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate != pinned) {
                iterator.remove()
            }
        }
    }

    private fun nextRequestSeq(): Int {
        nextNotificationRequestSeq += 1
        return nextNotificationRequestSeq
    }

    private fun applyNotificationRequest(request: NotificationRequest) {
        pendingInitialDestinationKey = null
        // Cada pedido recebe um número de sequência monotônico único para preservar a ordem exata de chegada
        // quando vários avisos chegam durante uma gravação (`busy == true`) em OperationalApp.
        if (request.openTab != null) {
            openTabName = request.openTab.name
            openTabRequest = nextRequestSeq()
        }
        if (request.openBateria) {
            openBateriaRequest = nextRequestSeq()
        }
        if (request.openRoboGuia) {
            openRoboGuiaRequest = nextRequestSeq()
        }
        if (request.openActivation) {
            openActivationRequest = nextRequestSeq()
        }
        if (request.openUpdates) {
            openUpdatesRequest = nextRequestSeq()
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val STATE_OPEN_UPDATES_REQUEST = "open_updates_request"
        private const val STATE_OPEN_ACTIVATION_REQUEST = "open_activation_request"
        private const val STATE_OPEN_ROBO_GUIA_REQUEST = "open_robo_guia_request"
        private const val STATE_OPEN_BATERIA_REQUEST = "open_bateria_request"
        private const val STATE_OPEN_TAB_REQUEST = "open_tab_request"
        private const val STATE_OPEN_TAB_NAME = "open_tab_name"
        private const val STATE_NOTIFICATION_REQUEST_SEQ = "notification_request_seq"
        private const val STATE_PENDING_INITIAL_DESTINATION = "pending_initial_destination"
        private const val STATE_LAUNCH_NOTIFICATION_KEY = "launch_notification_key"
        private const val STATE_CONSUMED_NOTIFICATION_KEYS = "consumed_notification_keys"
        private const val STATE_CONSUMED_NOTIFICATION_KEY = "consumed_notification_key"
        private const val MAX_CONSUMED_NOTIFICATION_KEYS = 16
        private const val SHA256_HEX_LENGTH = 64
        private const val HEX_CHARS = "0123456789abcdef"
        private const val INITIAL_DEST_UPDATES = "UPDATES"
        private const val INITIAL_DEST_ACTIVATION = "ACTIVATION"
        private const val INITIAL_DEST_ROBO_GUIA = "ROBO_GUIA"
        private const val INITIAL_DEST_BATERIA = "BATERIA"
        private const val INITIAL_DEST_TAB_PREFIX = "TAB:"

        private fun hashNotificationKey(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            val hex = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val value = digest[i].toInt() and 0xFF
                hex[i * 2] = HEX_CHARS[value ushr 4]
                hex[i * 2 + 1] = HEX_CHARS[value and 0x0F]
            }
            return String(hex)
        }

        private fun normalizeStoredNotificationKey(raw: String?): String? =
            raw?.takeIf { it.length == SHA256_HEX_LENGTH && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

        private data class NotificationRequest(
            val openUpdates: Boolean,
            val openActivation: Boolean,
            val openRoboGuia: Boolean,
            val openBateria: Boolean,
            val openTab: MainTab?,
            val dataString: String?,
            val token: String?,
        ) {
            val key: String
                get() = hashNotificationKey(
                    "u=$openUpdates|a=$openActivation|r=$openRoboGuia|b=$openBateria|t=${openTab?.name.orEmpty()}|d=${dataString.orEmpty()}|k=${token.orEmpty()}",
                )
        }

        private fun encodeInitialDestination(request: NotificationRequest): String? = when {
            request.openUpdates -> INITIAL_DEST_UPDATES
            request.openActivation -> INITIAL_DEST_ACTIVATION
            request.openRoboGuia -> INITIAL_DEST_ROBO_GUIA
            request.openBateria -> INITIAL_DEST_BATERIA
            request.openTab != null -> "$INITIAL_DEST_TAB_PREFIX${request.openTab.name}"
            else -> null
        }

        private fun decodeInitialDestination(raw: String?): Destination? = when {
            raw == INITIAL_DEST_UPDATES -> Destination.InstalacaoItem(InstallItem.ATUALIZACOES)
            raw == INITIAL_DEST_ACTIVATION -> Destination.InstalacaoItem(InstallItem.ATIVACAO)
            raw == INITIAL_DEST_ROBO_GUIA -> Destination.RoboGuia
            raw == INITIAL_DEST_BATERIA -> Destination.Bateria
            raw != null && raw.startsWith(INITIAL_DEST_TAB_PREFIX) -> {
                val tabName = raw.removePrefix(INITIAL_DEST_TAB_PREFIX)
                MainTab.entries.firstOrNull { it.name == tabName }?.let { Destination.Tab(it) }
            }
            else -> null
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
                token = safeGetStringExtra(intent, EXTRA_NOTIFICATION_TOKEN),
            )
        }

        private fun clearNotificationExtras(intent: Intent?) {
            safeRemoveExtra(intent, EXTRA_OPEN_UPDATES)
            safeRemoveExtra(intent, EXTRA_OPEN_ACTIVATION)
            safeRemoveExtra(intent, EXTRA_OPEN_ROBO_GUIA)
            safeRemoveExtra(intent, EXTRA_OPEN_BATERIA)
            safeRemoveExtra(intent, EXTRA_OPEN_TAB)
            safeRemoveExtra(intent, EXTRA_NOTIFICATION_TOKEN)
        }

        internal fun safeGetBooleanExtra(intent: Intent?, name: String, defaultValue: Boolean = false): Boolean {
            if (intent == null) return defaultValue
            return try {
                intent.getBooleanExtra(name, defaultValue)
            } catch (_: RuntimeException) {
                Log.w(TAG, "extra booleano de intent ignorado")
                defaultValue
            }
        }

        internal fun safeGetStringExtra(intent: Intent?, name: String): String? {
            if (intent == null) return null
            return try {
                intent.getStringExtra(name)
            } catch (_: RuntimeException) {
                Log.w(TAG, "extra texto de intent ignorado")
                null
            }
        }

        internal fun safeRemoveExtra(intent: Intent?, name: String) {
            if (intent == null) return
            try {
                intent.removeExtra(name)
            } catch (_: RuntimeException) {
                Log.w(TAG, "extra de intent não pôde ser removido")
            }
        }

        const val EXTRA_OPEN_UPDATES: String = "com.salaoemdia.app.EXTRA_OPEN_UPDATES"
        const val EXTRA_OPEN_ACTIVATION: String = "com.salaoemdia.app.EXTRA_OPEN_ACTIVATION"
        const val EXTRA_OPEN_ROBO_GUIA: String = "com.salaoemdia.app.EXTRA_OPEN_ROBO_GUIA"
        const val EXTRA_OPEN_BATERIA: String = "com.salaoemdia.app.EXTRA_OPEN_BATERIA"
        const val EXTRA_NOTIFICATION_TOKEN: String = "com.salaoemdia.app.EXTRA_NOTIFICATION_TOKEN"

        /** Nome de uma aba ([MainTab.name]) que a notificação quer abrir (Clientes para o pedido do barbeiro, Hoje para horários). */
        const val EXTRA_OPEN_TAB: String = "com.barberflow.app.EXTRA_OPEN_TAB"

        /** Abre o app numa aba. [data] só torna a intenção única por notificação (o Android compara por ela e não pelos extras). */
        fun openTabIntent(context: Context, tab: MainTab, data: Uri? = null): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_TAB, tab.name)
                .putExtra(EXTRA_NOTIFICATION_TOKEN, UUID.randomUUID().toString())
                .setData(data)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun requestedTab(intent: Intent?): MainTab? {
            val name = safeGetStringExtra(intent, EXTRA_OPEN_TAB) ?: return null
            return MainTab.entries.firstOrNull { it.name == name }
        }

        private fun notificationUri(source: String?, fallback: String): Uri {
            val segment = source?.trim()?.trim('/')?.takeIf { it.isNotEmpty() } ?: fallback
            return Uri.parse("salao://notif/$segment")
        }

        fun openUpdatesIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_UPDATES, true)
                .putExtra(EXTRA_NOTIFICATION_TOKEN, UUID.randomUUID().toString())
                .setData(notificationUri(null, "update"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenUpdates(intent: Intent?): Boolean =
            safeGetBooleanExtra(intent, EXTRA_OPEN_UPDATES, false)

        fun openActivationIntent(context: Context, source: String? = null): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_ACTIVATION, true)
                .putExtra(EXTRA_NOTIFICATION_TOKEN, UUID.randomUUID().toString())
                .setData(notificationUri(source, "activation"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenActivation(intent: Intent?): Boolean =
            safeGetBooleanExtra(intent, EXTRA_OPEN_ACTIVATION, false)

        fun openRoboGuiaIntent(context: Context, source: String? = null): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_ROBO_GUIA, true)
                .putExtra(EXTRA_NOTIFICATION_TOKEN, UUID.randomUUID().toString())
                .setData(notificationUri(source, "robo-guia"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenRoboGuia(intent: Intent?): Boolean =
            safeGetBooleanExtra(intent, EXTRA_OPEN_ROBO_GUIA, false)

        fun openBateriaIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_BATERIA, true)
                .putExtra(EXTRA_NOTIFICATION_TOKEN, UUID.randomUUID().toString())
                .setData(notificationUri(null, "battery"))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenBateria(intent: Intent?): Boolean =
            safeGetBooleanExtra(intent, EXTRA_OPEN_BATERIA, false)
    }
}
