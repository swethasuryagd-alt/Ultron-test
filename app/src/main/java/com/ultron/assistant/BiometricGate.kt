package com.ultron.assistant

import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

class BiometricGate(private val activity: AppCompatActivity) {
    private val prefs = UltronPrefs(activity)

    fun verifyAndOpenSettings(
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        // Owner can turn off fingerprint requirement from inside Settings (ON by default)
        if (!prefs.requireFingerprintForSettings) {
            PipelineTraceBus.log(TraceCategory.SECURITY, "Settings lock disabled by owner", prefs.currentMode)
            onSuccess()
            return
        }

        // Check 30-second lockout after 5 failed attempts
        val now = System.currentTimeMillis()
        if (prefs.biometricLockoutUntilMs > now) {
            val secs = ((prefs.biometricLockoutUntilMs - now) / 1000L).coerceAtLeast(1L)
            val msg = "Too many failed attempts. Wait $secs seconds and try again."
            PipelineTraceBus.log(TraceCategory.SECURITY, msg, prefs.currentMode)
            onError(msg)
            return
        }

        val bm = BiometricManager.from(activity)
        when (bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                showPrompt(onSuccess, onError)
            }
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                val msg = "Add a fingerprint in your phone's security settings to open Ultron Settings."
                PipelineTraceBus.log(TraceCategory.SECURITY, msg, prefs.currentMode)
                onError(msg)
            }
            else -> {
                val msg = "Add a fingerprint in your phone's security settings to open Ultron Settings."
                PipelineTraceBus.log(TraceCategory.SECURITY, msg, prefs.currentMode)
                onError(msg)
            }
        }
    }

    private fun showPrompt(
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    prefs.biometricFailedAttempts = 0
                    prefs.biometricLockoutUntilMs = 0L
                    PipelineTraceBus.log(TraceCategory.SECURITY, "Fingerprint verified; Settings unlocked", prefs.currentMode)
                    onSuccess()
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    val fails = prefs.biometricFailedAttempts + 1
                    prefs.biometricFailedAttempts = fails
                    if (fails >= MAX_ATTEMPTS) {
                        prefs.biometricLockoutUntilMs = System.currentTimeMillis() + LOCKOUT_MS
                        prefs.biometricFailedAttempts = 0
                        val msg = "Fingerprint not recognised. Locked for 30 seconds."
                        PipelineTraceBus.log(TraceCategory.SECURITY, msg, prefs.currentMode)
                        onError(msg)
                    } else {
                        val msg = "Fingerprint not recognised. (${MAX_ATTEMPTS - fails} attempts left)"
                        PipelineTraceBus.log(TraceCategory.SECURITY, msg, prefs.currentMode)
                        onError("Fingerprint not recognised.")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    val msg = if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    ) {
                        "Fingerprint check cancelled."
                    } else {
                        "Fingerprint not recognised."
                    }
                    PipelineTraceBus.log(TraceCategory.SECURITY, msg, prefs.currentMode)
                    onError(msg)
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Ultron Settings Lock")
            .setSubtitle("Verify your fingerprint to open Settings")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("Cancel")
            .build()

        prompt.authenticate(info)
    }

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val LOCKOUT_MS = 30_000L
    }
}
