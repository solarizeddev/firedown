package com.solarized.firedown.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A dialog or bottom sheet has a window of its own, and FLAG_SECURE on the
 * screen under it says nothing about that window: over a private tab, which
 * can't be captured, the Captured sheet could be.
 */
public final class SecureWindows {

    private SecureWindows() {
    }

    /** Protects the dialog when the screen it belongs to is protected. */
    public static void follow(@Nullable Dialog dialog) {
        Activity activity = dialog != null ? activityOf(dialog.getContext()) : null;
        Window window = dialog != null ? dialog.getWindow() : null;
        if (activity == null || window == null) return;
        int flags = activity.getWindow().getAttributes().flags;
        if ((flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    @Nullable
    private static Activity activityOf(@NonNull Context context) {
        Context c = context;
        while (c instanceof ContextWrapper wrapper) {
            if (c instanceof Activity activity) return activity;
            c = wrapper.getBaseContext();
        }
        return null;
    }
}
