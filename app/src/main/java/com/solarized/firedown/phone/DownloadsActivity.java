package com.solarized.firedown.phone;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.NavDestination;
import androidx.navigation.fragment.NavHostFragment;

import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.BaseActivity;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.R;
import com.solarized.firedown.UpdatePromptPolicy;
import com.solarized.firedown.Keys;
import com.solarized.firedown.p2pshare.P2pShareController;
import com.solarized.firedown.phone.fragments.P2pReceiveFragment;
import com.solarized.firedown.phone.fragments.StorageFragment;


import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;

/* @AndroidEntryPoint must be on THIS class, not only on BaseActivity: Hilt
 * members-injection only covers fields declared on the annotated class — an
 * unannotated subclass's own @Inject fields are left null (the
 * DownloadFragment.onRestoreTreePicked NPE lesson). */
@AndroidEntryPoint
public class DownloadsActivity extends BaseActivity {


    private static final String TAG = DownloadsActivity.class.getSimpleName();
    /** Open with the Storage screen pushed over the list (Settings → Downloads → Storage). */
    public static final String EXTRA_OPEN_STORAGE = "com.solarized.firedown.extra.OPEN_STORAGE";
    /**
     * Open on the LIVE share screen (the P2pShareService notification's tap):
     * value {@link #P2P_SEND} or {@link #P2P_RECEIVE}. The screen attaches to
     * the controller's running session; nothing is started here.
     */
    public static final String EXTRA_OPEN_P2P = "com.solarized.firedown.extra.OPEN_P2P";
    public static final String P2P_SEND = "send";
    public static final String P2P_RECEIVE = "receive";


    /* The main list: the update sheet may open here. A sub-screen (a form,
     * a share screen, a review list) is something being used, like a page. */
    @NonNull
    @Override
    protected UpdatePromptPolicy.Place updatePromptPlace() {
        return showsDestination(R.id.downloads)
                ? UpdatePromptPolicy.Place.SCREEN : UpdatePromptPolicy.Place.PAGE;
    }

