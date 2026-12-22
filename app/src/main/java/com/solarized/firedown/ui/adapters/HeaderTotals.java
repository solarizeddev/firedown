package com.solarized.firedown.ui.adapters;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.utils.GroupAggregate;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The section headers' numbers ("9 files · 1.2 GB") by category.
 *
 * <p>A new sort's totals arrive before its list does, and name none of the
 * headers still on screen: "Today" went without its numbers for some twenty
 * frames on every sort change (DownloadsFactsDeviceTest). A category the newest
 * totals don't name is a header on its way out, so it keeps its last numbers.
 */
final class HeaderTotals {

    @NonNull private Map<Integer, GroupAggregate> mNewest = Collections.emptyMap();
    /** Last numbers of categories {@link #mNewest} doesn't name: a handful. */
    private final Map<Integer, GroupAggregate> mOutgoing = new HashMap<>();

    @Nullable
    GroupAggregate get(int category) {
        GroupAggregate newest = mNewest.get(category);
        return newest != null ? newest : mOutgoing.get(category);
    }

    /** @return the categories whose header now reads differently */
    @NonNull
    Set<Integer> update(@NonNull Map<Integer, GroupAggregate> totals) {
        if (mNewest == totals || mNewest.equals(totals)) return Collections.emptySet();
        Set<Integer> changed = new HashSet<>();
        for (Map.Entry<Integer, GroupAggregate> e : totals.entrySet()) {
            if (!e.getValue().equals(get(e.getKey()))) changed.add(e.getKey());
        }
        mOutgoing.putAll(mNewest);
        mOutgoing.keySet().removeAll(totals.keySet());
        mNewest = totals;
        return changed;
    }
}
