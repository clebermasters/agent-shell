package com.agentshell.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class BrowserCompanion { CHAT, TERMINAL }

/** Keep the original chat and layout keys so existing browser pairs still restore. */
@Serializable
data class DeploymentPreferences(
    val hostId: String,
    val chat: ChatTarget? = null,
    val layout: ChatSplitPreferences = ChatSplitPreferences(),
    val companion: BrowserCompanion = BrowserCompanion.CHAT,
) {
    fun withChat(target: ChatTarget, companion: BrowserCompanion = BrowserCompanion.CHAT): DeploymentPreferences {
        require(target.hostId == hostId && target.sessionName.isNotBlank() && target.windowIndex >= 0)
        require(companion == BrowserCompanion.CHAT || !target.isAcp)
        return copy(chat = target, companion = companion, layout = layout.copy(enabled = true))
    }

    internal fun normalized(): DeploymentPreferences {
        val selected = chat?.takeIf { it.hostId == hostId && it.sessionName.isNotBlank() && it.windowIndex >= 0 }
        return copy(
            chat = selected,
            companion = if (selected?.isAcp == true) BrowserCompanion.CHAT else companion,
            layout = layout.normalized().copy(enabled = selected != null && layout.enabled),
        )
    }
}
