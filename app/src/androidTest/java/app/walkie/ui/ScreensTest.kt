package app.walkie.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.walkie.group.RadarEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreensTest {
    @get:Rule val rule = createComposeRule()

    @Test fun nicknameRequiresValidInput() {
        var saved: String? = null
        rule.setContent { NicknameScreen(initial = "", onSave = { saved = it }) }
        rule.onNodeWithTag("nickname_save").assertIsNotEnabled()
        rule.onNodeWithTag("nickname_field").performTextInput("Ana")
        rule.onNodeWithTag("nickname_save").assertIsEnabled().performClick()
        assertEquals("Ana", saved)
    }

    @Test fun radarOffersJoinForOpenAndQrForInviteOnly() {
        var joined: RadarEntry? = null
        var scanned = false
        val open = RadarEntry("e1", "aaaaaaaaaaaa", "Crew", open = true, epoch = 1, coordinatorShort = "11111111")
        val closed = RadarEntry("e2", "bbbbbbbbbbbb", "Stage", open = false, epoch = 1, coordinatorShort = "22222222")
        rule.setContent { RadarScreen(listOf(open, closed), scanning = true, onJoin = { joined = it }, onScan = { scanned = true }, onBack = {}) }
        rule.onNodeWithText("Join").performClick()
        rule.onNodeWithText("Scan QR").performClick()
        assertEquals(open, joined)
        assertEquals(true, scanned)
    }
}
