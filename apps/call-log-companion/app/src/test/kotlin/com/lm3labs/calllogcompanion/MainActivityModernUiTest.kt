package com.lm3labs.calllogcompanion

import android.os.Bundle
import android.view.View
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityModernUiTest {
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After
    fun tearDown() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test
    fun `primary controls are separate from synced data and settings`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val navigation = activity.findViewById<BottomNavigationView>(R.id.bottom_navigation)

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_overview).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_synced).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_settings).visibility)

        navigation.selectedItemId = R.id.nav_synced
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_overview).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_synced).visibility)

        navigation.selectedItemId = R.id.nav_settings
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_settings).visibility)
    }

    @Test
    fun `sync progress uses a Material linear indicator`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

        assertTrue(activity.findViewById<View>(R.id.progress_sync) is LinearProgressIndicator)
    }

    @Test
    fun `selected page survives activity recreation`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.get().findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId =
            R.id.nav_settings
        val state = Bundle()
        controller.saveInstanceState(state).pause().stop().destroy()

        val recreated = Robolectric.buildActivity(MainActivity::class.java)
            .create(state)
            .start()
            .restoreInstanceState(state)
            .resume()
            .visible()
            .get()

        assertEquals(
            R.id.nav_settings,
            recreated.findViewById<BottomNavigationView>(R.id.bottom_navigation).selectedItemId,
        )
        assertEquals(View.VISIBLE, recreated.findViewById<View>(R.id.page_settings).visibility)
    }

    @Test
    fun `about and cancel controls remain discoverable`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val about = activity.findViewById<Button>(R.id.btn_about)
        val cancel = activity.findViewById<Button>(R.id.btn_cancel_sync)
        val persistentControls = activity.findViewById<View>(R.id.persistent_sync_controls)

        assertEquals("About", about.text.toString())
        assertEquals(View.VISIBLE, cancel.visibility)
        assertFalse(cancel.isEnabled)
        assertEquals(persistentControls, cancel.parent)

        about.performClick()
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        val installedVersion = formatInstalledVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        assertTrue(dialog.findViewById<android.widget.TextView>(android.R.id.message).text.contains(installedVersion))
    }
}
