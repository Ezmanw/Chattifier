package com.ethan.localagent.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ethan.localagent.app
import com.ethan.localagent.data.ModelEntry
import com.ethan.localagent.data.Settings
import com.ethan.localagent.data.ThemeMode
import com.ethan.localagent.ui.theme.LocalAgentTheme
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File

/** Opens the real app with one model installed and walks through its screens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h960dp-xhdpi")
class AppSmokeTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun settle(shot: String) {
        repeat(6) { rule.mainClock.advanceTimeBy(300); Thread.sleep(30) }
        val dir = System.getenv("SHOTS") ?: return
        val v = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        File(dir, "app-$shot.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Before fun storage() { ShadowEnvironment.addExternalDir("storage"); ShadowEnvironment.setExternalStorageState("mounted") }

    @Test fun `every main screen opens`() {
        runBlocking { rule.activity.app.models.add(ModelEntry("m", "Gemma 4 E2B", fileName = "m", path = "/m", sizeBytes = 3_000_000_000, vision = true)) }
        rule.mainClock.autoAdvance = false
        rule.setContent { LocalAgentTheme(ThemeMode.DARK, dynamic = false) { AppRoot(Settings(phoneControl = true), null) {} } }
        settle("chat")
        rule.onNodeWithText("Plan my day").performClick()
        settle("chat-typed")
        rule.onNodeWithContentDescription("Send").assertIsDisplayed()
        rule.onNodeWithText("Code").performClick()
        settle("code")
        rule.onNodeWithText("Phone control needs one more switch").assertIsDisplayed()
        rule.onNodeWithContentDescription("Code settings").performClick()
        settle("code-settings")
        rule.onNodeWithText("Let it use your phone").assertExists()
        rule.onNodeWithContentDescription("Back").performClick()
        settle("back")
        rule.onNodeWithText("Models").performClick()
        settle("models")
    }
}
