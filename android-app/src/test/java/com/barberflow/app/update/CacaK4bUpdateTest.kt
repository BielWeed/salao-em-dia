package com.barberflow.app.update

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Caca K4b (21/12/2026): ler o cache, decidir e apagar tem de ser UM passo so, na mesma trava de quem grava a oferta nova.
 *
 * Antes, `clearCachedOfferIfWithdrawn` lia a oferta guardada e gravava `null` fora de `scopeLock`, e `publishBackgroundUpdate` gravava a
 * oferta nova tambem fora dela: o vigia podia gravar a 7 ENTRE a leitura e a gravacao de `null`, e a 7 era apagada.
 *
 * Como a corrida e reproduzida sem esperar sorte: o `SharedPreferences` do contexto da retirada avisa, na PRIMEIRA leitura do carimbo do
 * cache (que e o passo entre ler e gravar), e o teste solta ali a "outra thread" do vigia e espera ate 800 ms por ela. Sem trava ela
 * termina dentro da leitura (a ordem ruim); com a trava ela fica bloqueada ate a retirada acabar (a ordem boa), e o teste a espera depois.
 */
class CacaK4bUpdateTest : CacaK4UpdateBase() {
    private class FirstStampReadHook(
        private val inner: SharedPreferences,
        private val onFirstStampRead: () -> Unit,
    ) : SharedPreferences by inner {
        private val fired = AtomicBoolean(false)

        override fun getInt(key: String?, defValue: Int): Int {
            if (key == SharedPrefsUpdateCheckStore.KEY_CACHED_ISSUED_AT_VERSION && fired.compareAndSet(false, true)) onFirstStampRead()
            return inner.getInt(key, defValue)
        }
    }

    private class HookedContext(base: Context, private val updatePrefs: SharedPreferences) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == SharedPrefsUpdateCheckStore.PREFS_NAME) updatePrefs else super.getSharedPreferences(name, mode)
    }

    @Test fun `caca K4b - the watchdog publishes a new version between the read and the erase of a withdrawn offer - the new offer is not erased`() {
        cachedOffer(6, issuedAt = 2_000L) // so no cache: a tela esta em Idle, como no vigia com o app fechado
        val v7 = update(7)
        var watchdog: Thread? = null
        val hooked = HookedContext(
            app,
            FirstStampReadHook(prefs) {
                watchdog = Thread { UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 4_000L) }.also { it.start(); it.join(800) }
            },
        )

        // Leitura de 2500: mais nova que o manifesto da 6 (2000), mais velha que o da 7 (4000).
        UpdateRuntime.publishBackgroundNoUpdate(hooked, readingIssuedAt = 2_500L)
        watchdog!!.join(5_000)

        assertEquals("a 7 que o vigia gravou no meio nao foi apagada", v7, store.readCachedUpdate())
        assertEquals(4_000L, store.readCachedOfferIssuedAt(7))
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
    }

    @Test fun `caca K4b control - without the watchdog in the middle the withdrawn offer is erased as before`() {
        cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_500L)
        assertNull(store.readCachedUpdate())
    }
}
