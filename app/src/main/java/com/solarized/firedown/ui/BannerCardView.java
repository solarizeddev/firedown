package com.solarized.firedown.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.card.MaterialCardView;

/**
 * The root of the in-list banner cards (item_sync_banner,
 * fragment_tabs_archive_banner): a MaterialCardView that TalkBack calls a
 * BUTTON. The whole card is the banner's action, so it is one focus stop that
 * reads its content description (title, body, action) and then "button".
 *
 * <p>Why a subclass and not an AccessibilityDelegateCompat: MaterialCardView's
 * own onInitializeAccessibilityNodeInfo calls super (which runs any delegate)
 * and THEN sets the class name to androidx CardView, overwriting whatever the
 * delegate set. Only an override that runs after it keeps the Button role.
 */
public class BannerCardView extends MaterialCardView {

    public BannerCardView(@NonNull Context context) {
        super(context);
    }

    public BannerCardView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    public BannerCardView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(@NonNull AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName(Button.class.getName());
    }
}
