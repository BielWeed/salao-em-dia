package com.barberflow.app

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MainActivityTest {
    @Test fun `operational activity starts without external credentials`() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { activity ->
            assertFalse(activity.get().isFinishing)
        }
    }
    @Config(sdk = [34])
    @Test fun activityStartsWithInjectedSharedDatabase() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            assertSame(AppDatabase.open(activity), activity.database)
        } finally { controller.destroy() }
    }

    @Test fun `openRoboGuiaIntent targets MainActivity with EXTRA_OPEN_ROBO_GUIA and standard flags`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val intent = MainActivity.openRoboGuiaIntent(app)
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra(MainActivity.EXTRA_OPEN_ROBO_GUIA, false))
        assertTrue(MainActivity.wantsOpenRoboGuia(intent))
        assertFalse(MainActivity.wantsOpenActivation(intent))
        assertFalse(MainActivity.wantsOpenUpdates(intent))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertFalse(MainActivity.wantsOpenRoboGuia(null))
        assertFalse(MainActivity.wantsOpenRoboGuia(Intent()))
    }
}
