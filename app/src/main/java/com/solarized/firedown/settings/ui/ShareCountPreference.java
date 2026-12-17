package com.solarized.firedown.settings.ui;

import android.content.Context;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceViewHolder;

import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.solarized.firedown.R;

/**
 * A {@link CountPreference} with a bar of its SHARE of a whole under the
 * title ({@code preference_share_count}): the "Today by request type" rows
 * of Settings → Trackers and ads blocked, each with its glyph and count. The
 * bar is set without animation, like the counts: a push from the extension
 * changes it in place.
 */
public class ShareCountPreference extends CountPreference {

    private static final int SHARE_MAX = 1000;

    private int mShare;

    public ShareCountPreference(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public ShareCountPreference(@NonNull Context context) {
        super(context);
        init();
    }

    private void init() {
        setLayoutResource(R.layout.preference_share_count);
        setWidgetLayoutResource(0);
    }

    /** The row's part of {@code whole}; a whole of 0 empties the bar. */
    public void setShare(long part, long whole) {
        int share = 0;
        if (whole > 0 && part > 0) {
            share = (int) Math.min(SHARE_MAX, Math.round(part * (double) SHARE_MAX / whole));
        }
        if (mShare == share) {
            return;
        }
        mShare = share;
        notifyChanged();
    }

    @Override
    public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
        super.onBindViewHolder(holder);
        LinearProgressIndicator bar = (LinearProgressIndicator) holder.findViewById(R.id.preference_share);
        if (bar != null) {
            bar.setProgressCompat(mShare, false);
        }
    }
}
