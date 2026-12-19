package com.barberflow.app.screens

import com.barberflow.app.data.ClientEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientesMergeTest {

    @Test
    fun `mergeEditedClient keeps robot name and nameConfirmed when barber leaves name unchanged`() {
        val robotRenamed = ClientEntity(
            id = "wa-1",
            name = "Carlos Silva",
            phone = "",
            source = "whatsapp",
            nameConfirmed = true,
        )

        val exactUnchanged = mergeEditedClient(
            existing = robotRenamed,
            initialName = "Contato Zap",
            submittedName = "Contato Zap",
            submittedPhone = "  (34) 99123-4567  ",
            targetId = "wa-1",
        )
        assertEquals("wa-1", exactUnchanged.id)
        assertEquals("Carlos Silva", exactUnchanged.name)
        assertEquals("(34) 99123-4567", exactUnchanged.phone)
        assertEquals("whatsapp", exactUnchanged.source)
        assertTrue(exactUnchanged.nameConfirmed)

        val paddedUnchanged = mergeEditedClient(
            existing = robotRenamed,
            initialName = "Contato Zap",
            submittedName = "  Contato Zap  ",
            submittedPhone = "(34) 99888-7777",
            targetId = "wa-1",
        )
        assertEquals("Carlos Silva", paddedUnchanged.name)
        assertEquals("(34) 99888-7777", paddedUnchanged.phone)
        assertTrue(paddedUnchanged.nameConfirmed)

        val stillProvisional = ClientEntity(
            id = "wa-2",
            name = "Contato Zap",
            phone = "",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val phoneOnlyProvisional = mergeEditedClient(
            existing = stillProvisional,
            initialName = "Contato Zap",
            submittedName = "Contato Zap",
            submittedPhone = "(34) 99123-4567",
            targetId = "wa-2",
        )
        assertEquals("Contato Zap", phoneOnlyProvisional.name)
        assertEquals("(34) 99123-4567", phoneOnlyProvisional.phone)
        assertEquals("whatsapp", phoneOnlyProvisional.source)
        assertFalse(phoneOnlyProvisional.nameConfirmed)
    }

    @Test
    fun `mergeEditedClient lets barber name win when barber edits name`() {
        val robotRenamed = ClientEntity(
            id = "wa-1",
            name = "Carlos Silva",
            phone = "",
            source = "whatsapp",
            nameConfirmed = true,
        )

        val barberRenamed = mergeEditedClient(
            existing = robotRenamed,
            initialName = "Contato Zap",
            submittedName = "  Carlos Eduardo  ",
            submittedPhone = "(34) 99123-4567",
            targetId = "wa-1",
        )
        assertEquals("wa-1", barberRenamed.id)
        assertEquals("Carlos Eduardo", barberRenamed.name)
        assertEquals("(34) 99123-4567", barberRenamed.phone)
        assertEquals("whatsapp", barberRenamed.source)
        assertTrue(barberRenamed.nameConfirmed)

        val provisional = ClientEntity(
            id = "wa-2",
            name = "Contato Zap",
            phone = "",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val confirmedByBarber = mergeEditedClient(
            existing = provisional,
            initialName = "Contato Zap",
            submittedName = "João Pedro",
            submittedPhone = "(34) 99222-3333",
            targetId = "wa-2",
        )
        assertEquals("João Pedro", confirmedByBarber.name)
        assertEquals("(34) 99222-3333", confirmedByBarber.phone)
        assertEquals("whatsapp", confirmedByBarber.source)
        assertTrue(confirmedByBarber.nameConfirmed)
    }

    @Test
    fun `mergeEditedClient creates confirmed manual client when existing is null`() {
        val created = mergeEditedClient(
            existing = null,
            initialName = "",
            submittedName = "  Maria  ",
            submittedPhone = "  (34) 99123-4567  ",
            targetId = "new-1",
        )
        assertEquals("new-1", created.id)
        assertEquals("Maria", created.name)
        assertEquals("(34) 99123-4567", created.phone)
        assertNull(created.source)
        assertTrue(created.nameConfirmed)
    }
}
