package com.m57.hermescontrol.plugin

import com.m57.hermescontrol.data.ws.CommandBlocklist
import com.m57.hermescontrol.ui.chat.SlashCommandDispatcher

/** Slash commands a plugin may not claim: the ones the app handles itself and the ones it blocks. */
val SLASH_COMMANDS_RESERVED: Set<String> = SlashCommandDispatcher.CLIENT_COMMANDS + CommandBlocklist.UNSUPPORTED
