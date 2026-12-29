package com.barberflow.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppDatabaseResetForTest05108Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppDatabase.resetForTest()
        context.deleteDatabase("barber-flow.db")
    }

    @After
    fun tearDown() {
        AppDatabase.resetForTest()
        context.deleteDatabase("barber-flow.db")
    }

    @Test(timeout = 30_000)
    fun `resetForTest closes open singleton, clears appContextFor, is idempotent, and allows clean reopen`() = runBlocking<Unit> {
        val first = AppDatabase.open(context)
        first.dao().saveClient(ClientEntity("c-reset-1", "Teste Reset", ""))
        assertTrue("instância aberta deve reportar isOpen=true após operação SQL", first.isOpen)
        assertSame(context.applicationContext, AppDatabase.appContextFor(first))

        AppDatabase.resetForTest()
        assertFalse("resetForTest deve fechar a instância aberta", first.isOpen)
        assertNull("resetForTest deve limpar appContextFor da instância antiga", AppDatabase.appContextFor(first))

        // Idempotente quando chamado sem instância ativa.
        AppDatabase.resetForTest()

        val second = AppDatabase.open(context)
        assertNotSame("reabertura após resetForTest deve criar nova instância", first, second)
        assertSame(context.applicationContext, AppDatabase.appContextFor(second))
        assertNull("instância antiga continua sem appContext após reabertura", AppDatabase.appContextFor(first))
        assertEquals("Teste Reset", second.dao().client("c-reset-1")?.name)
        assertTrue("nova instância deve abrir limpa", second.isOpen)

        // Idempotente mesmo quando a instância já foi fechada antes do reset.
        second.close()
        assertFalse(second.isOpen)
        AppDatabase.resetForTest()
        assertNull(AppDatabase.appContextFor(second))

        val third = AppDatabase.open(context)
        assertNotSame(second, third)
        assertEquals("Teste Reset", third.dao().client("c-reset-1")?.name)
    }
}
