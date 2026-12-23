package com.lm3labs.hermesbridge.conversations

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import com.lm3labs.hermesbridge.R

// Hide on pause, require a fresh device challenge on every cold start and
// return from the background. An authentication result is never persisted.
abstract class ChatActivity : ComponentActivity() {
    private var resumed = false
    private var unlocked = false
    private var pendingSuccessAt: Long? = null
    private var confirming = false
    private var challenge: CancellationSignal? = null
    internal var active = false
        private set
    private val confirm = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        confirming = false
        if (it.resultCode == RESULT_OK) authenticated() else finish()
    }

    final override fun onResume() {
        super.onResume()
        resumed = true
        // A system credential result can arrive before the activity returns.
        // Accept it only for the immediate handoff, never an unrelated later visit.
        pendingSuccessAt?.let { unlocked = SystemClock.elapsedRealtime() - it <= 5_000L }
        pendingSuccessAt = null
        showOrChallenge()
    }

    private fun authenticated() {
        if (!resumed) {
            pendingSuccessAt = SystemClock.elapsedRealtime()
            return
        }
        unlocked = true
        showOrChallenge()
    }

    private fun showOrChallenge() {
        val content = findViewById<View>(android.R.id.content)
        if (!unlocked) content.visibility = View.INVISIBLE
        if (isFinishing || isDestroyed || confirming || challenge != null) return
        val device = getSystemService(KeyguardManager::class.java)
        // The original direct client stores neither credentials nor history.
        // Never open the persistent workspace on an unsecured device.
        if (device?.isDeviceSecure != true) {
            if (this is ConversationsActivity) unlocked = true else return unavailable(R.string.workspace_setup_lock)
        }
        if (!unlocked || device?.isDeviceLocked == true) {
            unlocked = false
            content.visibility = View.INVISIBLE
            if (Build.VERSION.SDK_INT >= 29 && this !is ConversationsActivity) promptBiometric()
            else confirmCredential(device)
            return
        }
        active = true
        onUnlocked()
        content.visibility = View.VISIBLE
    }

    protected open val unlockReason get() = R.string.workspace_unlock

    @RequiresApi(29)
    @Suppress("DEPRECATION") // Android 10 predates setAllowedAuthenticators.
    private fun promptBiometric() {
        val signal = CancellationSignal()
        challenge = signal
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (challenge !== signal) return
                challenge = null
                authenticated()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (challenge !== signal) return
                challenge = null
                finish()
            }
        }
        try {
            val builder = BiometricPrompt.Builder(this).setTitle(getString(R.string.app_name))
                .setSubtitle(getString(unlockReason))
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            } else builder.setDeviceCredentialAllowed(true)
            builder.build().authenticate(signal, mainExecutor, callback)
        } catch (_: RuntimeException) {
            challenge = null
            unavailable(R.string.workspace_unlock_failed)
        }
    }

    @Suppress("DEPRECATION") // Keep the API 28 and Basic client credential challenge.
    private fun confirmCredential(device: KeyguardManager?) {
        try {
            val prompt = device?.createConfirmDeviceCredentialIntent(getString(R.string.app_name),
                getString(unlockReason)) ?: return unavailable(R.string.workspace_setup_lock)
            confirming = true
            confirm.launch(prompt)
        } catch (_: RuntimeException) { unavailable(R.string.workspace_unlock_failed) }
    }

    protected open fun onUnlocked() = Unit
    protected open val requestingPermission: Boolean get() = false

    override fun onPause() {
        resumed = false
        active = false
        // Android pauses the owner beneath a transient permission sheet. Hiding
        // the document then would cancel the very capture awaiting consent.
        if (!requestingPermission) findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        super.onPause()
    }

    override fun onStop() {
        unlocked = false
        pendingSuccessAt = null
        // Android 10 starts a separate ConfirmDeviceCredential activity for the
        // combined prompt. Cancelling it here would cancel the challenge itself.
        if (Build.VERSION.SDK_INT != 29) cancelChallenge()
        findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        super.onStop()
    }

    override fun onDestroy() {
        cancelChallenge()
        super.onDestroy()
    }

    private fun cancelChallenge() {
        val pending = challenge
        challenge = null
        pending?.cancel()
    }

    private fun unavailable(reason: Int) {
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        finish()
    }
}
