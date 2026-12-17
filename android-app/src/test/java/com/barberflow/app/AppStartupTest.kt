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

    @Test fun `listener toggle filters and deduplicates short and long component forms on both sides`() {
        val shortSelf = "com.barberflow.app/.messaging.WhatsAppNotificationService"
        val longSelf = "com.barberflow.app/com.barberflow.app.messaging.WhatsAppNotificationService"

        // Forma curta gravada pelo Android + forma longa vinda de ComponentName.flattenToString().
        val (withoutFromShort, withFromShort) = AppStartup.listenerToggleValues(
            "com.other.app/.ItsListener:$shortSelf",
            longSelf,
        )
        assertEquals("com.other.app/.ItsListener", withoutFromShort)
        assertEquals("com.other.app/.ItsListener:$longSelf", withFromShort)

        // Forma longa gravada + forma curta informada.
        val (withoutFromLong, withFromLong) = AppStartup.listenerToggleValues(
            "com.other.app/.ItsListener:$longSelf",
            shortSelf,
        )
        assertEquals("com.other.app/.ItsListener", withoutFromLong)
        assertEquals("com.other.app/.ItsListener:$shortSelf", withFromLong)

        // Deduplica entradas equivalentes (curta + longa) tanto do próprio quanto de terceiros.
        val (withoutDupes, withDupes) = AppStartup.listenerToggleValues(
            "com.other.app/.ItsListener:com.other.app/com.other.app.ItsListener:$shortSelf:$longSelf:com.barberflow.app/.messaging.WhatsAppNotificationServiceOther",
            longSelf,
        )
        assertEquals(
            "com.other.app/.ItsListener:com.barberflow.app/.messaging.WhatsAppNotificationServiceOther",
            withoutDupes,
        )
        assertEquals(
            "com.other.app/.ItsListener:com.barberflow.app/.messaging.WhatsAppNotificationServiceOther:$longSelf",
            withDupes,
        )
    }
}
