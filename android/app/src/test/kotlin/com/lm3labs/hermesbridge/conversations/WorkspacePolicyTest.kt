package com.lm3labs.hermesbridge.conversations

import com.lm3labs.hermesbridge.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePolicyTest {
    @Test fun `workspace links use the Hermes Clients plugin and this flavor`() {
        assertEquals("/api/plugins/hermes-clients/ui/workspace.html", WorkspacePolicy.UI_PATH)
        val scheme = when (BuildConfig.FLAVOR) {
            "emulator" -> "hermesclients-emulator"
            "sandbox" -> "hermesclients-testing"
            else -> "hermesclients"
        }
        assertEquals(scheme, BuildConfig.WORKSPACE_SCHEME)
        assertEquals("chat", WorkspacePolicy.session("$scheme://session/chat", BuildConfig.WORKSPACE_SCHEME))
    }

    @Test fun `external destinations are ordinary web links only`() {
        assertTrue(WorkspacePolicy.external("https://example.com/a?q=one#page"))
        assertTrue(WorkspacePolicy.external("http://example.com"))
        for (url in listOf("https://user@example.com", "https://appassets.androidplatform.net/workspace.html",
            "https://example.com\\@evil.example", "https://", "intent://phone", "javascript:alert(1)",
            "https://example.com:99999", "data:,hi", "file:///etc", "content://contacts/1")) {
            assertFalse(url, WorkspacePolicy.external(url))
        }
    }

    @Test fun `links may only name a session in this flavor and never start recording or inject credentials`() {
        fun id(url: String) = WorkspacePolicy.session(url, "hermesclients")
        assertEquals("s_1-2", id("hermesclients://session/s_1-2"))
        for (url in listOf("hermesclients-testing://session/a", "hermesclients://session/..", "hermesclients://session/a/b",
            "hermesclients://session/%2F", "hermesclients://session/a?token=x", "hermesclients://session/a#voice",
            "hermesclients://quickVoice", "hermesclients://someone@session/a")) assertNull(url, id(url))
    }

}
