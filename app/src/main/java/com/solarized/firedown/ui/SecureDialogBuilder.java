package com.solarized.firedown.ui;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * The app's dialog builder: a dialog built here can't be captured over a
 * screen that can't be (SecureWindows). {@code show()} goes through
 * {@code create()} too. Its setters return the parent's type, so a variable
 * that holds a chain of them is a MaterialAlertDialogBuilder.
 */
public class SecureDialogBuilder extends MaterialAlertDialogBuilder {

    public SecureDialogBuilder(@NonNull Context context) {
        super(context);
    }

    public SecureDialogBuilder(@NonNull Context context, int themeResId) {
        super(context, themeResId);
    }

    @NonNull
    @Override
    public AlertDialog create() {
        AlertDialog dialog = super.create();
        SecureWindows.follow(dialog);
        return dialog;
    }
}
