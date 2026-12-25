package org.pragmatica.jbct.lint.cst.rules;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// Which declared types are data rather than something a step is called on (#2527): primitives, arrays, the JDK value
/// types, and the containers (`Option` included). A simple name the file declares, or imports from outside the JDK and
/// Pragmatica's `lang`, is a project's own type and is not one of them. The JDK types listed by package count only where
/// the file imports them (single or on demand) or writes them qualified, so a project type of the same package with such
/// a name, `Queue` say, stays a dependency.
record ValueTypes(Set<String> foreign, Set<String> imported) {
    private static final String ON_DEMAND = ".*";

    private static final Set<String> NAMES = Set.of("boolean",
                                                    "byte",
                                                    "short",
                                                    "char",
                                                    "int",
                                                    "long",
                                                    "float",
                                                    "double",
                                                    "Boolean",
                                                    "Byte",
                                                    "Short",
                                                    "Character",
                                                    "Integer",
                                                    "Long",
                                                    "Float",
                                                    "Double",
                                                    "Number",
                                                    "BigDecimal",
                                                    "BigInteger",
                                                    "String",
                                                    "CharSequence",
                                                    "UUID",
                                                    "URI",
                                                    "URL",
                                                    "Path",
                                                    "Locale",
                                                    "Currency",
                                                    "Instant",
                                                    "Duration",
                                                    "Period",
                                                    "LocalDate",
                                                    "LocalDateTime",
                                                    "LocalTime",
                                                    "OffsetDateTime",
                                                    "ZonedDateTime",
                                                    "ZoneId",
                                                    "ZoneOffset",
                                                    "Collection",
                                                    "List",
                                                    "Set",
                                                    "Map",
                                                    "Optional",
                                                    "Option");

    private static final Map<String, String> PACKAGE_NAMES = Map.ofEntries(Map.entry("java.io", "File"),
                                                                           Map.entry("java.math",
                                                                                     "MathContext RoundingMode"),
                                                                           Map.entry("java.net",
                                                                                     "HttpCookie Inet4Address Inet6Address InetAddress InetSocketAddress InterfaceAddress "
                                                                                    + "PasswordAuthentication ProtocolFamily Proxy SocketAddress SocketOption StandardProtocolFamily "
                                                                                    + "UnixDomainSocketAddress"),
                                                                           Map.entry("java.net.http",
                                                                                     "HttpHeaders HttpRequest HttpResponse"),
                                                                           Map.entry("java.nio.charset", "Charset"),
                                                                           Map.entry("java.nio.file",
                                                                                     "FileVisitOption FileVisitResult LinkOption StandardCopyOption StandardOpenOption"),
                                                                           Map.entry("java.nio.file.attribute",
                                                                                     "AclEntry AclEntryFlag AclEntryPermission AclEntryType BasicFileAttributes DosFileAttributes "
                                                                                    + "FileAttribute FileTime GroupPrincipal PosixFileAttributes PosixFilePermission UserPrincipal"),
                                                                           Map.entry("java.sql",
                                                                                     "ClientInfoStatus Date DriverPropertyInfo JDBCType PseudoColumnUsage RowId RowIdLifetime SQLType "
                                                                                    + "Time Timestamp"),
                                                                           Map.entry("java.time",
                                                                                     "DayOfWeek Month MonthDay OffsetTime Year YearMonth"),
                                                                           Map.entry("java.time.chrono",
                                                                                     "HijrahDate JapaneseDate MinguoDate ThaiBuddhistDate"),
                                                                           Map.entry("java.time.format",
                                                                                     "DateTimeFormatter DecimalStyle FormatStyle ResolverStyle SignStyle TextStyle"),
                                                                           Map.entry("java.time.temporal",
                                                                                     "ChronoField ChronoUnit ValueRange WeekFields"),
                                                                           Map.entry("java.time.zone",
                                                                                     "ZoneOffsetTransition ZoneOffsetTransitionRule ZoneRules"),
                                                                           Map.entry("java.util",
                                                                                     "ArrayDeque ArrayList BitSet Calendar Date Deque DoubleSummaryStatistics EnumMap EnumSet "
                                                                                    + "GregorianCalendar HashMap HashSet Hashtable HexFormat IdentityHashMap IntSummaryStatistics "
                                                                                    + "LinkedHashMap LinkedHashSet LinkedList LongSummaryStatistics NavigableMap NavigableSet "
                                                                                    + "OptionalDouble OptionalInt OptionalLong PriorityQueue Properties Queue ResourceBundle "
                                                                                    + "SequencedCollection SequencedMap SequencedSet SimpleTimeZone SortedMap SortedSet Stack "
                                                                                    + "StringJoiner TimeZone TreeMap TreeSet Vector WeakHashMap"),
                                                                           Map.entry("java.util.concurrent",
                                                                                     "ConcurrentHashMap ConcurrentMap CopyOnWriteArrayList CopyOnWriteArraySet TimeUnit"),
                                                                           Map.entry("java.util.concurrent.atomic",
                                                                                     "AtomicBoolean AtomicInteger AtomicLong AtomicReference"),
                                                                           Map.entry("java.util.regex", "Pattern"));

    private static final Set<String> QUALIFIED = PACKAGE_NAMES.entrySet()
                                                              .stream()
                                                              .flatMap(entry -> Stream.of(entry.getValue().split(" ")).map(name -> entry.getKey()
                                                                                                                                  + "." + name))
                                                              .collect(Collectors.toSet());

    static ValueTypes valueTypes(Cursor root) {
        var imports = findAll(root, RuleKind.IMPORT_DECL).stream()
                             .map(node -> ArchSupport.importBody(text(node)))
                             .toList();
        var foreign = imports.stream()
                             .filter(name -> !name.startsWith("java.") && !name.startsWith("org.pragmatica.lang."))
                             .map(ValueTypes::simpleName);
        var declared = ImportedNames.typesOf(root).stream();
        var imported = imports.stream().flatMap(ValueTypes::listedBy).map(ValueTypes::simpleName);

        return new ValueTypes(Stream.concat(foreign, declared).collect(Collectors.toSet()),
                              imported.collect(Collectors.toSet()));
    }

    /// The listed types an import brings in.
    private static Stream<String> listedBy(String imported) {
        return imported.endsWith(ON_DEMAND)
               ? QUALIFIED.stream().filter(name -> imported.equals(name.substring(0, name.lastIndexOf('.')) + ON_DEMAND))
               : Stream.of(imported).filter(QUALIFIED::contains);
    }

    /// Whether the declaration (a record component, a parameter, a field member) has a data type.
    boolean isDeclaredValue(Cursor declaration) {
        return findFirst(declaration, RuleKind.TYPE).filter(this::isValue)
                        .isPresent();
    }

    private boolean isValue(Cursor type) {
        var written = tokenText(type);
        var head = ArchSupport.typeHead(written);
        var simple = simpleName(head);

        return written.endsWith("]") || (head.equals(simple)
                                         ? isValueName(simple)
                                         : QUALIFIED.contains(head) || head.startsWith("java.") && NAMES.contains(simple));
    }

    private boolean isValueName(String simple) {
        return ! foreign.contains(simple) && (NAMES.contains(simple) || imported.contains(simple));
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }
}
