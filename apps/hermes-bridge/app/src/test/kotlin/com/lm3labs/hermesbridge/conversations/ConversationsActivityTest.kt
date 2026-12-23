package com.lm3labs.hermesbridge.conversations

import android.os.Bundle
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lm3labs.hermesbridge.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationsActivityTest {
    @Test fun `read-only transcript has no composer and a fresh chat keeps its draft across rotation`() {
        val screen = Robolectric.buildActivity(ConversationsActivity::class.java)
        val sent = mutableListOf<Pair<String, String>>()
        val actions = ChatActions(
            sessions = { listOf(ChatSession("archive", "Notes", writable = false)) },
            messages = { id -> listOf(ChatMessage("assistant", "$id: ${sent.size}")) },
            send = { id, text -> sent += id to text },
            create = { ChatSession("fresh", "New chat") },
        )
        val factory = viewModelFactory { initializer { ConversationsViewModel { _, _ -> actions } } }
        ViewModelProvider(screen.get().viewModelStore, factory)[ConversationsViewModel::class.java]
        screen.setup()
        fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()
        fun draft() = screen.get().findViewById<EditText>(R.id.chat_draft)
        fun send() = screen.get().findViewById<Button>(R.id.chat_send)
        try {
            val activity = screen.get()
            activity.findViewById<EditText>(R.id.chat_url).setText("https://example.com")
            activity.findViewById<EditText>(R.id.chat_key).setText("test-only")
            activity.findViewById<Button>(R.id.chat_connect).performClick()
            idle()
            val sessions = activity.findViewById<ListView>(R.id.chat_sessions)
            val row = sessions.adapter.getView(0, null, sessions) as TextView
            assertTrue(row.text.contains("Read-only"))
            sessions.performItemClick(row, 0, 0)
            idle()
            assertTrue(activity.findViewById<TextView>(R.id.chat_read_only).isShown)
            assertFalse(draft().isEnabled)
            assertFalse(send().isShown)
            activity.onBackPressedDispatcher.onBackPressed()
            idle()
            activity.findViewById<Button>(R.id.chat_new).performClick()
            idle()
            assertTrue(draft().isShown && draft().isEnabled)
            draft().setText("Hello")
            screen.configurationChange()
            idle()
            assertEquals("Hello", draft().text.toString())
            send().performClick()
            idle()
            assertEquals(listOf("fresh" to "Hello"), sent)
            assertEquals("", draft().text.toString())
            val messages = screen.get().findViewById<ListView>(R.id.chat_messages)
            val message = messages.adapter.getView(0, null, messages)
            assertEquals("fresh: 1", message.findViewById<TextView>(R.id.chat_body).text.toString())
        } finally {
            screen.pause().stop().destroy()
        }
    }

    @Test fun `key stays masked across rotation but not in restored instance state`() {
        val screen = Robolectric.buildActivity(ConversationsActivity::class.java).setup()
        fun key() = screen.get().findViewById<EditText>(R.id.chat_key)
        key().setText("temporary-test-only")
        screen.configurationChange()
        assertTrue(key().transformationMethod is PasswordTransformationMethod)
        assertFalse(key().isSaveEnabled)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, key().importantForAutofill)
        assertEquals("temporary-test-only", key().text.toString())
        val state = Bundle()
        screen.saveInstanceState(state).pause().stop().destroy()
        val restored = Robolectric.buildActivity(ConversationsActivity::class.java)
            .create(state).start().restoreInstanceState(state).resume().visible()
        try {
            assertEquals("", restored.get().findViewById<EditText>(R.id.chat_key).text.toString())
        } finally {
            restored.pause().stop().destroy()
        }
    }

    @Test fun `cleartext setup stays on the form with a safe error`() {
        val screen = Robolectric.buildActivity(ConversationsActivity::class.java).setup()
        try {
            val activity = screen.get()
            activity.findViewById<EditText>(R.id.chat_url).setText("http://example.com")
            activity.findViewById<EditText>(R.id.chat_key).setText("temporary-test-only")
            activity.findViewById<Button>(R.id.chat_connect).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val status = activity.findViewById<TextView>(R.id.chat_status)
            assertTrue(status.isShown && status.text.contains("HTTPS"))
            assertFalse(status.text.contains("temporary-test-only"))
            assertTrue(activity.findViewById<Button>(R.id.chat_connect).isEnabled)
        } finally {
            screen.pause().stop().destroy()
        }
    }
}
