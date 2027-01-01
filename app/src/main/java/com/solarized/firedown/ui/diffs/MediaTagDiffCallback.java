package com.solarized.firedown.ui.diffs;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;

import com.solarized.firedown.data.entity.MediaTagEntity;
import java.util.Objects;

public class MediaTagDiffCallback extends DiffUtil.ItemCallback<MediaTagEntity> {

    @Override
    public boolean areItemsTheSame(@NonNull MediaTagEntity oldItem, @NonNull MediaTagEntity newItem) {
        return oldItem.getUid() == newItem.getUid();
    }

    @Override
    public boolean areContentsTheSame(@NonNull MediaTagEntity oldItem, @NonNull MediaTagEntity newItem) {
        return Objects.equals(oldItem.getText(), newItem.getText());
    }
}