    /* Opened from a notification or a link with no browser behind it,
     * Back and Up go to the browser, not out of the app. */
    @Override
    protected boolean leavesToBrowser() {
        return true;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        setContentView(R.layout.actvity_downloads);

        mActivityContentFrame = findViewById(R.id.content_frame);

        NavHostFragment navHostFragment = mActivityContentFrame.getFragment();

        NavController navController = navHostFragment.getNavController();

        Intent intent = getIntent();

        Bundle bundle = intent.getExtras();

        if(bundle != null) bundle.putString(Keys.INTENT_ACTION, intent.getAction());

        navController.setGraph(R.navigation.nav_graph_downloads, bundle);

        handleP2pDeepLink(navController, intent);
        // Only on a fresh start: a rotation restores the nav back stack itself,
        // and re-navigating here would push a second Storage on top of it.
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_OPEN_STORAGE, false)) {
            Bundle storageArgs = new Bundle();
            storageArgs.putBoolean(StorageFragment.ARG_OPENED_DIRECTLY, true);
            navController.navigate(R.id.storage, storageArgs);
        }
        if (savedInstanceState == null) {
            openLiveShare(navController, intent);
        }

    }

    /**
     * The share notification's tap: push the live screen unless it is already
     * on top. Singletop, so a tap while the screen is showing lands in
     * onNewIntent and must not stack a second copy.
     */
    private void openLiveShare(NavController navController, Intent intent) {
        String which = intent.getStringExtra(EXTRA_OPEN_P2P);
        if (which == null) {
            return;
        }
        intent.removeExtra(EXTRA_OPEN_P2P);
        int target = P2P_RECEIVE.equals(which) ? R.id.p2p_receive : R.id.p2p_send;
        if (navController.getCurrentDestination() != null
                && navController.getCurrentDestination().getId() == target) {
            return;
        }
        navController.navigate(target);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        // A download notification is about the list: show it, not the
        // sub-screen this Downloads was left on (Storage, a tool, a share).
        if (intent != null && IntentActions.DOWNLOAD_FINISH.equals(intent.getAction())
                && mActivityContentFrame != null) {
            NavHostFragment navHostFragment = mActivityContentFrame.getFragment();
            navHostFragment.getNavController().popBackStack(R.id.downloads, false);
        }
        if (intent != null && intent.hasExtra(EXTRA_OPEN_P2P) && mActivityContentFrame != null) {
            setIntent(intent);
            NavHostFragment navHostFragment = mActivityContentFrame.getFragment();
            openLiveShare(navHostFragment.getNavController(), intent);
            return;
        }
        // A share link tapped while Downloads is open. Not handed on to
        // BaseActivity.handleIntent, which would open it as a web page.
        if (isP2pDeepLink(intent)) {
            setIntent(intent);
            if (mActivityContentFrame != null) {
                NavHostFragment navHostFragment = mActivityContentFrame.getFragment();
                handleP2pDeepLink(navHostFragment.getNavController(), intent);
            }
            return;
        }
        super.onNewIntent(intent);
    }

    private static boolean isP2pDeepLink(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) {
            return false;
        }
        Uri d = intent.getData();
        if (d == null) {
            return false;
        }
        if (P2pShareController.DEEP_LINK_SCHEME.equals(d.getScheme())) {
            return true;
        }
        // Exactly /s: a startsWith would also take /settings and the like.
        return "https".equals(d.getScheme())
                && P2pShareController.HTTPS_LINK_PATH.equals(d.getPath());
    }

    /**
     * A share link, {@code https://firedown.app/s#<code>} or
     * {@code firedown://p2p/<code>}, opens the Receive screen with its offer.
     * The https form keeps the code in the fragment, which no server sees.
     */
    private void handleP2pDeepLink(NavController navController, Intent intent) {
        if (!isP2pDeepLink(intent)) {
            return;
        }
        Uri data = intent.getData();
        // Neutralize the intent so the onResume → BaseActivity.handleIntent pass
        // (cold start) doesn't ALSO route this ACTION_VIEW through the browser's
        // external-URI handler. getIntent() returns this same object.
        intent.setAction("");

        String code = P2pShareController.stripDeepLink(data.toString());
        if (!code.startsWith(P2pShareController.OFFER_PREFIX)
                && !code.startsWith(P2pShareController.OFFER_REF_PREFIX)) {
            // Also what an older version sends as a reply, which is not taken any more.
            Snackbar.make(findViewById(Window.ID_ANDROID_CONTENT), R.string.p2p_error_bad_code,
                    Snackbar.LENGTH_LONG).show();
            return;
        }
        Bundle args = new Bundle();
        args.putString(P2pReceiveFragment.ARG_OFFER_CODE, code);
        // Already on the Receive screen: hand it the link instead of stacking
        // a second copy, whose predecessor's teardown would decline the very
        // session the link starts (see P2pReceiveFragment.onArrival).
        P2pReceiveFragment showing = receiveScreenOnTop(navController);
        if (showing != null) {
            showing.onArrival(args);
        } else {
            navController.navigate(R.id.p2p_receive, args);
        }
    }

    /** The Receive screen when it is the current destination with a live view, else null. */
    @Nullable
    private P2pReceiveFragment receiveScreenOnTop(NavController navController) {
        NavDestination current = navController.getCurrentDestination();
        if (current == null || current.getId() != R.id.p2p_receive || mActivityContentFrame == null) {
            return null;
        }
        NavHostFragment navHostFragment = mActivityContentFrame.getFragment();
        Fragment top = navHostFragment.getChildFragmentManager().getPrimaryNavigationFragment();
        if (top instanceof P2pReceiveFragment receive && receive.getView() != null) {
            return receive;
        }
        return null;
    }


}
