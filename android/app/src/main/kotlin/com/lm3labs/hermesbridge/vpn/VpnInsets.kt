package com.lm3labs.hermesbridge.vpn

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

internal fun applyVpnInsets(root: View, toolbar: View, scroll: View) {
    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        toolbar.setPadding(bars.left, bars.top, bars.right, 0)
        scroll.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime.bottom))
        insets
    }
    ViewCompat.requestApplyInsets(root)
}
