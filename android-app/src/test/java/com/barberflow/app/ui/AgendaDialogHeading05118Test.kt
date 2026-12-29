package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.agenda.AgendaDialogTitleText
import com.barberflow.app.agenda.TrocarClienteConfirmDialog
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.ZoneId

/** Garante que AgendaDialogTitleText expoe heading() mesmo quando chamado sem textModifier. */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class AgendaDialogHeading05118Test : ClientesHarness() {
    private fun findUnmergedText(expected: String): SemanticsNode? =
        allUnmergedNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expected }
        }

    private fun awaitUnmergedText(expected: String): SemanticsNode {
        var found = findUnmergedText(expected)
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = findUnmergedText(expected)
        }
        assertNotNull("esperava texto '$expected' na arvore sem mesclar", found)
        return checkNotNull(found)
    }

    @Test(timeout = 30_000)
    fun `AgendaDialogTitleText sem modifier expoe SemanticsProperties Heading`() {
        mostrar { AgendaDialogTitleText("Cancelar este agendamento?") }
        val node = awaitUnmergedText("Cancelar este agendamento?")
        assertTrue("AgendaDialogTitleText precisa expor heading()", node.config.contains(SemanticsProperties.Heading))
    }

    @Test(timeout = 30_000)
    fun `TrocarClienteConfirmDialog expoe Heading sem passar textModifier`() {
        mostrar {
            TrocarClienteConfirmDialog(
                startsAtEpochMs = 1_928_581_200_000L,
                zone = ZoneId.of("America/Sao_Paulo"),
                currentClientName = "Ana",
                newClientName = "Bia",
                enabled = true,
                onConfirm = {},
                onDismiss = {},
            )
        }
        val node = awaitUnmergedText("Trocar cliente?")
        assertTrue("TrocarClienteConfirmDialog precisa expor heading()", node.config.contains(SemanticsProperties.Heading))
    }
}
