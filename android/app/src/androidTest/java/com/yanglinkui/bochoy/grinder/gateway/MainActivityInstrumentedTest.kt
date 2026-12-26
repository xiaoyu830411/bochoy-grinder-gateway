package com.yanglinkui.bochoy.grinder.gateway

import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityInstrumentedTest {
    @Test
    fun minimalUiCanRevealCopyAndRotateTheCredentialWithoutShowingItInitially() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val tokenView = activity.findViewById<TextView>(R.id.token_text)
                val app = activity.application as GatewayApplication
                val original = app.credentials.currentToken()
                assertTrue(original != tokenView.text.toString())
                assertEquals("unbound", activity.findViewById<TextView>(R.id.binding_text).text.toString())

                activity.findViewById<TextView>(R.id.show_token_button).performClick()
                assertTrue(original == tokenView.text.toString())
                assertTrue(activity.findViewById<TextView>(R.id.copy_token_button).performClick())
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            var clipboardMatches = false
            var hasClip = false
            repeat(50) {
                scenario.onActivity { activity ->
                    val original = (activity.application as GatewayApplication).credentials.currentToken()
                    val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    hasClip = clipboard.hasPrimaryClip()
                    clipboardMatches = hasClip && original == clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                }
                if (clipboardMatches) return@repeat
                SystemClock.sleep(50)
            }
            assertTrue("hasClip=$hasClip contentMatches=$clipboardMatches", clipboardMatches)
            scenario.onActivity { activity ->
                val app = activity.application as GatewayApplication
                val original = app.credentials.currentToken()

                activity.findViewById<TextView>(R.id.rotate_token_button).performClick()
                val rotated = app.credentials.currentToken()
                assertTrue(original != rotated)
                assertFalse(app.credentials.matches(original))
                assertTrue(app.credentials.matches(rotated))
                assertTrue(rotated == activity.findViewById<TextView>(R.id.token_text).text.toString())
            }
        }
    }
}
