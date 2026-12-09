package app.walkie.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.walkie.link.LinkState
import app.walkie.link.NearbyEndpoint
import app.walkie.link.Peer
import app.walkie.link.PeerPhase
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

    @Test fun confirmCodeDialogShowsDigitsAndConfirms() {
        var confirmed: String? = null
        val state = LinkState(peers = listOf(Peer("e1", "Ben", PeerPhase.CONFIRM_CODE, outgoing = true, authDigits = "4821")))
        rule.setContent {
            ConnectScreen("Ana", "0a1b2c3d", state, actions = ConnectActions(confirm = { confirmed = it }), showDiagnostics = false)
        }
        rule.onNodeWithTag("auth_code").assertIsDisplayed()
        rule.onNodeWithText("4821").assertIsDisplayed()
        rule.onNodeWithTag("code_match").performClick()
        assertEquals("e1", confirmed)
    }

    @Test fun discoveredEndpointCanBeConnected() {
        var connected: String? = null
        val state = LinkState(discovering = true, nearby = listOf(NearbyEndpoint("e9", "deadbeef", "Stage")))
        rule.setContent {
            ConnectScreen("Ana", "0a1b2c3d", state, actions = ConnectActions(connect = { connected = it }), showDiagnostics = false)
        }
        rule.onNodeWithTag("connect_deadbeef").performClick()
        assertEquals("e9", connected)
    }

    @Test fun unresponsivePeerIsNotShownAsReachable() {
        val state = LinkState(peers = listOf(Peer("e1", "Ben", PeerPhase.READY, outgoing = true, deviceId = "f".repeat(32), responsive = false)))
        rule.setContent { ConnectScreen("Ana", "0a1b2c3d", state, showDiagnostics = false) }
        rule.onNodeWithText("○ Not responding").assertIsDisplayed()
    }
}
