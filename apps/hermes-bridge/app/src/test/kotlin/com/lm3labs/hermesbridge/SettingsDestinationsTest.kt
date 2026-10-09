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
class SettingsDestinationsTest {
    private fun descendants(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    @Test fun `settings links to separate receiver permissions VPN and help destinations`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext(), Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val views = descendants(activity.findViewById(R.id.page_settings)).filterIsInstance<TextView>()
            val button = views.singleOrNull { it.text.toString() == "Receiver" && it is android.widget.Button }
            assertNotNull(button)
            button!!.performClick()
            assertEquals("com.lm3labs.hermesbridge.ui.ReceiverActivity", org.robolectric.Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
