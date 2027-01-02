package com.solarized.firedown.settings;

import android.content.Context;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.solarized.firedown.R;
import com.solarized.firedown.sync.model.VaultEntry;

import java.util.List;

/** The card over the Backups list on a new phone: how much is only in the
 *  backup, and one button to bring it here. */
final class RestoreAllCardAdapter extends RecyclerView.Adapter<RestoreAllCardAdapter.CardHolder> {

    private final Runnable mOnRestore;
    private int mFiles;
    private long mBytes;
    private long mFree;

    RestoreAllCardAdapter(Runnable onRestore) {
        mOnRestore = onRestore;
    }

    /** Null or empty {@code files} takes the card away; {@code free} is -1
     *  when unknown. */
    void bind(@Nullable List<VaultEntry> files, long free) {
        int count = files == null ? 0 : files.size();
        long bytes = 0;
        for (int i = 0; i < count; i++) {
            bytes += Math.max(0, files.get(i).size);
        }
        boolean was = mFiles > 0;
        boolean same = mFiles == count && mBytes == bytes
                && (free < 0) == (mFree < 0) && Math.abs(free - mFree) < (100L << 20);
        mFiles = count;
        mBytes = bytes;
        mFree = free;
        if (count > 0 && !was) {
            notifyItemInserted(0);
        } else if (count == 0 && was) {
            notifyItemRemoved(0);
        } else if (count > 0 && !same) {
            notifyItemChanged(0);
        }
    }

    @Override
    public int getItemCount() {
        return mFiles > 0 ? 1 : 0;
    }

    @NonNull
    @Override
    public CardHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_restore_all_card, parent, false);
        view.findViewById(R.id.restore_all_button).setOnClickListener(v -> mOnRestore.run());
        return new CardHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull CardHolder holder, int position) {
        Context context = holder.itemView.getContext();
        holder.title.setText(context.getResources().getQuantityString(
                R.plurals.backup_only_in_backup, mFiles, mFiles));
        String size = Formatter.formatShortFileSize(context, mBytes);
        holder.line.setText(mFree < 0 ? size : context.getString(R.string.backup_restore_space,
                size, Formatter.formatShortFileSize(context, mFree)));
    }

    static final class CardHolder extends RecyclerView.ViewHolder {
        final TextView title;
        final TextView line;

        CardHolder(@NonNull View view) {
            super(view);
            title = view.findViewById(R.id.restore_all_title);
            line = view.findViewById(R.id.restore_all_line);
        }
    }
}
