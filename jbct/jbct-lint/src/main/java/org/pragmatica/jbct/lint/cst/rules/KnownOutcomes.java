package org.pragmatica.jbct.lint.cst.rules;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.peg.token.TokenArray;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// Answers for one file whether a statement that drops a Result or Promise can lose a failure, using the enabled
/// [Learned] reasons. Every question it cannot decide is answered with "it can".
final class KnownOutcomes {
    /// Calls behind which a failure has been reported; `fold` and `recover` turn it into a value instead.
    private static final Set<String> REPORTERS = Set.of("onFailure",
                                                        "onFailureRun",
                                                        "onResult",
                                                        "onResultRun",
                                                        "withFailure",
                                                        "withResult");

    private static final Set<String> KEEPS_OUTCOME = Set.of("onSuccess",
                                                            "onSuccessRun",
                                                            "withSuccess",
                                                            "map",
                                                            "mapToUnit",
                                                            "mapError",
                                                            "trace",
                                                            "async");

    private static final Set<String> VARIABLE_READS = Set.of("isFailure",
                                                             "fold",
                                                             "recover",
                                                             "onFailure",
                                                             "onFailureRun",
                                                             "onResult",
                                                             "onResultRun",
                                                             "withFailure",
                                                             "withResult");

    private static final Set<String> SUCCESSES = Set.of("success", "unitResult", "unitPromise");
    private static final Set<String> MONADS = Set.of("Result", "Promise");

    private final Cursor root;
    private final TokenArray tokens;
    private final Set<Learned> learned;

    private KnownOutcomes(Cursor root, Set<Learned> learned) {
        this.root = root;
        this.tokens = root.cst().tokens();
        this.learned = learned;
    }

    static KnownOutcomes knownOutcomes(Cursor root, Set<Learned> learned) {
        return new KnownOutcomes(root, learned);
    }

    boolean losesNothing(Cursor stmt) {
        if (learned.isEmpty()) {
            return false;
        }

        var first = stmt.firstTokenIdx();
        var last = lastBefore(CallChains.lastCodeToken(tokens, stmt.lastTokenIdx()));
        var calls = CallChains.topLevelCalls(tokens, first, last);

        if (calls.isEmpty() || calls.getLast().closeToken() != last) {
            return false;
        }

        return knows(Learned.CHAIN_HANDLER)
               && CstDiscardedResultRule.isHandled(calls)
               && !mapsToPromise(calls) || knows(Learned.SAME_VARIABLE) && readElsewhere(stmt, calls) || knows(Learned.NEVER_FAILS)
                                                                                                         && CallChains.is(tokens,
                                                                                                                          first,
                                                                                                                          "Option")
                                                                                                         && calls.size() == 1 || cannotFail(first,
                                                                                                                                            last,
                                                                                                                                            new HashSet<>());
    }

    /// Whether no member handed to the `allOf` whose brackets are given can fail unheard.
    boolean membersCannotFail(int open, int close) {
        if (!knows(Learned.SAME_FILE_CALLEE)) {
            return false;
        }

        var calls = CallChains.topLevelCalls(tokens, open + 1, close - 1);
        var mapper = calls.reversed().stream().dropWhile(call -> "toList".equals(call.name())).findFirst();

        return mapper.filter(call -> "map".equals(call.name()))
                     .filter(call -> functionCannotFail(CallChains.next(tokens,
                                                                        call.openToken()),
                                                        lastBefore(call.closeToken()),
                                                        new HashSet<>()))
                     .isPresent();
    }

    private boolean knows(Learned reason) {
        return learned.contains(reason);
    }

    /// `map(x -> y.async())` nests a second Promise: a handler behind it never sees that one's failure.
    private boolean mapsToPromise(List<CallChains.Call> calls) {
        return calls.stream()
                    .filter(call -> "map".equals(call.name()))
                    .map(call -> CallChains.topLevelCalls(tokens,
                                                          call.openToken() + 1,
                                                          call.closeToken() - 1))
                    .anyMatch(inner -> !inner.isEmpty() && "async".equals(inner.getLast().name()));
    }

