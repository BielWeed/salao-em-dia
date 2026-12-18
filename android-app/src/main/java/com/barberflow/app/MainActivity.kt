package com.barberflow.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var database: AppDatabase
    private var openUpdatesRequest by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialOpenUpdates = savedInstanceState == null && wantsOpenUpdates(intent)
        if (initialOpenUpdates) {
            intent?.removeExtra(EXTRA_OPEN_UPDATES)
        }
        addOnNewIntentListener { newIntent ->
            setIntent(newIntent)
            if (wantsOpenUpdates(newIntent)) {
                newIntent.removeExtra(EXTRA_OPEN_UPDATES)
                openUpdatesRequest += 1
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
                initialDestination = if (initialOpenUpdates) {
                    Destination.InstalacaoItem(InstallItem.ATUALIZACOES)
                } else {
                    null
                },
                openUpdatesRequest = openUpdatesRequest,
            )
        }
    }

    companion object {
        const val EXTRA_OPEN_UPDATES: String = "com.salaoemdia.app.EXTRA_OPEN_UPDATES"

        fun openUpdatesIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_UPDATES, true)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )

        internal fun wantsOpenUpdates(intent: Intent?): Boolean =
            intent?.getBooleanExtra(EXTRA_OPEN_UPDATES, false) == true
    }
}
