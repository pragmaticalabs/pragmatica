package org.pragmatica.jbct.lint.cst;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.utils.Causes;


/// Failures of a [LintRun] itself, as opposed to a finding about a file (#2525): the run was asked for something its
/// plan cannot answer.
public sealed interface LintRunError extends Cause {
    /// A run asked to act on fewer than one file at a time; `flag` is the option that carried the number.
    record ThreadsBelowOne(String flag, int count, String message) implements LintRunError {
        static final Fn2<ThreadsBelowOne, String, Integer> FACTORY = Causes.forTwoValues("%s must be at least 1, not %d",
                                                                                          ThreadsBelowOne::new);

        static ThreadsBelowOne threadsBelowOne(String flag, int count) {
            return FACTORY.apply(flag, count);
        }
    }

    /// Failures that name no value: a second [LintRun#perform], when the run's result was already handed out.
    enum General implements LintRunError {
        RUN_FINISHED("The lint run is already finished: build a new run for another pass"),
        FORMAT_ACTION_REQUIRED("The format command needs a format action: CHECK, DRY_RUN or WRITE, not NONE");
        private final String message;
        General(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }
}