    private boolean readElsewhere(Cursor stmt, List<CallChains.Call> calls) {
        var first = stmt.firstTokenIdx();
        var dot = CallChains.next(tokens, first);

        if (calls.size() != 1 || !CallChains.is(tokens, dot, ".") || CallChains.next(tokens, dot) != calls.getFirst()
                                                                                                          .nameToken()) {
            return false;
        }

        var variable = CallChains.textAt(tokens, first);

        return findAll(root, RuleKind.METHOD_DECL).stream()
                      .filter(method -> method.firstTokenIdx() <= first && first <= method.lastTokenIdx())
                      .reduce((outer, inner) -> inner.firstTokenIdx() >= outer.firstTokenIdx()
                                                ? inner
                                                : outer)
                      .filter(method -> IntStream.rangeClosed(method.firstTokenIdx(),
                                                              method.lastTokenIdx())
                                                 .filter(i -> i < first || i > stmt.lastTokenIdx())
                                                 .filter(i -> CallChains.is(tokens, i, variable))
                                                 .anyMatch(this::isRead))
                      .isPresent();
    }

    private boolean isRead(int variable) {
        var before = lastBefore(variable);
        var after = CallChains.next(tokens, variable);

        if (CallChains.is(tokens, before, ".")) {
            return false;
        }

        return CallChains.is(tokens, before, "return") || CallChains.is(tokens, after, "instanceof") || CallChains.is(tokens,
                                                                                                                      after,
                                                                                                                      ".") && VARIABLE_READS.contains(CallChains.textAt(tokens,
                                                                                                                                                                        CallChains.next(tokens,
                                                                                                                                                                                        after)));
    }

    /// Whether the expression between two code tokens yields a Result or Promise that cannot fail, or whose failure the
    /// called method has reported. `open` holds the methods being decided: a recursive call decides nothing.
    private boolean cannotFail(int first, int last, Set<String> open) {
        var question = topLevel(first, last, "?");

        if (question >= 0) {
            var colon = topLevel(question + 1, last, ":");

            return colon >= 0
                   && cannotFail(CallChains.next(tokens, question), lastBefore(colon), open)
                   && cannotFail(CallChains.next(tokens, colon), last, open);
        }

        var calls = CallChains.topLevelCalls(tokens, first, last);

        if (calls.isEmpty() || calls.getLast().closeToken() != last || mapsToPromise(calls)) {
            return false;
        }

        for (var call : calls.reversed()) {
            if (call == calls.getFirst()) {
                return isSafeSource(first, call, open);
            }

            if ("recover".equals(call.name())) {
                return true;
            }

            if ("fold".equals(call.name())) {
                return argumentsCannotFail(call, open);
            }

            if (!KEEPS_OUTCOME.contains(call.name()) && !REPORTERS.contains(call.name()) && !("flatMap".equals(call.name()) && argumentsCannotFail(call,
                                                                                                                                                   open))) {
                return false;
            }
        }

        return false;
    }

    private boolean isSafeSource(int first, CallChains.Call call, Set<String> open) {
        if (MONADS.contains(CallChains.textAt(tokens, first))) {
            return SUCCESSES.contains(call.name()) || "allOf".equals(call.name())
                                                      && knows(Learned.NEVER_FAILS)
                                                      && CallChains.is(tokens, first, "Promise");
        }

        var name = CallChains.is(tokens, first, "this")
                   ? CallChains.next(tokens, CallChains.next(tokens, first))
                   : first;

        return name == call.nameToken() && (SUCCESSES.contains(call.name()) || calleeCannotFail(call.name(), open));
    }

