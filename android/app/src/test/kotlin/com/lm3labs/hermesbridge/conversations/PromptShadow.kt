package com.lm3labs.hermesbridge.conversations

import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import java.util.concurrent.Executor
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.annotation.Resetter
import org.robolectric.shadow.api.Shadow

// Keep the platform builder and callback wiring. Substitute only the system prompt UI.
@Implements(BiometricPrompt::class)
class PromptShadow {
    @RealObject lateinit var prompt: BiometricPrompt
    lateinit var signal: CancellationSignal
    lateinit var callback: BiometricPrompt.AuthenticationCallback

    @Implementation
    fun authenticate(signal: CancellationSignal, executor: Executor, callback: BiometricPrompt.AuthenticationCallback) {
        this.signal = signal
        this.callback = callback
        latest = this
    }

    fun succeed() = callback.onAuthenticationSucceeded(Shadow.newInstanceOf(BiometricPrompt.AuthenticationResult::class.java))

    companion object {
        var latest: PromptShadow? = null
        @JvmStatic @Resetter fun reset() { latest = null }
    }
}
