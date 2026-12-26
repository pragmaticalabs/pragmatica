package org.pragmatica.jbct.lint.cst;

/// The finished files of one run, said on stderr after every [#EVERY]th, so a long run is not taken for a hung one
/// (#4336). Stdout carries none of it.
///
/// **Thread Safety:** counting and printing are one step under the lock, so the printed numbers only grow, whichever
/// thread finishes a file.
final class RunProgress {
    private static final int EVERY = 500;

    private final int total;
    private int done;

    private RunProgress(int total) {
        this.total = total;
    }

    static RunProgress runProgress(int total) {
        return new RunProgress(total);
    }

    /// Count one finished file and hand its result on.
    synchronized <T> T finished(T result) {
        done++;
        if (done % EVERY == 0) {
            System.err.println("jbct: " + done + "/" + total + " files");
        }

        return result;
    }
}
