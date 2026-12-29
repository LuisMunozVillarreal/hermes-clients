package com.lm3labs.hermesbridge.conversations

import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.webkit.WebView
import androidx.core.view.descendants
import android.view.ViewGroup
import com.lm3labs.hermesbridge.BuildConfig
import com.lm3labs.hermesbridge.MainActivity
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.data.AndroidKeystoreTokenProtector
import com.lm3labs.hermesbridge.data.SecretKeyBackend
import com.lm3labs.hermesbridge.data.TokenProtector
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [PromptShadow::class])
class WorkspaceActivityTest {
    @Test fun `unlock shows a native credential form and never embeds a browser`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            assertFalse(content.descendants.any { it is android.widget.EditText })
            requireNotNull(PromptShadow.latest).succeed()
            assertFalse("The chat surface must not embed a WebView", content.descendants.any { it is WebView })
            val fields = content.descendants.filterIsInstance<android.widget.EditText>().toList()
            assertEquals(2, fields.size)
            val labels = activity.controls().map { it.text.toString() }.toList()
            assertTrue(labels.containsAll(listOf(activity.getString(R.string.app_name), "Connections", "Hermes server", "Not connected", "Connect")))
            assertFalse(labels.contains("Conversations"))
            assertEquals(listOf("Server address", "Access token"), fields.map { it.hint.toString() })
            activity.checkArchiveLinks()
            assertFalse(fields.last().isSaveEnabled)
            assertTrue(fields.last().transformationMethod is android.text.method.PasswordTransformationMethod)
        } finally { screen.pause().stop().destroy() }
    }

    private fun WorkspaceActivity.checkArchiveLinks() {
        for ((label, destination) in listOf(
            "Receiver" to com.lm3labs.hermesbridge.ui.ReceiverActivity::class.java,
            "VPN" to com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java,
        )) {
            tap(label)
            val launched = requireNotNull(shadowOf(this).nextStartedActivity)
            assertEquals(destination.name, launched.component?.className)
            assertNull(launched.extras)
        }
    }

    private fun launch(secure: Boolean): Intent {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val input = requireNotNull(pm.getLaunchIntentForPackage(app.packageName))
            .putExtra(PRIVATE_ACTION, """{"type":"quickVoice"}""")
            .putExtra("session", "untrusted").putExtra("history", true)
            .putExtra(Intent.EXTRA_TEXT, "untrusted")
        input.clipData = android.content.ClipData.newPlainText(null, "untrusted")
        val info = pm.getActivityInfo(input.component!!, 0)
        assertEquals(app.getString(R.string.app_name), info.loadLabel(pm).toString())
        assertEquals(0, info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS)
        assertEquals(WorkspaceLauncher::class.java.name, info.name)
        val launcher = Robolectric.buildActivity(WorkspaceLauncher::class.java, input)
        val activity = launcher.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(secure)
        launcher.create()
        try {
            assertTrue(activity.isFinishing)
            val target = requireNotNull(shadowOf(activity).nextStartedActivity)
            val shortcuts = requireNotNull(activity.getSystemService(android.content.pm.ShortcutManager::class.java))
            assertEquals(setOf("new", "quickVoice", "activity"), shortcuts.dynamicShortcuts.map { it.id }.toSet())
            assertNull(target.extras)
            assertNull(target.clipData)
            assertNull(target.data)
            assertFalse(pm.getActivityInfo(target.component!!, 0).exported)
            return target
        } finally { launcher.destroy() }
    }

    @Test fun `cold launcher opens private full conversations without relaying input`() {
        assertEquals(WorkspaceActivity::class.java.name, launch(secure = true).component?.className)
    }

    @Test fun `cold launcher keeps sync available without a device lock`() {
        assertEquals(MainActivity::class.java.name, launch(secure = false).component?.className)
    }

    private fun WorkspaceActivity.controls() = findViewById<ViewGroup>(android.R.id.content)
        .descendants.filterIsInstance<android.widget.TextView>()
    private fun WorkspaceActivity.tap(label: String) = controls().first { it.text.toString() == label }.performClick()

    @Test fun `archive opens before chat sign in and returning relocks the same native form`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val field = activity.controls().filterIsInstance<android.widget.EditText>().first()
            activity.tap("Calls & SMS")
            val archive = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MainActivity::class.java.name, archive.component?.className)
            assertEquals(0, archive.flags and (Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            assertFalse(activity.isFinishing)
            screen.pause().stop()
            activity.tap("Calls & SMS")
            assertNull(shadowOf(activity).nextStartedActivity)
            screen.restart().start().resume()
            assertFalse(activity.active)
            requireNotNull(PromptShadow.latest).succeed()
            assertTrue(activity.active)
            assertSame(field, activity.controls().filterIsInstance<android.widget.EditText>().first())
        } finally { screen.pause().stop().destroy() }
    }

    private val keys = object : SecretKeyBackend {
        private val key = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        override fun get(alias: String) = key
        override fun generate(alias: String) = error("unexpected")
    }

    private fun protector() = AndroidKeystoreTokenProtector("fixture", keys)

    private class Fixture : NativeApi {
        override val origin = "https://example.org"
        var closed = false
        val writes = mutableListOf<String>()
        override suspend fun get(path: String, params: Map<String, String>) = org.json.JSONObject(when (path) {
            "/hello" -> """{"version":1,"identity":"tester","seq":1}"""
            "/sessions" -> """{"sessions":[{"id":"first","title":"Earlier conversation","writable":true,"closed":false,"updated":123}],"matches":[]}"""
            "/history" -> """{"messages":[{"id":"one","role":"assistant","text":"Welcome back","content":"Welcome back"}]}"""
            "/activity" -> """{"sessions":{},"commands":[]}"""
            else -> error(path)
        })
        override suspend fun post(path: String, body: org.json.JSONObject): org.json.JSONObject {
            writes.add(path)
            return org.json.JSONObject(if (path == "/send") """{"session":"first","status":"accepted"}""" else "{}")
        }
        override suspend fun upload(name: String, mime: String, data: ByteArray, voice: Boolean) = error("unexpected")
        override suspend fun download(id: String) = error("unexpected")
        override suspend fun events(after: Long, device: String, receive: suspend (org.json.JSONObject) -> Unit) = kotlinx.coroutines.awaitCancellation()
        override fun close() { closed = true }
    }

    private fun WorkspaceActivity.connectFixture(): Fixture {
        val fixture = Fixture()
        clientFactory = { url, key ->
            assertEquals(fixture.origin, url)
            assertEquals("disposable", key)
            fixture
        }
        val inputs = controls().filterIsInstance<android.widget.EditText>().toList()
        inputs.first().setText(fixture.origin)
        inputs.last().setText(" disposable ")
        tap("Connect")
        awaitUi { controls().any { it.text.toString() == "Conversations" } }
        assertEquals("", inputs.last().text.toString())
        return fixture
    }

    @Test fun `cold start reconnects only after unlock without displaying the saved token`() {
        val first = Robolectric.buildActivity(WorkspaceActivity::class.java)
        shadowOf(first.get().getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        first.get().loginProtector = protector()
        first.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            first.get().connectFixture()
            val saved = first.get().getSharedPreferences("hermes_server", 0).all
            assertFalse(saved.values.any { it.toString().contains("disposable") })
            val login = org.json.JSONObject(protector().decrypt(saved["encrypted_login"] as String))
            assertEquals("https://example.org", login.getString("origin"))
            assertEquals("disposable", login.getString("token"))
        } finally { first.pause().stop().destroy() }

        val next = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = next.get()
        activity.loginProtector = protector()
        var attempts = 0
        activity.clientFactory = { origin, token ->
            attempts++
            assertEquals("https://example.org", origin)
            assertEquals("disposable", token)
            Fixture()
        }
        next.setup()
        try {
            assertEquals(0, attempts)
            requireNotNull(PromptShadow.latest).succeed()
            awaitUi { activity.controls().any { it.text.toString() == "Conversations" } }
            assertEquals(1, attempts)
            activity.tap("Connections")
            activity.tap("Edit")
            assertEquals("", activity.controls().filterIsInstance<android.widget.EditText>().last().text.toString())
        } finally { next.pause().stop().destroy() }
    }

    private fun restoreFailure(
        failure: Exception,
        message: String,
        keep: Boolean,
        reader: TokenProtector = protector(),
        address: String = "https://example.org",
        expectRequest: Boolean = true,
    ) {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        val prefs = activity.getSharedPreferences("hermes_server", 0)
        val saved = WorkspaceCredentials(prefs, protector())
        kotlinx.coroutines.runBlocking { assertTrue(saved.save("https://example.org", "disposable")) }
        prefs.edit().putString("address", address).apply()
        activity.loginProtector = reader
        var attempted = false
        activity.clientFactory = { _, _ ->
            attempted = true
            object : NativeApi by Fixture() {
                override suspend fun get(path: String, params: Map<String, String>): org.json.JSONObject = throw failure
            }
        }
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            awaitUi { activity.controls().any { it.text.contains(message) } }
            assertEquals(expectRequest, attempted)
            assertEquals(keep, saved.hasCredential)
            assertEquals(address, saved.address)
            assertTrue(activity.controls().none { it.text.contains("disposable") })
            activity.tap("Forget")
            assertTrue(prefs.all.isEmpty())
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `restore drops rejected token but keeps credentials on network failure`() {
        restoreFailure(NativeFailure("Rejected", status = 401), "Rejected", keep = false)
        restoreFailure(java.io.IOException(), "Could not connect", keep = true)
    }

    @Test fun `restore never offers the saved token to a replacement certificate`() {
        restoreFailure(CertificateChanged(), "certificate changed", keep = false)
        restoreFailure(TrustOffer("https://example.org:443", "00"), "certificate changed", keep = false)
    }

    @Test fun `edited address cannot redirect a saved token`() {
        restoreFailure(java.io.IOException(), "Could not read", keep = true,
            address = "https://other.example.org", expectRequest = false)
    }

    @Test fun `temporary keystore failure preserves encrypted login and never displays exception text`() {
        val broken = object : TokenProtector by protector() {
            override fun decrypt(envelope: String): String = error("disposable")
        }
        restoreFailure(java.io.IOException(), "Could not read", keep = true, reader = broken, expectRequest = false)
    }

    @Test fun `keystore write failure still opens Conversations without saving plaintext`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        activity.loginProtector = object : TokenProtector by protector() {
            override fun encrypt(token: String): String = error("disposable")
        }
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val fixture = activity.connectFixture()
            assertFalse(fixture.closed)
            assertEquals(mapOf("address" to fixture.origin), activity.getSharedPreferences("hermes_server", 0).all)
            assertEquals(activity.getString(R.string.connections_not_saved), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `native home opens history and new chats with back to list and separate archive`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val fixture = activity.connectFixture()
            val list = activity.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<android.widget.ListView>().single()
            val row = list.adapter.getView(1, null, list) as ViewGroup
            val label = row.descendants.filterIsInstance<android.widget.TextView>().first { it.text.toString() == "Earlier conversation" }
            assertTrue((label.parent as ViewGroup).performClick())
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(activity.controls().any { it.text.contains("Welcome back") })
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse(shadowOf(activity).isTaskMovedToBack)
            val home = activity.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<android.widget.ListView>().single()
            val header = home.adapter.getView(0, null, home) as ViewGroup
            val newChat = header.descendants.filterIsInstance<android.widget.TextView>().first { it.text.toString() == "New conversation" }
            assertTrue(newChat.performClick())
            awaitUi { activity.controls().any { it is android.widget.EditText && it.hint == "Message" } }
            activity.onBackPressedDispatcher.onBackPressed()
            activity.tap("Calls & SMS")
            assertEquals(MainActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(shadowOf(activity).isTaskMovedToBack)
            assertFalse(fixture.writes.contains("/send"))
            assertFalse(activity.findViewById<ViewGroup>(android.R.id.content).descendants.any { it is WebView })
            screen.pause().stop().destroy()
            assertTrue(fixture.closed)
        } finally { if (!activity.isDestroyed) screen.pause().stop().destroy() }
    }

    @Test fun `Connections manages one Hermes session without changing archive access`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        activity.loginProtector = protector()
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val fixture = activity.connectFixture()
            fun fields() = activity.controls().filterIsInstance<android.widget.EditText>().toList()
            assertTrue(activity.controls().any { it.text.toString() == "Conversations" })
            assertTrue(activity.controls().any { it.text.toString() == "Connections" })
            activity.tap("Connections")
            activity.checkArchiveLinks()
            assertTrue(activity.controls().any { it.text.toString() == "Connected" })
            assertTrue(activity.controls().any { it.text.toString() == fixture.origin })
            activity.tap("Edit")
            assertEquals(listOf(fixture.origin, ""), fields().map { it.text.toString() })
            fields().first().setText("https://other.example.org")
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse(fixture.closed)
            assertTrue(activity.getSharedPreferences("hermes_server", 0).contains("encrypted_login"))
            activity.tap("Disconnect")
            assertTrue(fixture.closed)
            assertEquals(listOf(fixture.origin, ""), fields().map { it.text.toString() })
            val preferences = activity.getSharedPreferences("hermes_server", 0)
            assertEquals(listOf(fixture.origin), preferences.all.values.toList())
            activity.tap("Forget")
            assertTrue(preferences.all.isEmpty())
            assertEquals(listOf("", ""), fields().map { it.text.toString() })
            activity.trust.accept(TrustOffer("https://example.org:443", "00"))
            activity.connectFixture()
            activity.tap("Connections")
            activity.tap("Revoke trust")
            assertTrue(activity.trust.saved.isEmpty())
            assertEquals(mapOf("address" to fixture.origin), preferences.all)
            activity.checkArchiveLinks()
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `editing the address drops a typed token and failed replacement preserves the old connection`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        activity.loginProtector = protector()
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val fixture = activity.connectFixture()
            val preferences = activity.getSharedPreferences("hermes_server", 0)
            val saved = preferences.all
            assertTrue(saved.containsKey("encrypted_login"))
            activity.tap("Connections")
            activity.tap("Edit")
            val (address, token) = activity.controls().filterIsInstance<android.widget.EditText>().toList()
            token.setText("old-token")
            address.setText("https://example.com/?secret=invalid")
            assertEquals("", token.text.toString())
            activity.clientFactory = { url, key -> NativeClient(url, key) }
            token.setText("replacement")
            activity.tap("Connect")
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("", token.text.toString())
            assertFalse(fixture.closed)
            assertEquals(saved, preferences.all)
            activity.tap("Cancel")
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.controls().any { it.text.toString() == "Conversations" })
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `changed certificate during foreground events blocks the workspace until reviewed`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        activity.loginProtector = protector()
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val fixture = Fixture()
            activity.trust.accept(TrustOffer("https://example.org:443", "00"))
            activity.clientFactory = { _, _ -> object : NativeApi by fixture {
                override suspend fun events(after: Long, device: String, receive: suspend (org.json.JSONObject) -> Unit) {
                    throw CertificateChanged()
                }
            } }
            val fields = activity.controls().filterIsInstance<android.widget.EditText>().toList()
            fields.first().setText(fixture.origin)
            fields.last().setText("disposable")
            activity.tap("Connect")
            awaitUi { activity.controls().any { it.text.contains("certificate changed") } }
            assertTrue(fixture.closed)
            assertEquals(mapOf("address" to fixture.origin), activity.getSharedPreferences("hermes_server", 0).all)
            assertEquals(1, activity.trust.saved.size)
            activity.tap("Forget")
            assertTrue(activity.trust.saved.isEmpty())
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `unknown server needs explicit trust before hello and can be revoked`() {
        val cert = okhttp3.tls.HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val keys = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(cert).build()
        val server = okhttp3.mockwebserver.MockWebServer()
        server.useHttps(keys.sslSocketFactory(), false)
        val origin = server.url("/").toString().trimEnd('/')
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            fun submit() {
                val fields = activity.controls().filterIsInstance<android.widget.EditText>().toList()
                fields.first().setText(origin)
                fields.last().setText("disposable")
                activity.tap("Connect")
            }
            fun prompt(): android.app.AlertDialog {
                awaitUi { org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true }
                return org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            }
            submit()
            val dialog = prompt()
            val message = dialog.findViewById<android.widget.TextView>(android.R.id.message).text.toString()
            val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(cert.certificate.encoded)
                .joinToString(":") { "%02X".format(it) }
            assertTrue(message.contains(origin) && message.contains(fingerprint) && message.contains("independent"))
            assertFalse(message.contains("disposable"))
            assertEquals("Trust and connect", dialog.getButton(-1).text.toString())
            assertEquals(0, server.requestCount)
            dialog.cancel()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            submit()
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(401))
            prompt().getButton(-1).performClick()
            awaitUi { activity.controls().any { it.text.toString() == "Check your access token." } }
            assertEquals("Bearer disposable", server.takeRequest().getHeader("Authorization"))
            assertTrue(activity.getSharedPreferences("hermes_server", 0).all.isEmpty())
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(401))
            submit()
            awaitUi { server.requestCount == 2 && activity.controls().any { it.text.toString() == "Check your access token." } }
            assertTrue(activity.controls().any { it.text.toString() == "Forget" })
            activity.tap("Revoke trust")
            submit()
            prompt().cancel()
            assertEquals(2, server.requestCount)
        } finally {
            screen.pause().stop().destroy()
            server.shutdown()
        }
    }

    @org.junit.After fun finishOutboxCancellation() {
        // A cancelled startup drain releases its process-wide mutex on Main after disk IO.
        // Let it finish before Robolectric discards the main queue between tests.
        awaitUi { !NativeComposerBox.isDraining }
    }

    private fun awaitUi(predicate: () -> Boolean) {
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(5)
        } while (System.nanoTime() < until)
        fail("Native workspace did not reach expected state")
    }

    @Test fun `new conversation sends once and opens the accepted thread`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            requireNotNull(PromptShadow.latest).succeed()
            val fixture = activity.connectFixture()
            screen.newIntent(activity.workspaceAction("new"))
            fun message() = activity.controls().filterIsInstance<android.widget.EditText>()
                .firstOrNull { it.hint == "Message" && it.isEnabled }
            awaitUi { message() != null }
            requireNotNull(message()).setText("First message")
            awaitUi { activity.controls().any { it.text.toString() == "Send" && it.isEnabled } }
            assertTrue(activity.tap("Send"))
            awaitUi { activity.controls().any { it.text.contains("Welcome back") } }
            assertEquals(1, fixture.writes.count { it == "/send" })
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `quick voice waits for unlock and explicit microphone permission`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            val prompt = requireNotNull(PromptShadow.latest)
            assertEquals(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL, prompt.prompt.allowedAuthenticators)
            prompt.callback.onAuthenticationFailed()
            assertFalse(activity.active)
            prompt.succeed()
            val fixture = activity.connectFixture()
            installWorkspaceShortcuts(activity)
            val shortcuts = requireNotNull(activity.getSystemService(android.content.pm.ShortcutManager::class.java))
            val shortcut = requireNotNull(shortcuts.dynamicShortcuts.single { it.id == "quickVoice" }.intent)
            assertEquals(activity.componentName, shortcut.component)
            assertTrue(shortcut.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
            screen.pause().stop()
            screen.newIntent(shortcut)
            screen.restart().start().resume()
            assertFalse(activity.active)
            assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
            requireNotNull(PromptShadow.latest).succeed()
            awaitUi { org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog() != null }
            val dialog = requireNotNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
            assertEquals(activity.getString(R.string.workspace_voice_rationale), shadowOf(dialog).message.toString())
            dialog.cancel()
            assertFalse(fixture.writes.contains("/send"))
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `stopped and cancelled prompts cannot open the workspace`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            val old = requireNotNull(PromptShadow.latest)
            screen.pause().stop()
            assertTrue(old.signal.isCanceled)
            screen.restart().start().resume()
            val current = requireNotNull(PromptShadow.latest)
            assertNotSame(old, current)
            old.succeed()
            assertFalse(activity.active)
            current.callback.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "Cancelled")
            assertTrue(activity.isFinishing)
            assertFalse(activity.findViewById<ViewGroup>(android.R.id.content).descendants.any { it is WebView })
        } finally { screen.pause().stop().destroy() }
    }

    @Config(sdk = [29])
    @Test fun `Android 10 allows device credential inside the system prompt`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        screen.setup()
        try {
            val challenge = requireNotNull(PromptShadow.latest)
            val options = org.robolectric.util.ReflectionHelpers.getField<android.os.Bundle>(challenge.prompt, "mBundle")
            assertTrue(options.getBoolean("allow_device_credential"))
            // Q runs the combined credential prompt in a separate system activity.
            screen.pause().stop()
            assertFalse(challenge.signal.isCanceled)
            challenge.succeed()
            assertFalse(activity.active)
            screen.restart().start().resume()
            assertTrue(activity.active)
            screen.pause().stop().restart().start().resume()
            val next = requireNotNull(PromptShadow.latest)
            assertNotSame(challenge, next)
            screen.pause().stop()
            next.succeed()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(1))
            screen.restart().start().resume()
            assertFalse(activity.active)
            assertNotSame(next, PromptShadow.latest)
        } finally { screen.pause().stop().destroy() }
    }

    @Config(sdk = [28])
    @Test fun `Android 9 still requires confirmation of the device credential`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        val keyguard = shadowOf(activity.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceSecure(true)
        keyguard.setIsKeyguardSecure(true)
        screen.setup()
        try {
            val challenge = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertFalse(activity.active)
            screen.pause().stop()
            shadowOf(activity).receiveResult(challenge.intent, android.app.Activity.RESULT_OK, Intent())
            screen.restart().start().resume()
            assertTrue(activity.active)
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `workspace identifies Hermes server access separately from the local device lock`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val info = app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
        assertTrue(android.Manifest.permission.USE_BIOMETRIC in info.requestedPermissions.orEmpty())
        assertEquals("Unlock Hermes Clients", app.getString(R.string.workspace_unlock))
        assertTrue(app.getString(R.string.workspace_voice_rationale).contains("Hermes server"))
        assertTrue(app.getString(R.string.alerts_permissions).contains("Hermes server"))
    }

    @Test fun `no sign in form loads before device authentication`() {
        val screen = Robolectric.buildActivity(WorkspaceActivity::class.java)
        val activity = screen.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(false)
        screen.setup()
        try {
            assertFalse(activity.controls().any { it is android.widget.EditText })
            assertFalse(activity.packageManager.getActivityInfo(activity.componentName, 0).exported)
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun `public entry strips private actions from shares and accepts only granted content`() {
        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra("clients_action", "{\"type\":\"quickVoice\"}")
            .putExtra(Intent.EXTRA_TEXT, "Please review")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///data/private"))
        val activity = Robolectric.buildActivity(WorkspaceIntake::class.java, share).create().get()
        val routed = shadowOf(activity).nextStartedActivity
        assertEquals(WorkspaceActivity::class.java.name, routed.component?.className)
        assertEquals("Please review", routed.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(routed.getStringExtra("clients_action"))
        assertNull(routed.clipData)
        assertNull(routed.data)
        assertFalse(activity.hasDocumentGrant(Uri.parse("content://sms/1"), Intent.FLAG_GRANT_READ_URI_PERMISSION))
        assertFalse(activity.hasDocumentGrant(Uri.parse("content://0@call_log/calls"), Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    @Test fun `links open a session not an injected host action`() {
        val input = Intent(Intent.ACTION_VIEW, Uri.parse("${BuildConfig.WORKSPACE_SCHEME}://session/chat_1"))
            .putExtra("clients_action", "{\"type\":\"quickVoice\"}")
        val activity = Robolectric.buildActivity(WorkspaceIntake::class.java, input).create().get()
        val routed = shadowOf(activity).nextStartedActivity
        assertNull(routed.getStringExtra("clients_action"))
        assertEquals("chat_1", routed.getStringExtra("session"))
    }
}
