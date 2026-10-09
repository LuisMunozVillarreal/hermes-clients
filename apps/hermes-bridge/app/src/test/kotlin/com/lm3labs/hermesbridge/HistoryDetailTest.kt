package com.lm3labs.hermesbridge

import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.archive.*
import com.lm3labs.hermesbridge.data.TokenProtector
import com.lm3labs.hermesbridge.ui.HistoryPanel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class HistoryDetailTest {
    private fun descendants(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    private fun waitFor(check: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < end) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(check())
    }
    @Test fun `filters retain no-delta successes and detail separates acknowledged and skipped records`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val store = AttemptStore(context, object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        store.start("delta", "manual", "https://example.com")
        store.acknowledge("delta", "archive", listOf(ArchiveRecord.sms("phone:sms:1", 1, "12345", "Alice", "acknowledged-body", 3, false, -1)), "2026-01-01T00:00:00Z")
        store.skipped("delta", SkippedRecord("phone:sms:2", "sms", SkipReason.INVALID_TIMESTAMP))
        store.event("delta", "SKIPPED", 1)
        store.finish("delta", "partial")
        store.start("empty", "scheduled", "https://example.org")
        store.finish("empty", "up_to_date", setOf("sms"))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            activity.setContentView(host)
            val retries = mutableListOf<String>()
            HistoryPanel(activity, host, store) { retries += it }
            fun views() = descendants(host)
            fun text() = views().filterIsInstance<TextView>().joinToString("\n") { it.text }
            fun click(label: String) { views().filterIsInstance<Button>().first { it.text.toString() == label }.performClick() }
            waitFor { text().contains("up_to_date") }
            click("All categories")
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.listView.performItemClick(dialog.listView.getChildAt(2), 2, 2)
            waitFor { views().filterIsInstance<Button>().any { it.text.toString() == "sms" } }
            // Wait for the actual filtered rows, not merely the button label.
            repeat(30) { Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertTrue(text(), text().contains("up_to_date"))
            val search = views().filterIsInstance<EditText>().single()
            search.setText("alice")
            waitFor { !text().contains("up_to_date") && text().contains("partial") }
            views().filterIsInstance<Button>().single { it.text.contains("partial") }.performClick()
            waitFor { text().contains("acknowledged-body") }
            assertTrue(text(), text().contains("Acknowledged: 2026-01-01T00:00:00Z"))
            assertTrue(text(), text().contains("Skipped: phone:sms:2"))
            assertTrue(text(), text().contains("INVALID_TIMESTAMP"))
            assertTrue(text(), text().contains("Activity log"))
            assertEquals(1, store.details("delta").size)
            click("Retry remaining")
            assertEquals(listOf("delta"), retries)
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
