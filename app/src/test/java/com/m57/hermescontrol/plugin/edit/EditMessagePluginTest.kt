package com.m57.hermescontrol.plugin.edit

import com.m57.hermescontrol.plugin.PluginChatMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plugin decides *usefulness*, the host decides *possibility*. A just-sent message has no row id
 * yet, so requiring one here hid the action exactly when people reach for it.
 */
class EditMessagePluginTest {
    private val appliesTo = EditMessagePlugin.chatActions.single().appliesTo

    private fun message(
        rowId: Long? = null,
        displayKind: String? = null,
        hasAttachments: Boolean = false,
        isLiveTranscript: Boolean = true,
        canEdit: Boolean = true,
    ) = PluginChatMessage(
        rowId = rowId,
        text = "hi",
        displayKind = displayKind,
        hasAttachments = hasAttachments,
        isLiveTranscript = isLiveTranscript,
        canEdit = canEdit,
    )

    @Test
    fun `an unreconciled message the host can resolve is offered`() {
        assertTrue(appliesTo(message(rowId = null, canEdit = true)))
    }

    @Test
    fun `a message the host cannot address is hidden`() {
        assertFalse(appliesTo(message(rowId = 9L, canEdit = false)))
    }

    @Test
    fun `a display-only marker is not a user turn`() {
        assertFalse(appliesTo(message(rowId = 9L, displayKind = "model_switch")))
    }

    @Test
    fun `attachments keep the text frozen`() {
        assertFalse(appliesTo(message(rowId = 9L, hasAttachments = true)))
    }

    @Test
    fun `the historical timeline is not editable`() {
        assertFalse(appliesTo(message(rowId = 9L, isLiveTranscript = false)))
    }
}
