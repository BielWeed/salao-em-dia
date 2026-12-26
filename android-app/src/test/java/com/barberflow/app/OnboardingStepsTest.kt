package com.barberflow.app

import com.barberflow.app.activation.ActivationView
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.isAndroidSupportedForRobot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingStepsTest {
    private fun progress(
        services: Boolean = false,
        professionals: Boolean = false,
        hours: Boolean = false,
        clients: Boolean = false,
        links: Boolean = true,
    ) = OnboardingProgress(
        servicesReady = services,
        professionalsReady = professionals,
        hoursReady = hours,
        clientsReady = clients,
        linksReady = links,
    )

    private fun status(
        activated: Boolean = false,
        permission: Boolean = false,
        connected: Boolean = false,
        operationalConsent: Boolean = false,
        paused: Boolean = true,
        whatsappBusinessInstalled: Boolean = true,
        androidSupported: Boolean = true,
    ) = OnboardingRuntimeStatus(
        activation = ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = activated,
            problem = null,
        ),
        permission = permission,
        connected = connected,
        operationalConsent = operationalConsent,
        paused = paused,
        whatsappBusinessInstalled = whatsappBusinessInstalled,
        androidSupported = androidSupported,
    )

    @Test
    fun `nothing ready makes step 1 current`() {
        val steps = onboardingSteps(progress(), status())
        assertEquals(1, onboardingCurrentStep(steps))
        assertEquals(
            listOf(
                EstadoPasso.ATUAL,
                EstadoPasso.FUTURO,
                EstadoPasso.FUTURO,
                EstadoPasso.FUTURO,
                EstadoPasso.FUTURO,
            ),
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `services ready advances to team step`() {
        val steps = onboardingSteps(progress(services = true), status())
        assertEquals(2, onboardingCurrentStep(steps))
        assertEquals("Cadastre quem atende e os dias de trabalho.", steps[1].explanation)
        assertEquals(
            listOf(
                EstadoPasso.FEITO,
                EstadoPasso.ATUAL,
                EstadoPasso.FUTURO,
                EstadoPasso.FUTURO,
                EstadoPasso.FUTURO,
            ),
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `pro without hours asks for schedule`() {
        val steps = onboardingSteps(progress(services = true, professionals = true, hours = false), status())
        assertEquals(2, onboardingCurrentStep(steps))
        assertEquals(false, steps[1].done)
        assertEquals("Falta definir os dias e horários de trabalho.", steps[1].explanation)
    }

    @Test
    fun `all five ready leaves no current step`() {
        val steps = onboardingSteps(
            progress(services = true, professionals = true, hours = true, clients = true),
            status(activated = true, permission = true, connected = true, operationalConsent = true, paused = false),
        )
        assertNull(onboardingCurrentStep(steps))
        assertTrue(steps.all { it.done == true })
        assertEquals(
            List(5) { EstadoPasso.FEITO },
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `null status keeps steps 4 and 5 pending`() {
        val steps = onboardingSteps(
            progress(services = true, professionals = true, hours = true, clients = true),
            status = null,
        )
        assertNull(steps[3].done)
        assertNull(steps[4].done)
        assertEquals(4, onboardingCurrentStep(steps))
        assertEquals(
            listOf(
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.ATUAL,
                EstadoPasso.FUTURO,
            ),
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `step 5 needs permission consent link unpaused`() {
        val allCadastros = progress(services = true, professionals = true, hours = true, clients = true)
        val cases = listOf(
            status(activated = true, permission = false, connected = true, operationalConsent = true, paused = false),
            status(activated = true, permission = true, connected = false, operationalConsent = true, paused = false),
            status(activated = true, permission = true, connected = true, operationalConsent = false, paused = false),
            status(activated = true, permission = true, connected = true, operationalConsent = true, paused = true),
        )
        for (currentStatus in cases) {
            val steps = onboardingSteps(allCadastros, currentStatus)
            assertFalse("passo 5 só pode ficar pronto com todos os 4 requisitos", steps[4].done == true)
            assertEquals(5, onboardingCurrentStep(steps))
        }
    }

    @Test
    fun `loading keeps all five steps neutral`() {
        val steps = onboardingSteps(
            progress = null,
            status = status(activated = true, permission = true, connected = true, operationalConsent = true, paused = false),
        )
        assertEquals(
            List(5) { EstadoPasso.FUTURO },
            onboardingVisualStates(steps, loading = true),
        )
    }

    @Test
    fun `progress label uses singular only for one`() {
        assertEquals("0 de 5 prontos", onboardingProgressLabel(0, 5))
        assertEquals("1 de 5 pronto", onboardingProgressLabel(1, 5))
        assertEquals("2 de 5 prontos", onboardingProgressLabel(2, 5))
        assertEquals("5 de 5 prontos", onboardingProgressLabel(5, 5))
    }

    @Test
    fun `later done step stays done while step 1 runs`() {
        val steps = onboardingSteps(
            progress(),
            status(activated = true),
        )
        assertEquals(1, onboardingCurrentStep(steps))
        assertEquals(
            listOf(
                EstadoPasso.ATUAL,
                EstadoPasso.FUTURO,
                EstadoPasso.FUTURO,
                EstadoPasso.FEITO,
                EstadoPasso.FUTURO,
            ),
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `steps keep fixed order labels and targets`() {
        val steps = onboardingSteps(progress(), status())
        assertEquals(listOf(1, 2, 3, 4, 5), steps.map { it.number })
        assertEquals(
            listOf(
                "Serviços",
                "Equipe e horários",
                "Primeiro cliente",
                "Ativar o aparelho",
                "Ligar o robô no WhatsApp",
            ),
            steps.map { it.title },
        )
        assertEquals(
            listOf(
                "Cadastrar serviço",
                "Cadastrar equipe",
                "Cadastrar cliente",
                "Ativar",
                "Ligar o robô",
            ),
            steps.map { it.buttonLabel },
        )
        assertEquals(
            listOf(
                OnboardingStepDestination.SERVICOS,
                OnboardingStepDestination.EQUIPE,
                OnboardingStepDestination.CLIENTES,
                OnboardingStepDestination.ATIVACAO,
                OnboardingStepDestination.CONVERSAS,
            ),
            steps.map { it.destination },
        )
    }

    @Test
    fun `step 5 is never marked done without valid activation`() {
        val allCadastros = progress(services = true, professionals = true, hours = true, clients = true)
        val unactivatedWithRobotReady = status(
            activated = false,
            permission = true,
            connected = true,
            operationalConsent = true,
            paused = false,
            whatsappBusinessInstalled = true,
        )

        val steps = onboardingSteps(allCadastros, unactivatedWithRobotReady)
        assertEquals(false, steps[3].done)
        assertEquals(false, steps[4].done)
        assertEquals(4, onboardingCurrentStep(steps))
        assertEquals(
            listOf(
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.ATUAL,
                EstadoPasso.FUTURO,
            ),
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `step 5 is not done and asks to install WhatsApp Business when missing`() {
        val allCadastros = progress(services = true, professionals = true, hours = true, clients = true)
        val withoutBusiness = status(
            activated = true,
            permission = true,
            connected = true,
            operationalConsent = true,
            paused = false,
            whatsappBusinessInstalled = false,
        )

        val steps = onboardingSteps(allCadastros, withoutBusiness)
        assertEquals(true, steps[3].done)
        assertEquals(false, steps[4].done)
        assertEquals(5, onboardingCurrentStep(steps))
        assertEquals("Instale o WhatsApp Business para o robô responder.", steps[4].explanation)
        assertEquals(
            listOf(
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.FEITO,
                EstadoPasso.ATUAL,
            ),
            onboardingVisualStates(steps, loading = false),
        )
    }

    @Test
    fun `step 5 is never marked done disables action and shows unsupported android message below api 28`() {
        val allCadastros = progress(services = true, professionals = true, hours = true, clients = true)
        for (sdk in listOf(26, 27)) {
            val unsupported = status(
                activated = true,
                permission = true,
                connected = true,
                operationalConsent = true,
                paused = false,
                whatsappBusinessInstalled = true,
                androidSupported = isAndroidSupportedForRobot(sdk),
            )
            assertFalse(unsupported.robotReady)

            val steps = onboardingSteps(allCadastros, unsupported)
            assertEquals(true, steps[3].done)
            assertEquals(false, steps[4].done)
            assertFalse(steps[4].actionEnabled)
            assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, steps[4].explanation)
            assertEquals(5, onboardingCurrentStep(steps))
            assertEquals(
                listOf(
                    EstadoPasso.FEITO,
                    EstadoPasso.FEITO,
                    EstadoPasso.FEITO,
                    EstadoPasso.FEITO,
                    EstadoPasso.ATUAL,
                ),
                onboardingVisualStates(steps, loading = false),
            )
        }
    }

    @Test
    fun `missing professional service link keeps step 2 pending when active service exists`() {
        val readyStatus = status(
            activated = true,
            permission = true,
            connected = true,
            operationalConsent = true,
            paused = false,
        )
        val missingLink = progress(
            services = true,
            professionals = true,
            hours = true,
            clients = true,
            links = false,
        )
        val steps = onboardingSteps(missingLink, readyStatus)
        assertFalse(missingLink.allStepsReady(readyStatus))
        assertEquals(2, onboardingCurrentStep(steps))
        assertEquals(false, steps[1].done)
        assertEquals("Vincule um serviço ativo a quem atende e tem horário.", steps[1].explanation)
        assertEquals(EstadoPasso.ATUAL, onboardingVisualStates(steps, loading = false)[1])

        val noActiveServiceYet = progress(
            services = false,
            professionals = true,
            hours = true,
            clients = false,
            links = false,
        )
        val step1Steps = onboardingSteps(noActiveServiceYet, readyStatus)
        assertEquals(1, onboardingCurrentStep(step1Steps))
        assertEquals(false, step1Steps[0].done)
        assertEquals(true, step1Steps[1].done)
    }
}
