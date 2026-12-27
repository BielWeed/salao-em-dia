package com.barberflow.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.DadosDanificadosTela
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalExecutionViewModel
import com.barberflow.app.RestoreCompletion
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.GraphicsMode.Mode.NATIVE

@GraphicsMode(NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class CopiaDadosPolish0599Test : ClientesHarness() {
    private var db: AppDatabase? = null
    private val reabrirOriginal = BancoDanificado.reabrirApp

    @Before
    fun preparaAmbiente() {
        BancoDanificado.reabrirApp = {}
    }

    @After
    fun limpaAmbiente() {
        // Destrói a Activity antes de fechar o banco em memória para encerrar coletas de Flow sem corrida.
        fechaHarness()
        BancoDanificado.reabrirApp = reabrirOriginal
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }
    }

    private fun seedDamagePrefs(context: Context, dano: DanoNoBanco) {
        context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE).edit()
            .clear()
            .putLong("hora", dano.hora)
            .putString("arquivo", dano.arquivo)
            .commit()
    }

    private fun findProgressLiveNode(): SemanticsNode? =
        allNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Em andamento…")
        }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(description, condition())
    }

    @Test(timeout = 30_000)
    fun `operational app progress indicator announces polite live region and description while busy`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("completed", true).commit()
        val database = openInMemoryDb()

        val launched = mostrar {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.COPIA)),
            )
        }
        awaitCondition("esperava tela Cópia de segurança pronta") {
            texts().contains("Fazer cópia agora")
        }
        assertNull("sem progresso antes de busy", findProgressLiveNode())

        val execState = ViewModelProvider(launched)[OperationalExecutionViewModel::class.java].state
        execState.onBusyChange(true)
        settle()
        assertNotNull(
            "LinearProgressIndicator precisa anunciar LiveRegionMode.Polite e contentDescription enquanto busy",
            findProgressLiveNode(),
        )

        execState.onBusyChange(false)
        settle()
        assertNull("progresso deve sumir quando busy termina", findProgressLiveNode())
    }

    @Test(timeout = 30_000)
    fun `dados danificados progress indicator announces polite live region and description while ocupado`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dano = DanoNoBanco(hora = 1000L, arquivo = "barber-flow.db.danificado-1000")
        seedDamagePrefs(context, dano)
        val database = openInMemoryDb()
        val gate = CompletableDeferred<Unit>()

        mostrar {
            DadosDanificadosTela(
                db = database,
                dano = dano,
                zerar = {
                    gate.await()
                    RestoreCompletion.COMPLETE
                },
            )
        }
        assertNull("sem progresso antes de ocupado", findProgressLiveNode())

        clicar("Começar do zero")
        mostra("Começar do zero?")
        clicar("Sim, começar do zero")
        awaitCondition("esperava barra de progresso em DadosDanificadosTela") {
            findProgressLiveNode() != null
        }

        gate.complete(Unit)
        awaitCondition("esperava saída do estado ocupado") {
            findProgressLiveNode() == null
        }
    }

    @Test(timeout = 30_000)
    fun `dados danificados closes comecar do zero dialog when ocupado turns true`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dano = DanoNoBanco(hora = 2000L, arquivo = "barber-flow.db.danificado-2000")
        seedDamagePrefs(context, dano)
        val database = openInMemoryDb()
        val gate = CompletableDeferred<Unit>()

        val launched = mostrar {
            DadosDanificadosTela(
                db = database,
                dano = dano,
                restaurar = { _, _ ->
                    gate.await()
                    RestoreCompletion.COMPLETE
                },
            )
        }

        clicar("Restaurar uma cópia")
        val pickerRequest = shadowOf(launched).nextStartedActivityForResult
        assertNotNull("esperava seletor do SAF", pickerRequest)

        // Enquanto o seletor está em voo antes do ON_RESUME, "Começar do zero" não pode abrir.
        clicar("Começar do zero")
        naoMostra("Começar do zero?")

        // Dispara ON_PAUSE -> ON_RESUME liberando a guarda antes do resultado atrasado do SAF chegar.
        val ciclo = launched.lifecycle as LifecycleRegistry
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        settle()

        clicar("Começar do zero")
        mostra("Começar do zero?")

        shadowOf(launched).receiveResult(
            pickerRequest.intent,
            Activity.RESULT_OK,
            Intent().setData(Uri.parse("content://teste/copia.json")),
        )
        settle()

        awaitCondition("diálogo Começar do zero? precisa fechar quando ocupado vira true") {
            !texts().contains("Começar do zero?") && findProgressLiveNode() != null
        }

        gate.complete(Unit)
        awaitCondition("esperava fim da restauração") {
            findProgressLiveNode() == null
        }
        naoMostra("Começar do zero?")
    }

    @Test(timeout = 30_000)
    fun `dados danificados closes comecar do zero dialog when dano changes`() {
        val database = openInMemoryDb()
        val danoState = mutableStateOf(DanoNoBanco(hora = 3000L, arquivo = "barber-flow.db.danificado-3000"))

        mostrar {
            DadosDanificadosTela(db = database, dano = danoState.value)
        }

        clicar("Começar do zero")
        mostra("Começar do zero?")

        danoState.value = DanoNoBanco(hora = 4000L, arquivo = "barber-flow.db.danificado-4000")
        settle()

        naoMostra("Começar do zero?")
    }

    @Test(timeout = 30_000)
    fun `copia panel closes and never stacks eraseDialog when restoreUri arrives`() {
        val restoreUriState = mutableStateOf<Uri?>(null)
        mostrar {
            Column {
                CopiaPanel(
                    busy = false,
                    actions = CopiaActions(
                        restoreUri = restoreUriState.value,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = { restoreUriState.value = null },
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                    ),
                )
            }
        }

        clicar("Apagar todos os dados")
        mostra("Apagar todos os dados?")

        restoreUriState.value = Uri.parse("content://barberflow/backup.json")
        settle()

        mostra("Restaurar substitui a agenda atual. Continuar?")
        naoMostra("Apagar todos os dados?")

        restoreUriState.value = null
        settle()
        naoMostra("Restaurar substitui a agenda atual. Continuar?", "Apagar todos os dados?")
    }

    @Test(timeout = 30_000)
    fun `copia panel blocks eraseDialog while picker is in flight and disables erase buttons when busy turns true`() {
        val busyState = mutableStateOf(false)
        val restoreUriState = mutableStateOf<Uri?>(null)
        var pickerInFlight = true

        mostrar {
            Column {
                CopiaPanel(
                    busy = busyState.value,
                    actions = CopiaActions(
                        restoreUri = restoreUriState.value,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = {},
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                        isFilePickerInFlight = { pickerInFlight },
                    ),
                )
            }
        }

        clicar("Apagar todos os dados")
        naoMostra("Apagar todos os dados?")

        restoreUriState.value = Uri.parse("content://barberflow/backup.json")
        pickerInFlight = false
        settle()
        clickableWithText("Apagar todos os dados").config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        mostra("Restaurar substitui a agenda atual. Continuar?")
        naoMostra("Apagar todos os dados?")

        restoreUriState.value = null
        settle()
        naoMostra("Apagar todos os dados?")
        clicar("Apagar todos os dados")
        mostra("Apagar todos os dados?")

        busyState.value = true
        settle()
        mostra("Apagar todos os dados?")
        assertFalse("Apagar tudo deve ficar desabilitado enquanto busy", clickableWithText("Apagar tudo").isEnabled())
        assertFalse("Cancelar deve ficar desabilitado enquanto busy", clickableWithText("Cancelar").isEnabled())
    }
}
