package com.lm3labs.hermesbridge

import android.content.Context
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LauncherIconTest {
    @Test
    fun `launcher and round resources load the bridge adaptive artwork`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        assertEquals(R.mipmap.ic_launcher, context.applicationInfo.icon)
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val drawable = context.getDrawable(id)
            assertTrue(drawable is AdaptiveIconDrawable)
            val adaptive = drawable as AdaptiveIconDrawable
            assertNotNull(adaptive.background)
            assertNotNull(adaptive.foreground)
            assertNotNull(adaptive.monochrome)
        }
    }
}
