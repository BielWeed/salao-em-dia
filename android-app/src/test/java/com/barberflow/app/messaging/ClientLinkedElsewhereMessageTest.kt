package com.barberflow.app.messaging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O aviso de "esse cliente já tem outra conversa" diz por onde se resolve. O menu "Separar do cliente" era do painel Conversas
 * (apagado na T15): hoje o caminho é Corrigir › Separar de …, e o texto não pode prometer um caminho que não existe nem negar
 * que um cliente tenha duas conversas (a folha mostra "2 conversas neste cliente").
 */
class ClientLinkedElsewhereMessageTest {
    @Test
    fun `message points to Corrigir and Separar de and not to the menu that no longer exists`() {
        assertTrue(CLIENT_LINKED_ELSEWHERE_MESSAGE.contains("Corrigir"))
        assertTrue(CLIENT_LINKED_ELSEWHERE_MESSAGE.contains("Separar de"))
        assertFalse("o menu do painel apagado", CLIENT_LINKED_ELSEWHERE_MESSAGE.contains("Separar do cliente"))
    }

    @Test
    fun `message does not claim that a client can only have one conversation`() {
        assertFalse(CLIENT_LINKED_ELSEWHERE_MESSAGE.contains("só pode ter uma conversa"))
        assertTrue(CLIENT_LINKED_ELSEWHERE_MESSAGE.contains("outra conversa"))
    }
}
