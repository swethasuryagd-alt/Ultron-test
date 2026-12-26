package com.ultron.assistant

import android.content.Context
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Enforces Android BIOMETRIC_STRONG fingerprint lock before opening Ultron Settings.
 * - Never stores fingerprints or passwords in Ultron.
 * - Allows 5 failed attempts, then enforces a 30-second lockout.
 * - Issues a short-lived single-use in-memory auth token consumed by SettingsActivity.
 */
object BiometricGate {

    private const val MAX_ATTEMPTS = 5
    private const val LOCKOUT_MS = 30_000L
    private const val TOKEN_VALID_MS = 15_000L

    private var failedAttempts = 0
    private var lockoutUntilElapsed = 0L

    @Volatile
    private var lastVerifiedElapsed = 0L

    const val MSG_NO_FINGERPRINT =
        "Add a fingerprint in your phone's security settings to open Ultron Settings."
    const val MSG_NOT_RECOGNISED = "Fingerprint not recognised."

    fun remainingLockoutSeconds(): Int {
        val now = SystemClock.elapsedRealtime()
        return if (now < lockoutUntilElapsed) {
            ((lockoutUntilElapsed - now) / 1000L + 1L).toInt()
        } else {
            0
        }
    }

    fun markVerified() {
        failedAttempts = 0
        lockoutUntilElapsed = 0L
        lastVerifiedElapsed = SystemClock.elapsedRealtime()
    }

    fun consumeVerifiedToken(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val ok = lastVerifiedElapsed > 0L && (now - lastVerifiedElapsed) <= TOKEN_VALID_MS
        lastVerifiedElapsed = 0L
        return ok
    }

    fun checkCanAuthenticate(context: Context): Int {
        val manager = BiometricManager.from(context)
        return manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
    }

    fun promptToOpenSettings(
        activity: FragmentActivity,
        onAuthorized: () -> Unit,
        onDenied: (message: String) -> Unit
    ) {
        if (!Prefs.isFingerprintRequiredForSettings(activity)) {
            markVerified()
            onAuthorized()
            return
        }

        val waitSec = remainingLockoutSeconds()
        if (waitSec > 0) {
            onDenied("Too many failed attempts. Try again in ${waitSec}s.")
            return
        }

        when (checkCanAuthenticate(activity)) {
            BiometricManager.BIOMETRIC_SUCCESS -> Unit
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> {
                onDenied(MSG_NO_FINGERPRINT)
                return
            }
            else -> {
                onDenied(MSG_NO_FINGERPRINT)
                return
            }
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    markVerified()
                    onAuthorized()
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    failedAttempts++
                    if (failedAttempts >= MAX_ATTEMPTS) {
                        lockoutUntilElapsed = SystemClock.elapsedRealtime() + LOCKOUT_MS
                        failedAttempts = 0
                        onDenied("$MSG_NOT_RECOGNISED Wait 30 seconds before trying again.")
                    } else {
                        val left = MAX_ATTEMPTS - failedAttempts
                        onDenied("$MSG_NOT_RECOGNISED ($left attempts left)")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    when (errorCode) {
                        BiometricPrompt.ERROR_NO_BIOMETRICS,
                        BiometricPrompt.ERROR_HW_NOT_PRESENT,
                        BiometricPrompt.ERROR_HW_UNAVAILABLE -> onDenied(MSG_NO_FINGERPRINT)
                        BiometricPrompt.ERROR_LOCKOUT,
                        BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> {
                            lockoutUntilElapsed = SystemClock.elapsedRealtime() + LOCKOUT_MS
                            onDenied("Fingerprint locked. Wait 30 seconds before trying again.")
                        }
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED -> onDenied("Settings kept locked.")
                        else -> onDenied("$MSG_NOT_RECOGNISED ($errString)")
                    }
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Ultron Settings")
            .setSubtitle("Use your fingerprint to open Settings")
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info)
    }
}
