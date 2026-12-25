package com.lm3labs.hermesbridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import org.robolectric.annotation.GraphicsMode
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `sunset and bridge stay visible after adaptive cropping`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val icon = context.getDrawable(id) as AdaptiveIconDrawable
            val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, bitmap.width, bitmap.height)
            icon.draw(Canvas(bitmap))
            assertEquals("sun", Color.rgb(255, 197, 128), bitmap.getPixel(236, 120))
            assertEquals("deck", Color.rgb(225, 255, 242), bitmap.getPixel(200, 236))
            assertEquals("water", Color.rgb(22, 85, 84), bitmap.getPixel(200, 340))
        }
    }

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
