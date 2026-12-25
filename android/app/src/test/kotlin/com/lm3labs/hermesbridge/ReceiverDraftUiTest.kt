package com.lm3labs.hermesbridge

import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.lm3labs.hermesbridge.ui.ReceiverActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class ReceiverDraftUiTest {
    private fun descendants(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    @Test fun `failed candidate retains masked draft across rotation and VPN visit until confirmed discard`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val controller = Robolectric.buildActivity(ReceiverActivity::class.java).setup()
        try {
            controller.get().findViewById<Button>(R.id.receiver_edit).performClick()
            controller.get().findViewById<EditText>(R.id.edit_base_origin).setText("invalid-origin")
            controller.get().findViewById<EditText>(R.id.edit_bearer_token).setText("draft-secret-not-persisted")
            controller.get().findViewById<Button>(R.id.btn_save).performClick()
            assertEquals(context.getString(R.string.status_invalid_origin), controller.get().findViewById<TextView>(R.id.tv_settings_feedback).text.toString())
            controller.configurationChange()
            val activity = controller.get()
            assertEquals("invalid-origin", activity.findViewById<EditText>(R.id.edit_base_origin).text.toString())
            assertEquals("draft-secret-not-persisted", activity.findViewById<EditText>(R.id.edit_bearer_token).text.toString())
            assertNotNull(activity.findViewById<EditText>(R.id.edit_bearer_token).transformationMethod)
            assertFalse(activity.findViewById<EditText>(R.id.edit_bearer_token).isSaveEnabled)
            fun button(label: String) = descendants(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == label }
            button("VPN settings").performClick()
            assertEquals(com.lm3labs.hermesbridge.vpn.EmbeddedVpnSettingsActivity::class.java.name, Shadows.shadowOf(activity).nextStartedActivity?.component?.className)
            controller.pause().stop().start().resume()
            assertEquals("draft-secret-not-persisted", activity.findViewById<EditText>(R.id.edit_bearer_token).text.toString())
            button("Cancel editing").performClick()
            val keep = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            keep.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.btn_save).visibility)
            button("Cancel editing").performClick()
            val discard = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            discard.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(View.GONE, activity.findViewById<Button>(R.id.btn_save).visibility)
            assertEquals("", activity.findViewById<EditText>(R.id.edit_bearer_token).text.toString())
            assertNull(com.lm3labs.hermesbridge.data.SyncConfigStore(context).loadForSync())
        } finally { controller.pause().stop().destroy(); WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
