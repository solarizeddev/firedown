package com.solarized.firedown.settings;

import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;
import androidx.navigation.NavBackStackEntry;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.R;
import com.solarized.firedown.sync.BackupStores;
import com.solarized.firedown.sync.CloudBackupManager;

import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;

/**
 * Backup → "Your own server": WebDAV or S3, one form at a time under a
 * toggle. Opens on the kind in use. The other form is hidden, not removed, so
 * what was typed in it stays.
 */
@AndroidEntryPoint
public class ServerConnectFragment extends Fragment {

    /** Set to true on the opener's back-stack entry once a server is saved. */
    public static final String RESULT = "server_connected";

    private static final String TAG_WEBDAV = "webdav";
    private static final String TAG_S3 = "s3";

    @Inject
    CloudBackupManager mCloudBackup;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_server_connect, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        MaterialButtonToggleGroup kinds = view.findViewById(R.id.server_kinds);
        if (savedInstanceState == null) {
            boolean s3 = mCloudBackup.place() == BackupStores.Place.S3;
            kinds.check(s3 ? R.id.server_s3 : R.id.server_webdav);
            show(s3);
        }
        // A rotation restores the checked button and the two forms by itself.
        kinds.addOnButtonCheckedListener((group, id, checked) -> {
            if (checked) {
                show(id == R.id.server_s3);
            }
        });
    }

    private void show(boolean s3) {
        FragmentManager forms = getChildFragmentManager();
        Fragment shown = forms.findFragmentByTag(s3 ? TAG_S3 : TAG_WEBDAV);
        Fragment other = forms.findFragmentByTag(s3 ? TAG_WEBDAV : TAG_S3);
        FragmentTransaction change = forms.beginTransaction();
        if (other != null) {
            change.hide(other);
        }
        if (shown != null) {
            change.show(shown);
        } else if (s3) {
            change.add(R.id.server_form, new S3ConnectFragment(), TAG_S3);
        } else {
            change.add(R.id.server_form, new WebDavConnectFragment(), TAG_WEBDAV);
        }
        change.commit();
    }

    /** A form's server is saved: back to the Backup screen, which goes on. */
    void onConnected() {
        NavController nav = NavHostFragment.findNavController(this);
        NavBackStackEntry opener = nav.getPreviousBackStackEntry();
        if (opener != null) {
            opener.getSavedStateHandle().set(RESULT, true);
        }
        View anchor = requireActivity().findViewById(android.R.id.content);
        String label = mCloudBackup.providerLabel();
        nav.popBackStack();
        if (anchor != null && mCloudBackup.hasAccount() && !TextUtils.isEmpty(label)) {
            Snackbar.make(anchor, getString(R.string.folder_backup_folder_set, label),
                    Snackbar.LENGTH_LONG).show();
        }
    }
}
