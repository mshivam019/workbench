package dev.pocket.workbench;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.widget.Toast;

/** Asks for fingerprint, face or the screen lock before credential-bearing actions. */
final class BiometricGate {
    private static final int AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private BiometricGate() {}

    /** Runs {@code action} after the user authenticates, or at once when the phone has no screen lock. */
    static void require(Activity activity, String title, Runnable action) {
        BiometricManager manager = activity.getSystemService(BiometricManager.class);
        int available = manager == null ? BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE : manager.canAuthenticate(AUTHENTICATORS);
        if (available == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED || available == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE) {
            action.run();
            return;
        }
        BiometricPrompt prompt = new BiometricPrompt.Builder(activity).setTitle(title).setAllowedAuthenticators(AUTHENTICATORS).build();
        prompt.authenticate(new CancellationSignal(), activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                if (!activity.isFinishing() && !activity.isDestroyed()) action.run();
            }
            @Override public void onAuthenticationError(int code, CharSequence message) {
                if (code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED || code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) return;
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
