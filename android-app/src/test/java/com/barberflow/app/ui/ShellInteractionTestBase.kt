package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.robolectric.Shadows.shadowOf

/**
 * Base comum de [ShellAgendaEInstalacaoInteractionTest] e [ShellFluxosERotacaoInteractionTest], que dividem a antiga
 * ShellInteractionTest em duas classes de 22 testes para ficar abaixo do teto do [FreshSandboxRunner] (44).
 */
abstract class ShellInteractionTestBase : ShellHarness() {
    protected fun installFakeWhatsAppBusiness(context: Context) {
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    /** O botão com este texto está desligado (a semântica do Compose marca `disabled`)? */
    protected fun ShellTestActivity.isDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    /** O chip do filtro (descrição "Todos", "Com você, 1"…) está escolhido? `null`: não há chip com esse nome na tela. */
    protected fun ShellTestActivity.filtroEscolhido(nome: String): Boolean? =
        roots(this).flatMap { it.walk().toList() }
            .filter { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(nome) } }
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Selected) }

    /** Espera o Room (outra thread) gravar: devolve o primeiro valor que satisfaz [ok], ou o último lido. */
    protected fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) { Thread.sleep(25); settle(); value = runBlocking { read() } }
        return value
    }

    protected fun seedTwoSpecialistsCatalog() = runBlocking {
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
        db.dao().saveService(ServiceEntity("s2", "Coloração", 90, 15_000L))
        db.dao().saveService(ServiceEntity("s3", "Pedicure", 30, 5_000L))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p2", "s2"))
        db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 1, 9 * 60, 18 * 60))
    }

    protected fun ShellTestActivity.clickAddButton(index: Int) {
        val descriptions = listOf("Adicionar serviço", "Adicionar profissional")
        val addButtons = descriptions.mapNotNull { expected ->
            roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == expected }
            }
        }
        assertEquals("esperava os dois botões + Adicionar (Serviços e Equipe)", 2, addButtons.size)
        val ok = addButtons[index].config[SemanticsActions.OnClick].action!!.invoke()
        check(ok) { "o botão '${descriptions[index]}' recusou o toque" }
        settle()
    }

    protected fun ShellTestActivity.sheetRootWithText(marker: String): SemanticsNode =
        roots(this).lastOrNull { root ->
            root.walk().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == marker }
            }
        } ?: error("nenhuma folha contendo '$marker'; textos: ${texts(this)}")

    protected fun SemanticsNode.checkboxState(label: String): ToggleableState {
        val node = walk().firstOrNull { candidate ->
            candidate.config.contains(SemanticsProperties.ToggleableState) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhuma caixa de seleção '$label' na folha")
        return node.config[SemanticsProperties.ToggleableState]
    }

    protected fun ShellTestActivity.findTextField(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")

    protected fun ShellTestActivity.setText(label: String, value: String) {
        val node = findTextField(label)
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    protected fun ShellTestActivity.editableText(label: String): String =
        findTextField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    protected fun ShellTestActivity.isSelected(label: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        }

    protected fun ShellTestActivity.selectedBarTab(): String? = roots(this).flatMap { it.walk().toList() }
        .filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
        .flatMap { node -> node.walk().toList() }
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        .firstOrNull { it in barLabels }
}
