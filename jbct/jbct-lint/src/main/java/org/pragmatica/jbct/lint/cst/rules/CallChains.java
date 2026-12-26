package org.pragmatica.jbct.lint.cst.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.pragmatica.peg.token.TokenArray;


/// Reads a statement's own calls and its `// FER: <reason>` comment from the tokens of the syntax tree, so a bracket, a
/// literal or a comment inside an argument cannot mislead it.
final class CallChains {
    private static final Pattern FER_REASON = Pattern.compile("\\bFER:\\s*\\w");
    private static final Set<String> COMPARISONS = Set.of("==", "!=", "<=", ">=");

    private CallChains() {}

    /// One call: the tokens of its name and of its two brackets.
    record Call(String name, int nameToken, int openToken, int closeToken) {
        static Call call(String name, int nameToken, int openToken, int closeToken) {
            return new Call(name, nameToken, openToken, closeToken);
        }
    }

    /// The calls outside every bracket between two tokens, in source order.
    static List<Call> topLevelCalls(TokenArray tokens, int first, int last) {
        var calls = new ArrayList<Call>();
        var previous = -1;

        for (var i = first; i <= last; i++) {
            if (tokens.isTrivia(i)) {
                continue;
            }

            if (!isOpen(tokens, i)) {
                previous = i;
                continue;
            }

            var close = closing(tokens, i, last);

            if (is(tokens, i, "(") && previous >= 0 && isName(tokens, previous)) {
                calls.add(Call.call(textAt(tokens, previous), previous, i, close));
            }

            i = close;
            previous = close;
        }

        return calls;
    }

    /// Whether an assignment operator stands outside every bracket.
    static boolean assigns(TokenArray tokens, int first, int last) {
        for (var i = first; i <= last; i++) {
            if (isOpen(tokens, i)) {
                i = closing(tokens, i, last);
                continue;
            }

            var token = textAt(tokens, i);

            if (!tokens.isTrivia(i) && token.endsWith("=") && !COMPARISONS.contains(token)) {
                return true;
            }
        }

        return false;
    }

    /// Whether a `// FER: <reason>` comment belongs to the statement: on the lines above it, inside it but not inside a
    /// nested block, or behind it on its last line. A comment behind the previous statement belongs to that one.
    static boolean hasReason(TokenArray tokens, int first, int last) {
        return reasonAbove(tokens, first) || reasonInside(tokens, first, last) || reasonBehind(tokens, last);
    }

    static boolean is(TokenArray tokens, int index, String text) {
        return ! tokens.isTrivia(index) && textAt(tokens, index).equals(text);
    }

    static String textAt(TokenArray tokens, int index) {
        return tokens.textAt(index)
                     .toString();
    }

    /// The first code token after `index`, or the token count.
    static int next(TokenArray tokens, int index) {
        var i = index + 1;

        while (i < tokens.count() && tokens.isTrivia(i)) {
            i++;
        }

        return i;
    }

    /// The last code token at or before `last`: a node's token range can reach into the trivia behind it.
    static int lastCodeToken(TokenArray tokens, int last) {
        var i = last;

        while (i > 0 && tokens.isTrivia(i)) {
            i--;
        }

        return i;
    }

    /// The bracket that closes the one at `open`, or `last` when none does.
    static int closing(TokenArray tokens, int open, int last) {
        var depth = 0;

        for (var i = open; i <= last; i++) {
            if (isOpen(tokens, i)) {
                depth++;
            } else if (isClose(tokens, i) && --depth == 0) {
                return i;
            }
        }

        return last;
    }

    private static boolean reasonAbove(TokenArray tokens, int first) {
        var start = first;

        while (start > 0 && tokens.isTrivia(start - 1)) {
            start--;
        }

        var ownLine = start == 0;

        for (var i = start; i < first; i++) {
            ownLine = ownLine || textAt(tokens, i).contains("\n");
            if (ownLine && isReason(tokens, i)) {
                return true;
            }
        }

        return false;
    }

    private static boolean reasonInside(TokenArray tokens, int first, int last) {
        for (var i = first; i <= last; i++) {
            if (is(tokens, i, "{")) {
                i = closing(tokens, i, last);
            } else if (isReason(tokens, i)) {
                return true;
            }
        }

        return false;
    }

    private static boolean reasonBehind(TokenArray tokens, int last) {
        for (var i = last + 1; i < tokens.count() && tokens.isTrivia(i); i++) {
            if (isReason(tokens, i)) {
                return true;
            }

            if (textAt(tokens, i).contains("\n")) {
                return false;
            }
        }

        return false;
    }

    private static boolean isReason(TokenArray tokens, int index) {
        return tokens.isTrivia(index) && FER_REASON.matcher(tokens.textAt(index)).find();
    }

    private static boolean isName(TokenArray tokens, int index) {
        return Character.isJavaIdentifierStart(tokens.textAt(index).charAt(0));
    }

    private static boolean isOpen(TokenArray tokens, int index) {
        return is(tokens, index, "(") || is(tokens, index, "[") || is(tokens, index, "{");
    }

    private static boolean isClose(TokenArray tokens, int index) {
        return is(tokens, index, ")") || is(tokens, index, "]") || is(tokens, index, "}");
    }
}
