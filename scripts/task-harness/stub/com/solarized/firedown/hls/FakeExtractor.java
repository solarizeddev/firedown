package com.solarized.firedown.hls;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** The script and the record of the harness's {@link AudioExtractor}. */
public final class FakeExtractor {

    private FakeExtractor() {}

    public static final class Config {
        public volatile int steps = 8;
        public volatile long stepMs = 5;
        public volatile AudioExtractor.Kind kind = AudioExtractor.Kind.M4A;
        /** Refused(reason) from open(): 0 none, else NO_AUDIO / UNSUPPORTED. */
        public volatile int refuseAtOpen = 0;
        /** Refused(UNSUPPORTED) at this step of extract (a codec met mid-file). */
        public volatile int refuseAtStep = -1;
        /** An IOException at this step of extract: before any sample a plain
         *  one (output deleted), after one a CutShort (output kept). */
        public volatile int failAtStep = -1;
        public volatile String failMessage = "read failed: EIO (I/O error)";
        /** A track that holds no samples: extract() throws Refused(NO_AUDIO)
         *  and deletes the output, as the real one does. */
        public volatile boolean emptyTrack = false;
        /** An IOException with this message from open() / the constructor. */
        public volatile String openFailure;
        public volatile String constructorFailure;
        /** Runs inside the constructor, before the task can store the object. */
        public volatile Runnable onInit;
        /** Runs inside open(), after the task stored the object in its field. */
        public volatile Runnable onOpen;

        public void reset() {
            steps = 8; stepMs = 5; kind = AudioExtractor.Kind.M4A; refuseAtOpen = 0; refuseAtStep = -1;
            emptyTrack = false; failAtStep = -1; failMessage = "read failed: EIO (I/O error)"; openFailure = null;
            constructorFailure = null; onInit = null; onOpen = null;
        }
    }

    public static final Config CFG = new Config();

    public static final class State {
        public final String constructThread;
        public volatile byte[] inBytes;
        public volatile String out, scratch, extractThread;
        public volatile Map<String, String> tags;
        public volatile int openCalls, extractCalls, stopCalls, closeCalls, stopAfterClose, stepsDone;
        public volatile boolean closed, completed, cutShort, sawStop;

        State(String constructThread) { this.constructThread = constructThread; }

        @Override public String toString() {
            return "extractor{open=" + openCalls + ", extract=" + extractCalls + ", steps=" + stepsDone
                    + ", completed=" + completed + ", cutShort=" + cutShort + ", stop=" + stopCalls
                    + ", sawStop=" + sawStop + ", close=" + closeCalls + "}";
        }
    }

    public static final List<State> ALL = Collections.synchronizedList(new ArrayList<>());

    public static List<State> since(int index) {
        synchronized (ALL) { return new ArrayList<>(ALL.subList(Math.min(index, ALL.size()), ALL.size())); }
    }
}
