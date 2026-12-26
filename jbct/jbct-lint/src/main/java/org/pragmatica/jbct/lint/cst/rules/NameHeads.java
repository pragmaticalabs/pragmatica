package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.LineIndex;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// Every place of a compilation unit where a name starts, read from the code tokens rather than from node kinds, so no
/// syntax position can be left out: each identifier that is not a member name (after `.` or `::`), with the dotted name
/// running from it. Comments and literals are not identifiers, and the names of the import and package declarations are
/// left out.
sealed interface NameHeads permits NameHeads.unused {
    record unused() implements NameHeads {}

    /// A name: its first identifier, the dotted name from there, its place, and whether an argument list follows the
    /// first identifier.
    record NameHead(String first, String dotted, int offset, int line, int column, boolean called) {
        static NameHead nameHead(String first, String dotted, int offset, int line, int column, boolean called) {
            return new NameHead(first, dotted, offset, line, column, called);
        }
    }

    static List<NameHead> nameHeads(Cursor root, String source) {
        var code = Code.code(root);
        var declarations = declarationNames(root);
        var lines = new LineIndex(source);

        return IntStream.range(0,
                               code.size())
                        .filter(code::isHead)
                        .filter(index -> declarations.stream()
                                                     .noneMatch(node -> covers(node,
                                                                               code.offset(index))))
                        .mapToObj(index -> NameHead.nameHead(code.text(index),
                                                             code.dotted(index),
                                                             code.offset(index),
                                                             lines.lineAt(code.offset(index)),
                                                             lines.columnAt(code.offset(index)),
                                                             code.is(index + 1,
                                                                     "(")))
                        .toList();
    }

    /// The import declarations, and the name (not the annotations) of the package declaration.
    private static List<Cursor> declarationNames(Cursor root) {
        var imports = findAll(root, RuleKind.IMPORT_DECL).stream();
        var packages = findAll(root, RuleKind.PACKAGE_DECL).stream()
                              .flatMap(declaration -> childrenByRule(declaration, RuleKind.QUALIFIED_NAME).stream());

        return Stream.concat(imports, packages).toList();
    }

    private static boolean covers(Cursor node, int offset) {
        return offset >= node.spanStart() && offset < node.spanEnd();
    }

    /// The code tokens of a file: comments and whitespace removed.
    record Code(List<Token> tokens) {
        record Token(String text, int offset) {
            static Token token(String text, int offset) {
                return new Token(text, offset);
            }
        }

        static Code code(Cursor root) {
            var all = root.cst().tokens();

            return new Code(IntStream.range(0,
                                            all.count())
                                     .filter(index -> !all.isTrivia(index))
                                     .mapToObj(index -> Token.token(all.textAt(index).toString(),
                                                                    all.startAt(index)))
                                     .toList());
        }

        int size() {
            return tokens.size();
        }

        String text(int index) {
            return tokens.get(index)
                         .text();
        }

        int offset(int index) {
            return tokens.get(index)
                         .offset();
        }

        boolean is(int index, String text) {
            return index >= 0
                   && index < size()
                   && text(index).equals(text);
        }

        /// The index of the first token at or after `offset`.
        int indexAt(int offset) {
            return IntStream.range(0,
                                   size())
                            .filter(index -> offset(index) >= offset)
                            .findFirst()
                            .orElse(size());
        }

        boolean isName(int index) {
            return index >= 0
                   && index < size()
                   && Character.isJavaIdentifierStart(text(index).charAt(0));
        }

        /// An identifier that starts a name.
        boolean isHead(int index) {
            return isName(index)
                   && !is(index - 1, ".")
                   && !isAccess(index - 1)
                   && !(is(index - 1, ">") && isAccess(beforeTypeArguments(index - 2, 1)));
        }

        /// Whether a member access ends at `index`.
        private boolean isAccess(int index) {
            return is(index, ".") || is(index, "::") || is(index, ":") && is(index - 1, ":");
        }

        /// The token before the `<` that opens the type arguments still `depth` deep at `index`, read backwards.
        int beforeTypeArguments(int index, int depth) {
            return depth == 0 || index < 0
                   ? index
                   : beforeTypeArguments(index - 1, depth + angleChange(index));
        }

        private int angleChange(int index) {
            return switch (text(index)) {
                case ">" -> 1;
                case ">>" -> 2;
                case ">>>" -> 3;
                case "<" -> - 1;
                default -> 0;
            };
        }

        /// The dotted name from `index`, the type annotations between its segments left out.
        String dotted(int index) {
            var next = is(index + 1, ".")
                       ? afterAnnotations(index + 2)
                       : size();

            return isName(next)
                   ? text(index) + "." + dotted(next)
                   : text(index);
        }

        private int afterAnnotations(int index) {
            return is(index, "@")
                   ? afterAnnotations(afterArguments(afterName(index + 1)))
                   : index;
        }

        private int afterName(int index) {
            return is(index + 1, ".")
                   ? afterName(index + 2)
                   : index + 1;
        }

        private int afterArguments(int index) {
            return is(index, "(")
                   ? afterClosing(index + 1, 1)
                   : index;
        }

        private int afterClosing(int index, int depth) {
            return depth == 0 || index >= size()
                   ? index
                   : afterClosing(index + 1, depth + depthChange(index));
        }

        private int depthChange(int index) {
            return switch (text(index)) {
                case "(" -> 1;
                case ")" -> - 1;
                default -> 0;
            };
        }
    }
}
