package com.lm3labs.hermesbridge

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class HistoryUiTest {
    private fun descendants(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    @Test fun `history offers retained attempt filters search and local clear`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val text = descendants(activity.findViewById(R.id.page_synced)).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(text.contains("Clear local history"))
            assertTrue(text.contains("All categories"))
            assertTrue(text.contains("All outcomes"))
            assertTrue(descendants(activity.findViewById(R.id.page_synced)).filterIsInstance<android.widget.EditText>().any { it.hint.toString() == "Search names or numbers" })
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
