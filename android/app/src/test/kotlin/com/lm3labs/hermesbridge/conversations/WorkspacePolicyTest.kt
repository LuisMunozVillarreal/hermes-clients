package com.lm3labs.hermesbridge.conversations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePolicyTest {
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
        fun id(url: String) = WorkspacePolicy.session(url, "hermesbridge")
        assertEquals("s_1-2", id("hermesbridge://session/s_1-2"))
        for (url in listOf("hermesbridge-testing://session/a", "hermesbridge://session/..", "hermesbridge://session/a/b",
            "hermesbridge://session/%2F", "hermesbridge://session/a?token=x", "hermesbridge://session/a#voice",
            "hermesbridge://quickVoice", "hermesbridge://someone@session/a")) assertNull(url, id(url))
    }

}
