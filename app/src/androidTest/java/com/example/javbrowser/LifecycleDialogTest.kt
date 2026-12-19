package com.example.javbrowser

import android.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import androidx.test.platform.app.InstrumentationRegistry

class LifecycleDialogTest {
    private var previousDecision: String? = null
    private val reportingPrefs get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("diagnostic_reporting", android.content.Context.MODE_PRIVATE)

    @Before fun disableConsentPromptForUiFixture() {
        previousDecision = reportingPrefs.getString("decision", null)
        reportingPrefs.edit().putString("decision", "declined").commit()
    }
    @After fun restoreConsentDecision() {
        reportingPrefs.edit().putString("decision", previousDecision).commit()
    }
    @Test fun completionAndCleanupHappenOnce() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var disposed = 0
                var completed = 0
                val dialog = AlertDialog.Builder(activity).setMessage("fixture").create()
                val session = LifecycleDialog(activity, dialog, { disposed++ }, { completed++ })
                assertTrue(session.show())
                session.close()
                session.close()
                assertFalse(session.show())
                assertEquals(1, disposed)
                assertEquals(1, completed)
            }
        }
    }
    @Test fun leavingTheActivityClosesWithoutRunningStaleCallbacks() {
        var disposed = 0
        var completed = 0
        lateinit var session: LifecycleDialog
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                session = LifecycleDialog(activity, AlertDialog.Builder(activity).setMessage("fixture").create(),
                    { disposed++ }, { completed++ })
                assertTrue(session.show())
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(session.isClosed)
            assertEquals(1, disposed)
            assertEquals(0, completed)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { assertFalse(session.show()) }
        }
    }
    @Test fun finishingActivityRejectsDialogAndDisposesResources() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var disposed = 0
                activity.finish()
                val session = LifecycleDialog(activity, AlertDialog.Builder(activity).create(), { disposed++ })
                assertFalse(session.show())
                assertEquals(1, disposed)
            }
        }
    }
}