    private boolean argumentsCannotFail(CallChains.Call call, Set<String> open) {
        var from = CallChains.next(tokens, call.openToken());

        for (var comma = topLevel(from, call.closeToken() - 1, ","); comma >= 0; comma = topLevel(from,
                                                                                                  call.closeToken() - 1,
                                                                                                  ",")) {
            if (!functionCannotFail(from, lastBefore(comma), open)) {
                return false;
            }

            from = CallChains.next(tokens, comma);
        }

        return functionCannotFail(from, lastBefore(call.closeToken()), open);
    }

    private boolean functionCannotFail(int first, int last, Set<String> open) {
        var arrow = topLevel(first, last, "->");

        if (arrow >= 0) {
            return cannotFail(CallChains.next(tokens, arrow), last, open);
        }

        var colons = topLevel(first, last, "::");

        return colons >= 0
               && (CallChains.is(tokens, first, "this") && calleeCannotFail(CallChains.textAt(tokens, last), open) || MONADS.contains(CallChains.textAt(tokens,
                                                                                                                                                        first)) && CallChains.is(tokens,
                                                                                                                                                                                 last,
                                                                                                                                                                                 "success"));
    }

    /// Every overload in the file must be safe: the argument types are not known here.
    private boolean calleeCannotFail(String name, Set<String> open) {
        if (!knows(Learned.SAME_FILE_CALLEE) || !open.add(name)) {
            return false;
        }

        var methods = findAll(root, RuleKind.METHOD_DECL).stream().filter(method -> isNamed(method, name)).toList();
        var safe = !methods.isEmpty() && methods.stream().allMatch(method -> bodyCannotFail(method, open));

        open.remove(name);

        return safe;
    }

    private boolean isNamed(Cursor method, String name) {
        return childByRule(method, RuleKind.TYPE).map(type -> CallChains.next(tokens,
                                                                              CallChains.lastCodeToken(tokens,
                                                                                                       type.lastTokenIdx())))
                          .filter(token -> CallChains.is(tokens, token, name))
                          .isPresent();
    }

    private boolean bodyCannotFail(Cursor method, Set<String> open) {
        var end = CallChains.lastCodeToken(tokens, method.lastTokenIdx());
        var returns = 0;

        for (var i = method.firstTokenIdx(); i <= end; i++) {
            if (CallChains.is(tokens, i, "->") && CallChains.is(tokens, CallChains.next(tokens, i), "{")) {
                i = CallChains.closing(tokens, CallChains.next(tokens, i), end);
            } else if (CallChains.is(tokens, i, "return")) {
                returns++;
                if (!returnIsSafe(CallChains.next(tokens, i), end, open)) {
                    return false;
                }
            }
        }

        return returns > 0;
    }

    private boolean returnIsSafe(int first, int end, Set<String> open) {
        var last = lastBefore(topLevel(first, end, ";"));

        return cannotFail(first, last, open) || reports(CallChains.topLevelCalls(tokens, first, last), last);
    }

    /// The last step that can fail is followed by a call that hears the failure.
    private boolean reports(List<CallChains.Call> calls, int last) {
        return ! calls.isEmpty()
               && calls.getLast()
                       .closeToken() == last
               && !mapsToPromise(calls)
               && calls.reversed()
                       .stream()
                       .map(CallChains.Call::name)
                       .dropWhile(KEEPS_OUTCOME::contains)
                       .findFirst()
                       .filter(REPORTERS::contains)
                       .isPresent();
    }

    /// The first token with this text outside every bracket, or -1.
    private int topLevel(int first, int last, String text) {
        for (var i = first; i <= last; i++) {
            if (CallChains.is(tokens, i, text)) {
                return i;
            }

            if (CallChains.isOpen(tokens, i)) {
                i = CallChains.closing(tokens, i, last);
            }
        }

        return -1;
    }

    private int lastBefore(int index) {
        return index <= 0
               ? 0
               : CallChains.lastCodeToken(tokens, index - 1);
    }
}
