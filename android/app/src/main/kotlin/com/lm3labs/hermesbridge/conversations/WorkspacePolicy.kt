package com.lm3labs.hermesbridge.conversations

import java.net.URI

internal object WorkspacePolicy {
    private const val PLUGIN_PATH = "/api/plugins/hermes-clients"
    const val API_PATH = "$PLUGIN_PATH/v1"
    const val UI_PATH = "$PLUGIN_PATH/ui/workspace.html"

    fun external(url: String): Boolean {
        if (url.length !in 1..8192) return false
        val link = runCatching { URI(url) }.getOrNull() ?: return false
        val host = link.host ?: return false
        return link.scheme in setOf("https", "http") && link.rawUserInfo == null &&
            !host.trimEnd('.').equals("appassets.androidplatform.net", ignoreCase = true) &&
            (link.port == -1 || link.port in 1..65535)
    }

    fun session(url: String, scheme: String): String? {
        val prefix = "$scheme://session/"
        if (!url.startsWith(prefix)) return null
        return url.removePrefix(prefix).takeIf { it.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.:-]{0,255}")) }
    }
}
