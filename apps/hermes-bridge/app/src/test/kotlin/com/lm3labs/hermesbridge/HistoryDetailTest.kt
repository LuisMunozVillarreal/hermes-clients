package com.lm3labs.hermesbridge

import android.view.View
import kotlinx.serialization.json.*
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
    @Test fun `large mixed history preserves every acknowledged field across pages and filters`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val store = AttemptStore(context, object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        val records = (0 until 205).map { i ->
            if (i % 2 == 0) ArchiveRecord.call("phone:call:$i", 1000L + i, "number-$i", "Caller-$i", "incoming", i.toLong())
            else ArchiveRecord.sms("phone:sms:$i", 1000L + i, "number-$i", "Sender-$i", "private-body-$i", 3, false, -1)
        }
        store.start("mixed", "manual", "https://mixed.example.com")
        store.acknowledge("mixed", "archive", records, "2026-01-01T00:00:00Z")
        store.finish("mixed", "partial")
        repeat(204) { i ->
            store.start("new-$i", "scheduled", "https://new-$i.example.com")
            store.finish("new-$i", "up_to_date", setOf(if(i % 2 == 0) "calls" else "sms"))
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            activity.setContentView(host)
            HistoryPanel(activity, host, store) {}
            fun buttons() = descendants(host).filterIsInstance<Button>()
            fun text() = descendants(host).filterIsInstance<TextView>().joinToString("\n") { it.text }
            fun click(label: String) = buttons().single { it.text.toString() == label }.performClick()
            fun choose(label: String, index: Int) {
                click(label)
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                dialog.listView.performItemClick(dialog.listView.getChildAt(index), index, index.toLong())
            }
            waitFor { text().contains("new-203.example") }
            choose("All categories", 1)
            waitFor { text().contains("new-202.example") && !text().contains("new-203.example") }
            assertEquals(100, buttons().count { it.text.contains("https://") })
            click("More attempts")
            waitFor { text().contains("mixed.example") }
            assertEquals(3, buttons().count { it.text.contains("https://") })
            click("Previous attempts")
            waitFor { text().contains("new-202.example") }
            choose("calls", 2)
            choose("All outcomes", 3)
            waitFor { text().contains("mixed.example") && !text().contains("new-") }
            descendants(host).filterIsInstance<EditText>().single().setText("CALLER-204")
            waitFor { buttons().count { it.text.contains("https://") } == 1 }
            buttons().single { it.text.contains("mixed.example") }.performClick()
            val seen = mutableSetOf<String>()
            for (offset in listOf(0, 100, 200)) {
                val expected = store.detailPage("mixed", offset)
                waitFor { text().contains(expected.last().getValue("data").jsonObject.getValue("label").jsonPrimitive.content) }
                val detailViews = descendants(host).filterIsInstance<TextView>().filter { it.text.startsWith("Acknowledged:") }
                assertEquals(expected.size, detailViews.size)
                expected.forEach { detail ->
                    val data = detail.getValue("data").jsonObject
                    val id = detail.getValue("source_id").jsonPrimitive.content
                    val row = detailViews.single { it.text.toString().lines().contains("label: ${data.getValue("label").jsonPrimitive.content}") }.text.toString()
                    assertTrue(row.startsWith("Acknowledged: 2026-01-01T00:00:00Z\n"))
                    data.forEach { (key, value) -> assertTrue("Missing $key for $id", row.lines().contains("$key: ${value.jsonPrimitive.contentOrNull ?: "Unknown"}")) }
                    assertTrue("duplicate $id", seen.add(id))
                }
                if (offset < 200) click("More retained records")
            }
            assertEquals(records.map { it.sourceId }.toSet(), seen)
            assertFalse(buttons().any { it.text.toString() == "More retained records" })
            click("Previous retained records")
            waitFor { text().contains("label: Sender-199") }
            assertFalse(text().contains("label: Caller-204"))
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    @Test fun `history pages are bounded and filters search beyond the first page`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val store = AttemptStore(context, object : TokenProtector {
            override fun encrypt(token: String) = token
            override fun decrypt(envelope: String) = envelope
        })
        repeat(205) { i ->
            store.start("attempt-$i", "manual", "https://item-$i.example.com")
            store.finish("attempt-$i", if(i == 0) "partial" else "failed")
        }
        store.acknowledge("attempt-0", "archive", (0..204).map { ArchiveRecord.sms("phone:sms:$it", 1, "12345", "Alice", "body-$it", 3, false, -1) }, "2026-01-01T00:00:00Z")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val host = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            activity.setContentView(host)
            HistoryPanel(activity, host, store) {}
            fun buttons() = descendants(host).filterIsInstance<Button>()
            fun text() = descendants(host).filterIsInstance<TextView>().joinToString("\n") { it.text }
            fun click(s: String) = buttons().single { it.text.toString() == s }.performClick()
            waitFor { text().contains("item-204.example") }
            assertEquals(100, buttons().count { it.text.contains("https://item-") })
            click("More attempts")
            waitFor { text().contains("item-104.example") }
            assertFalse(text().contains("item-204.example"))
            assertEquals(100, buttons().count { it.text.contains("https://item-") })
            click("All outcomes")
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.listView.performItemClick(dialog.listView.getChildAt(3), 3, 3)
            waitFor { text().contains("item-0.example") }
            assertEquals(1, buttons().count { it.text.contains("https://item-") })
            buttons().single { it.text.contains("https://item-") }.performClick()
            waitFor { text().contains("body-99") }
            assertFalse(text().contains("body-100"))
            click("More retained records")
            waitFor { text().contains("body-199") }
            assertFalse(text().contains("body-99"))
            click("More retained records")
            waitFor { text().contains("body-204") }
            assertFalse(text().contains("body-199"))
            assertFalse(buttons().any { it.text.toString() == "More retained records" })
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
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
