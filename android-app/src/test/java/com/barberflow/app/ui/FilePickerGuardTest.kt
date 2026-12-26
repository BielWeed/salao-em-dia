package com.barberflow.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePickerGuardTest {
    @Test
    fun `double launch before release invokes action only once and release unlocks retry`() {
        val guard = FilePickerGuard()
        var calls = 0

        val first = guard.launch { calls++ }
        val second = guard.launch { calls++ }

        assertTrue(first)
        assertFalse(second)
        assertTrue(guard.isInFlight)
        assertEquals(1, calls)

        guard.release()
        guard.release()
        assertFalse(guard.isInFlight)

        val third = guard.launch { calls++ }
        assertTrue(third)
        assertEquals(2, calls)
    }

    @Test
    fun `exception during launch releases guard, invokes onFailure and allows retry`() {
        val guard = FilePickerGuard()
        val boom = IllegalStateException("seletor indisponível")
        var reported: Exception? = null
        var calls = 0

        val first = guard.launch(onFailure = { reported = it }) {
            calls++
            throw boom
        }

        assertFalse(first)
        assertFalse(guard.isInFlight)
        assertSame(boom, reported)
        assertEquals(1, calls)

        val retry = guard.launch { calls++ }
        assertTrue(retry)
        assertTrue(guard.isInFlight)
        assertEquals(2, calls)
    }

    @Test
    fun `synchronous release inside action does not leave guard stuck`() {
        val guard = FilePickerGuard()
        var calls = 0

        val first = guard.launch {
            calls++
            guard.release()
        }

        assertTrue(first)
        assertFalse(guard.isInFlight)
        assertEquals(1, calls)

        val second = guard.launch { calls++ }
        assertTrue(second)
        assertEquals(2, calls)
    }

    @Test
    fun `non-exception throwable releases guard and is rethrown`() {
        val guard = FilePickerGuard()
        val fatal = AssertionError("erro inesperado")
        var thrown: Throwable? = null

        try {
            guard.launch { throw fatal }
        } catch (error: Throwable) {
            thrown = error
        }

        assertSame(fatal, thrown)
        assertFalse(guard.isInFlight)
    }
}
