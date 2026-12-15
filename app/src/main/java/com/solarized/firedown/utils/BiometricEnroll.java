package com.solarized.firedown.utils;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;

import androidx.activity.result.ActivityResultLauncher;
import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;

/**
 * Opens the screen where the user sets up a fingerprint, face or screen lock
 * for App lock: the biometric enrollment screen (Android 11+), else Security
 * settings, else Settings itself. Android's docs say the enrollment screen may
 * not exist, and stripped vendor builds, tablets and TV boxes can lack
 * Security settings too; {@code launch()} throws ActivityNotFoundException
 * then, which crashed both callers.
 */
public final class BiometricEnroll {

    private static final String TAG = BiometricEnroll.class.getSimpleName();

    private BiometricEnroll() {
    }

    /**
     * Launch the first of those screens that exists. False when none does:
     * the launcher's result callback will not run, so the caller does what
     * that callback would have done.
     */
    public static boolean launch(@NonNull ActivityResultLauncher<Intent> launcher) {
        for (Intent intent : candidates()) {
            try {
                launcher.launch(intent);
                return true;
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "no activity for " + intent.getAction());
            }
        }
        return false;
    }

    private static Intent[] candidates() {
        Intent security = new Intent(Settings.ACTION_SECURITY_SETTINGS);
        Intent settings = new Intent(Settings.ACTION_SETTINGS);
        if (!BuildUtils.hasAndroidR()) {
            return new Intent[]{security, settings};
        }
        Intent enroll = new Intent(Settings.ACTION_BIOMETRIC_ENROLL);
        enroll.putExtra(Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED,
                BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        return new Intent[]{enroll, security, settings};
    }
}
