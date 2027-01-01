package com.solarized.firedown.hls;

/**
 * The tag on every request the Java engine makes ({@link HttpReader}, the
 * downloader, DASH live). The engine answers a 429 or 503 itself, per server
 * ({@link HostGate}, {@link Patience}); the app client's RateLimitInterceptor
 * would sleep through it inside the call (up to three times 30 s), holding the
 * server's slot and the capture probe's deadline, so it lets these through.
 */
public final class EngineRequest {

    public static final EngineRequest INSTANCE = new EngineRequest();

    private EngineRequest() {}
}
