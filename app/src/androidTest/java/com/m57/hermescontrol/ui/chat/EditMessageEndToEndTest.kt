package com.m57.hermescontrol.ui.chat

import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.MediumTest
import com.m57.hermescontrol.data.ws.ConnectionStatus
import com.m57.hermescontrol.plugin.PluginRegistry
import com.m57.hermescontrol.plugin.PluginRewindImpact
import com.m57.hermescontrol.plugin.PluginRewindOutcome
import com.m57.hermescontrol.plugin.edit.EditMessagePlugin
import com.m57.hermescontrol.ui.chat.fullbleed.TranscriptUiState
import com.m57.hermescontrol.ui.common.HermesUpdateController
import com.m57.hermescontrol.ui.pet.PetState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end flow of the edit plugin through the real chat screen: the pencil is offered on a user
 * bubble, opens the editor sheet, and Save & rerun hands the rewritten text to the host.
 */
@RunWith(AndroidJUnit4::class)
@MediumTest
class EditMessageEndToEndTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Before
    fun setUp() {
        mockkStatic(ContextCompat::class)
        every {
            ContextCompat.checkSelfPermission(any(), any())
        } returns PackageManager.PERMISSION_GRANTED
        PluginRegistry.clear()
        PluginRegistry.register(EditMessagePlugin)
    }

    @After
    fun tearDown() {
        PluginRegistry.clear()
    }

    @Test
    fun userBubble_offersEdit_opensSheet_andSubmitsRewrite() {
        val user =
            ChatMessage(
                id = "rest-session-7",
                role = MessageRole.USER,
                content = "original question",
                serverRowId = 7,
            )
        val reply = ChatMessage(id = "rest-session-8", role = MessageRole.ASSISTANT, content = "answer")
        val uiState =
            ChatUiState(
                connectionStatus = ConnectionStatus.CONNECTED,
                currentSessionId = "session",
                messages = listOf(user, reply),
                isSessionReady = true,
            )
        val mockViewModel = mockk<ChatViewModel>(relaxed = true)
        every { mockViewModel.uiState } returns MutableStateFlow(uiState).asStateFlow()
        every { mockViewModel.streamingState } returns MutableStateFlow(StreamingState()).asStateFlow()
        every { mockViewModel.timelineState } returns MutableStateFlow(ChatTimelineState()).asStateFlow()
        every { mockViewModel.reloginState } returns MutableStateFlow(ReloginUiState()).asStateFlow()
        every { mockViewModel.transcriptState } returns
            MutableStateFlow(
                TranscriptUiState.resolve(uiState, ChatTimelineState(), StreamingState(), null, null),
            ).asStateFlow()
        every { mockViewModel.connectionOperationState } returns
            MutableStateFlow(ConnectionOperationUiState()).asStateFlow()
        every { mockViewModel.serverUpdate } returns
            HermesUpdateController(scope = CoroutineScope(Dispatchers.Main))
        every { mockViewModel.petState } returns MutableStateFlow(PetState.IDLE).asStateFlow()
        every { mockViewModel.petUnread } returns MutableStateFlow(false).asStateFlow()
        every { mockViewModel.canEditMessage(any()) } returns true
        every { mockViewModel.rewindImpact(any()) } returns
            PluginRewindImpact(removedMessages = 1, removedTurns = 0, toolCalls = 0)
        coEvery { mockViewModel.editMessage(any(), any()) } returns PluginRewindOutcome.Sent

        composeTestRule.setContent {
            ChatScreen(
                onOpenDrawer = {},
                sessionId = null,
                viewModel = mockViewModel,
            )
        }

        composeTestRule.onNodeWithContentDescription("Edit message").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithText("Save & rerun").assertIsDisplayed()
        // The chat composer is also a text field; the sheet's editor is the one prefilled with the message.
        composeTestRule
            .onNode(hasSetTextAction() and hasText("original question"), useUnmergedTree = false)
            .performTextReplacement("edited question")
        composeTestRule.onNodeWithText("Save & rerun").performClick()
        composeTestRule.waitForIdle()

        coVerify { mockViewModel.editMessage(user.id, "edited question") }
    }
}
