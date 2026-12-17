package com.solarized.firedown.geckoview;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;

import java.util.function.Consumer;

/** Stand-in: PoTokenGenerator only constructs and hands it out (the pool's
 *  own tests are HiddenPlayerPoolTest). */
public final class HiddenPlayerSessions {
    HiddenPlayerSessions(GeckoRuntime runtime, Consumer<GeckoSession> registrar) {}
}
