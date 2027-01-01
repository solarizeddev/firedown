package com.solarized.firedown.hls;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Runs work that must not see the calling thread's interrupts on a thread of
 * its own, and waits for it. Media3's extractor input throws
 * InterruptedIOException on an interrupted thread, and the download engine
 * interrupts a download's thread for a Finish and for the system timeout,
 * which both want the file: a SABR download's file check and repair run after
 * the bytes are in, where such an interrupt would read as a broken file.
 * A Delete stops the work through its own stop() instead.
 */
public final class Uninterruptible {

    private Uninterruptible() {}

    /**
     * The work's result, or {@code onFailure} when it threw. The calling
     * thread's interrupts while it waits are swallowed: the caller asked for
     * the work to finish.
     */
    public static <T> T run(String name, Callable<T> work, T onFailure) {
        FutureTask<T> task = new FutureTask<>(work);
        Thread t = new Thread(task, name);
        t.start();
        while (true) {
            try {
                return task.get();
            } catch (InterruptedException e) {
                // A Finish or the timeout: wait on.
            } catch (ExecutionException e) {
                return onFailure;
            }
        }
    }
}
