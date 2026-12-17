package com.barberflow.app

import org.junit.Assert.*
import org.junit.Test

/** Listener recovery decisions. Side effects (requestRebind/secure settings) stay thin. */
class AppStartupTest {
    @Test fun `listener toggle preserves other components and forces two distinct writes`() {
        val current = "com.other.app/.ItsListener:com.barberflow.app/.messaging.WhatsAppNotificationService:com.third/.L"
        val (without, withSelf) = AppStartup.listenerToggleValues(current, "com.barberflow.app/.messaging.WhatsAppNotificationService")
        assertEquals("com.other.app/.ItsListener:com.third/.L", without)
        assertEquals("com.other.app/.ItsListener:com.third/.L:com.barberflow.app/.messaging.WhatsAppNotificationService", withSelf)
        assertNotEquals(without, withSelf)
    }
    @Test fun `listener toggle adds missing component and deduplicates entries`() {
        val (without, withSelf) = AppStartup.listenerToggleValues(
            "com.barberflow.app/.messaging.WhatsAppNotificationService:com.barberflow.app/.messaging.WhatsAppNotificationService",
            "com.barberflow.app/.messaging.WhatsAppNotificationService")
        assertEquals("", without)
        assertEquals("com.barberflow.app/.messaging.WhatsAppNotificationService", withSelf)
    }
    @Test fun `listener is only toggled when the owner already granted notification access`() {
        val self = "com.barberflow.app/com.barberflow.app.messaging.WhatsAppNotificationService"
        assertTrue(AppStartup.shouldToggleListener("com.other/.L:$self", self))
        assertFalse("acesso revogado não pode ser religado ao abrir o app", AppStartup.shouldToggleListener("com.other/.L", self))
        assertFalse(AppStartup.shouldToggleListener("", self))
        assertFalse(AppStartup.shouldToggleListener("$self.Other", self))
        assertTrue("forma curta pacote/.Classe", AppStartup.shouldToggleListener("com.barberflow.app/.messaging.WhatsAppNotificationService", self))
    }
}
