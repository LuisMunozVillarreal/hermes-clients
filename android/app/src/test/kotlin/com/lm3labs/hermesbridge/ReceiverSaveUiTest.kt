package com.lm3labs.hermesbridge

import android.os.Looper
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.material.button.MaterialButton
import com.lm3labs.hermesbridge.ui.MainViewModel
import com.lm3labs.hermesbridge.ui.ReceiverActivity
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NumericAddressShadow::class])
class ReceiverSaveUiTest {
    @Before fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After fun close() { WorkManagerTestInitHelper.closeWorkDatabase() }

    @Test fun `pending save blocks duplicate clicks and restores Save after failure`() {
        Robolectric.buildActivity(ReceiverActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            activity.findViewById<MaterialButton>(R.id.receiver_edit).performClick()
            val save = activity.findViewById<MaterialButton>(R.id.btn_save)
            val feedback = activity.findViewById<TextView>(R.id.tv_settings_feedback)
            val model = ViewModelProvider(activity)[MainViewModel::class.java]
            fun await(check: () -> Boolean) {
                val deadline = System.nanoTime() + 10_000_000_000L
                while (!check() && System.nanoTime() < deadline) {
                    main.idle()
                    Thread.sleep(10)
                }
                assertTrue("Feedback: ${feedback.text}", check())
            }
            await { model.uiState.value.configLoaded }
            val origin = activity.findViewById<EditText>(R.id.edit_base_origin)
            origin.setText("https://receiver.example")
            val pending = activity.getString(R.string.status_saving_configuration)
            // Hold validation until the UI has rendered the in-flight operation.
            val mutex = MainViewModel::class.java.getDeclaredField("saveMutex")
                .apply { isAccessible = true }.get(model) as Mutex
            assertTrue(mutex.tryLock())
            try {
                save.performClick()
                assertFalse("Save must be disabled during the active-work check", save.isEnabled)
                await { feedback.text.toString() == pending }
                assertTrue(save.isShown)
                assertFalse("Save must be disabled while validating", save.isEnabled)
                assertEquals(pending, save.text.toString())
                // A queued click can still invoke the listener with an invalid draft.
                origin.setText("invalid")
                save.performClick()
                assertEquals(pending, feedback.text.toString())
            } finally {
                mutex.unlock()
            }
            // No token was entered, so validation fails locally without a network request.
            val failure = activity.getString(R.string.status_saving_failed)
            await { feedback.text.toString() == failure }
            assertTrue(save.isEnabled)
            assertEquals(activity.getString(R.string.settings_save), save.text.toString())
            save.performClick()
            assertEquals(activity.getString(R.string.status_invalid_origin), feedback.text.toString())
        }
    }
}