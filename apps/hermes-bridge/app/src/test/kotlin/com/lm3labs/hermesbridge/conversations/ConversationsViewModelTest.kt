package com.lm3labs.hermesbridge.conversations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val archive = ChatSession("1", "Old notes", writable = false)
    private val chat = ChatSession("2", "Planning")
    private val created = ChatSession("3", "Today")
    private val sent = mutableListOf<Pair<String, String>>()
    private var creates = 0
    private var failSend = false
    private var failRead = false
    private var pendingRead: CompletableDeferred<Unit>? = null
    private val model = ConversationsViewModel { _, _ ->
        ChatActions(
            sessions = { listOf(archive, chat) },
            messages = { id ->
                pendingRead?.let { withContext(NonCancellable) { it.await() } }
                check(!failRead)
                listOf(ChatMessage("assistant", "$id: ${sent.size}"))
            },
            send = { id, text ->
                check(!failSend)
                sent += id to text
            },
            create = { creates++; created },
        )
    }
    private val state get() = model.state.value
    private fun drain() = dispatcher.scheduler.runCurrent()

    @Before fun connect() {
        Dispatchers.setMain(dispatcher)
        model.baseUrl = "https://example.com"
        model.key = "test-only"
        model.connect()
        drain()
    }

    @After fun reset() = Dispatchers.resetMain()

    @Test fun `a URL with an API path is rejected before passing the key to a client`() {
        val setup = ConversationsViewModel { _, _ -> error("must not call client") }
        setup.baseUrl = "https://example.com/api/sessions"
        setup.key = "test-only"
        setup.connect()
        drain()
        assertEquals(ChatError.ADDRESS, setup.state.value.error)
    }

    @Test fun `sending waits for a successful transcript read`() {
        failRead = true
        model.open(chat)
        drain()
        model.edit("check first")
        model.send()
        drain()
        assertTrue(sent.isEmpty())
        assertEquals("check first", state.draft)
        failRead = false
        model.refresh()
        drain()
        assertTrue(state.canSend)
    }

    @Test fun `filter matches titles and read-only sessions open but reject sends`() {
        model.filter("nOtEs")
        assertEquals(listOf(archive), state.visibleSessions)
        model.open(archive)
        drain()
        assertEquals("1: 0", state.messages.single().text)
        assertTrue(!state.canCompose)
        model.edit("not writable")
        model.send()
        drain()
        assertTrue(sent.isEmpty())
        assertEquals("", state.draft)
    }

    @Test fun `new conversation opens once and drafts stay with each session`() {
        model.open(chat)
        drain()
        model.edit("first")
        model.backToList()
        model.create()
        model.create()
        drain()
        assertEquals(1, creates)
        assertEquals(created, state.selected)
        assertEquals("", state.draft)
        model.edit("second")
        model.backToList()
        model.open(chat)
        drain()
        assertEquals("first", state.draft)
    }

    @Test fun `a delayed old transcript cannot overwrite the new selection`() {
        val gate = CompletableDeferred<Unit>()
        pendingRead = gate
        model.open(archive)
        drain()
        model.backToList()
        pendingRead = null
        model.open(chat)
        drain()
        gate.complete(Unit)
        drain()
        assertEquals(chat, state.selected)
        assertEquals("2: 0", state.messages.single().text)
    }

    @Test fun `rapid submit sends only once and reloads the transcript`() {
        model.open(chat)
        drain()
        model.edit("hello")
        model.send()
        model.send()
        model.refresh()
        drain()
        assertEquals(listOf("2" to "hello"), sent)
        assertEquals("2: 1", state.messages.single().text)
        assertEquals("", state.draft)
    }

    @Test fun `unconfirmed send retains draft but retry after confirmed send retries only the read`() {
        model.open(chat)
        drain()
        model.edit("try again")
        failSend = true
        model.send()
        drain()
        assertEquals("try again", state.draft)
        assertNotNull(state.error)
        failSend = false
        failRead = true
        model.send()
        drain()
        assertEquals("", state.draft)
        assertNotNull(state.error)
        failRead = false
        model.refresh()
        drain()
        assertNull(state.error)
        assertEquals(listOf("2" to "try again"), sent)
        assertEquals("2: 1", state.messages.single().text)
    }
}
