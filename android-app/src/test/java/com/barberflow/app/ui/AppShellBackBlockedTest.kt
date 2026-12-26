package com.barberflow.app.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.isBackBlocked
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AppShellBackBlockedTest : ClientesHarness() {

    @Test
    fun `bottom navigation tabs stay disabled and ignore clicks and back while backBlocked on CLIENTES`() {
        var nav by mutableStateOf(AppNavigationState(destination = Destination.Tab(MainTab.CLIENTES)))
        var busy by mutableStateOf(true)
        var changes = 0

        mostrar {
            AppShell(
                state = nav,
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                Text("Clientes stub")
            }
        }

        for (tab in MainTab.entries) {
            val item = nodeWithText(tab.label)
            assertFalse("aba '${tab.label}' deve ficar desabilitada com backBlocked=true", item.isEnabled())
            item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(
                "aba '${tab.label}' não pode navegar com backBlocked=true",
                Destination.Tab(MainTab.CLIENTES),
                nav.destination,
            )
            assertEquals(0, changes)
        }

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.CLIENTES), nav.destination)
        assertEquals(0, changes)

        busy = false
        settle()
        for (tab in MainTab.entries) {
            assertTrue("aba '${tab.label}' deve reabilitar quando backBlocked=false", nodeWithText(tab.label).isEnabled())
        }
        clicar(MainTab.HOJE.label)
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        assertEquals(1, changes)
    }

    @Test
    fun `bottom navigation follows backBlocked instead of busy on unblocked tabs`() {
        var nav by mutableStateOf(AppNavigationState(destination = Destination.Tab(MainTab.BARBEARIA)))
        var changes = 0

        mostrar {
            AppShell(
                state = nav,
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = isBackBlocked(busy = true, nav.destination),
            ) {
                Text("Salão stub")
            }
        }

        for (tab in MainTab.entries) {
            assertTrue("aba '${tab.label}' segue habilitada quando backBlocked=false", nodeWithText(tab.label).isEnabled())
        }
        clicar(MainTab.HOJE.label)
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        assertEquals(1, changes)
    }
}
