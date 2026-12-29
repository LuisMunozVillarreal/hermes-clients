package com.lm3labs.hermesbridge.conversations.alerts

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Notification
import android.widget.TextView
import com.lm3labs.hermesbridge.R
import com.lm3labs.hermesbridge.conversations.PromptShadow
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowAlertDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlertSurfacesTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test fun statusRequiresLiveConsentForThisWorkspaceAndPermission() {
        val app = shadowOf(context)
        val listener = org.robolectric.Robolectric.buildService(AlertService::class.java).create()
        val service = listener.get()
        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val config = Json.parseToJsonElement("""{"enabled":true,"identity":"one"}""").jsonObject
        val settings = AlertService::class.java.getDeclaredField("settings").apply { isAccessible = true }
        settings.set(service, config)
        ClientsAlerts.service = service
        val changes = mutableListOf<Boolean>()
        val observe: () -> Unit = { changes.add(ClientsAlerts.enabled("one")) }
        ClientsAlerts.observers.add(observe)
        try {
            assertTrue(ClientsAlerts.enabled("one"))
            assertFalse(ClientsAlerts.enabled("two"))
            ClientsAlerts.readers.register("phone", "one") { "active" }
            try {
                service.show("active", null, true)
                service.show("active", null, false, input = true)
                service.show("other", null, true)
                val manager = context.getSystemService(NotificationManager::class.java)!!
                assertNotNull(manager.activeNotifications.single().notification.actions.single().remoteInputs)
            } finally { ClientsAlerts.readers.remove("phone") }
            app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            assertFalse(ClientsAlerts.enabled("one"))
            app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(ClientsAlerts.enabled("one"))
            val stop = AlertNotices(context).status(service.stopToken, R.string.alerts_online).actions.single()
            AlertReceiver().onReceive(context, shadowOf(stop.actionIntent).savedIntent)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(ClientsAlerts.enabled("one"))
            assertEquals(listOf(false), changes)
        } finally {
            ClientsAlerts.observers.remove(observe)
            listener.destroy()
        }
    }

    @Test fun permissionCancellationCompletesThePendingRequestAsDisabled() {
        val app = shadowOf(context)
        app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val results = mutableListOf<Boolean>()
        ClientsAlerts.configure(context, """{"enabled":true,"url":"https://example.org",
            "token":"fixture","identity":"one","device":"phone"}""") { results.add(it) }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(results.isEmpty())
        val ticket = ClientsAlerts.epoch
        ClientsAlerts.consent(context, ticket, false)
        ClientsAlerts.consent(context, ticket, true)
        assertEquals(listOf(false), results)
        assertNull(app.nextStartedService)
    }

    @Test fun denialAndStaleConsentCannotStartBackgroundAlerts() {
        val app = shadowOf(context)
        app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val main = shadowOf(android.os.Looper.getMainLooper())
        ClientsAlerts.configure(context, """{"enabled":false}""")
        main.idle()
        assertNull(app.nextStartedActivity)
        assertNull(app.nextStartedService)
        ClientsAlerts.configure(context, """{"enabled":true,"url":"https://example.org",
            "token":"test-secret","identity":"private","device":"phone"}""")
        main.idle()
        val prompt = app.nextStartedActivity
        assertEquals(AlertDialogActivity::class.java.name, prompt.component?.className)
        assertNull(prompt.extras)
        val ticket = ClientsAlerts.epoch
        ClientsAlerts.configure(context, """{"enabled":false}""")
        main.idle()
        assertNotEquals(ticket, ClientsAlerts.epoch)
        ClientsAlerts.consent(context, ticket, true)
        main.idle()
        assertNull(app.nextStartedService)
        assertFalse(context.alertPrefs().contains("box"))
    }

    @Test fun opensExactConversationWithoutSharingContentOrCredentials() {
        val a = openWorkspace(context, "one")
        val b = openWorkspace(context, "two")
        assertNotEquals(a, b)
        assertTrue(a.isImmutable)
        val intent = shadowOf(a).savedIntent
        assertEquals("com.lm3labs.hermesbridge.conversations.WorkspaceActivity", intent.component?.className)
        assertEquals(setOf("clients_action"), intent.extras!!.keySet())
        assertEquals(Json.parseToJsonElement("""{"type":"open","session":"one"}"""),
            Json.parseToJsonElement(intent.getStringExtra("clients_action")!!))
    }

    @Config(shadows = [PromptShadow::class])
    @Test fun approvalReviewRequiresFreshAuthenticationBeforeShowingRequestText() {
        val listener = Robolectric.buildService(AlertService::class.java).create()
        val service = listener.get()
        ClientsAlerts.service = service
        try {
            shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
            val task = PendingTask("one", "a", true, "Private request")
            service.show("one", task, false)
            val notice = context.getSystemService(NotificationManager::class.java)!!.activeNotifications.single().notification
            val intent = shadowOf(notice.actions.single().actionIntent).savedIntent
            assertNull(intent.extras)
            assertFalse(context.packageManager.getActivityInfo(intent.component!!, 0).exported)
            val screen = Robolectric.buildActivity(Class.forName(intent.component!!.className).asSubclass(Activity::class.java), intent)
            shadowOf(screen.get().getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
            screen.setup()
            try {
                assertNull(ShadowAlertDialog.getLatestAlertDialog())
                val first = requireNotNull(PromptShadow.latest)
                first.succeed()
                val review = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
                assertEquals(task.text, shadowOf(review).message)
                assertTrue(review.getButton(android.app.AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured)
                screen.pause()
                assertFalse(review.isShowing)
                screen.stop().restart().start().resume()
                assertFalse(review.isShowing)
                val second = requireNotNull(PromptShadow.latest)
                assertNotSame(first, second)
                service.shutdown()
                second.succeed()
                assertTrue(screen.get().isFinishing)
                assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
            } finally { screen.pause().stop().destroy() }
        } finally { listener.destroy() }
    }

    @Test fun reviewAndInputUseDistinctNativeSoundsWithoutChangingReplyResults() {
        val notices = AlertNotices(context)
        val token = java.util.UUID.randomUUID()
        val manager = context.getSystemService(NotificationManager::class.java)!!
        fun sound(notification: Notification) = manager.getNotificationChannel(notification.channelId).sound.toString()
        val done = notices.notice("one", token, null, true)
        val approval = PendingTask("one", "a", true, "private")
        val prefix = "android.resource://${context.packageName}/raw/"
        assertEquals(prefix + "alert_review", sound(done))
        assertEquals(prefix + "alert_input", sound(notices.notice("one", token, approval, false)))
        assertEquals(prefix + "alert_input", sound(notices.notice("one", token, approval.copy(approval = false), false)))
        assertEquals(prefix + "alert_input", sound(notices.notice("one", token, null, false, input = true)))
        assertNotEquals(sound(done), sound(notices.result("one", true)))
        assertNotEquals(prefix + "alert_input", sound(notices.notice("one", token, null, false)))
    }

    @Test fun onlyReplyIsMutableAndRequiresUnlock() {
        val notices = AlertNotices(context)
        val token = java.util.UUID.randomUUID()
        val reply = notices.notice("one", token, null, true)
        assertEquals(Notification.VISIBILITY_SECRET, reply.visibility)
        assertTrue(reply.flags and Notification.FLAG_LOCAL_ONLY != 0)
        val action = reply.actions.single()
        assertNotNull(action.remoteInputs)
        assertTrue(action.isAuthenticationRequired)
        assertFalse(action.actionIntent.isImmutable)
        assertEquals(AlertReceiver::class.java.name, shadowOf(action.actionIntent).savedIntent.component?.className)
        val approval = notices.notice("one", token, PendingTask("one", "a", true, "sensitive"), false)
        assertNotEquals(approval.channelId, reply.channelId)
        assertTrue(approval.actions.single().actionIntent.isImmutable)
        assertFalse(approval.extras.toString().contains("sensitive"))
        assertNotEquals(notices.status(token, R.string.alerts_online).channelId, reply.channelId)
    }

    @Test fun widgetShowsOnlyCountsAndDoesNotEnableTheService() {
        val tasks = Tasks(Json.parseToJsonElement("""{"sessions":{"secret":{"running":true,
            "requests":[{"id":"a","kind":"approval","text":"sensitive"}]}}}""").jsonObject)
        val view = TaskWidget.views(context, tasks, R.string.alerts_online).apply(context, null)
        val text = view.findViewById<TextView>(R.id.alerts_summary).text.toString()
        assertTrue(text.contains("1 running"))
        assertTrue(text.contains("1 approval"))
        assertFalse(text.contains("1 approvals"))
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("sensitive"))
        assertNull(shadowOf(context).nextStartedService)
    }
}
