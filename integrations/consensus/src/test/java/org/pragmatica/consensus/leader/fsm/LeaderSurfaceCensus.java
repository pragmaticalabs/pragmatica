package org.pragmatica.consensus.leader.fsm;

import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/// rv-3846r6: memo r6 §B implemented as written (mode "literal"), plus a "sam" mode (callback rule only for
/// single-abstract-method interfaces, class type variables substituted by the actual arguments).
/// memo r6.2 (F1, F2): every accessible class in the space that is neither an interface nor a record must be final;
/// protected members are walked beside public ones; a raw use of a generic type is followed through its erasure.
/// args: <mode> <classes-dir> <package> [allow-list comma names]
public final class LeaderSurfaceCensus {
    static final String[] HANDLES = {"org.pragmatica.statemachine.Fsm", "org.pragmatica.statemachine.Fsm$Entered",
        "org.pragmatica.statemachine.FsmState", "org.pragmatica.statemachine.FsmObserver",
        "org.pragmatica.statemachine.TransitionRequest", "org.pragmatica.lang.utils.OwnerLifetime"};
    final boolean sam;
    final boolean fi;
    final Set<Class<?>> space = new LinkedHashSet<>();
    final Set<Class<?>> forbidden = new LinkedHashSet<>();
    final Map<String, Set<String>> hits = new TreeMap<>();
    final Map<Class<?>, Boolean> classHit = new HashMap<>();

    LeaderSurfaceCensus(boolean sam, boolean fi) { this.sam = sam; this.fi = fi; }

    static boolean accessible(Class<?> c) {
        for (var k = c; k != null; k = k.getEnclosingClass()) {
            if (!Modifier.isPublic(k.getModifiers()) || k.isAnonymousClass() || k.isLocalClass()) return false;
        }
        return true;
    }

    public static void main(String[] a) throws Exception {
        var census = new LeaderSurfaceCensus(!a[0].equals("literal"), a[0].equals("fi"));
        var dir = Paths.get(a[1], a[2].replace('.', '/'));
        List<String> names;
        try (var s = Files.list(dir)) {
            names = s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".class")).sorted().toList();
        }
        System.out.println("search space: " + dir + " class files=" + names.size());
        if (names.isEmpty()) throw new IllegalStateException("empty search space");
        var loader = LeaderSurfaceCensus.class.getClassLoader();
        for (var n : names) {
            var c = Class.forName(a[2] + "." + n.substring(0, n.length() - 6), false, loader);
            if (!Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI()).equals(Paths.get(a[1]).toAbsolutePath().normalize()))
                throw new IllegalStateException("loaded from elsewhere: " + c + " " + c.getProtectionDomain().getCodeSource().getLocation());
            census.space.add(c);
        }
        for (var c : census.space) if (!accessible(c)) census.forbidden.add(c);
        for (var h : HANDLES) census.forbidden.add(Class.forName(h, false, loader));
        System.out.println("forbidden F=" + census.forbidden.size() + " (in space " + (census.forbidden.size() - HANDLES.length) + ")");
        var publicTop = census.space.stream().filter(c -> c.getEnclosingClass() == null && accessible(c))
                                .map(Class::getSimpleName).sorted().toList();
        System.out.println("public top-level types (" + publicTop.size() + "): " + publicTop);
        for (var c : census.space) if (accessible(c) && !c.isInterface() && !c.isRecord() && !Modifier.isFinal(c.getModifiers())) census.hits.computeIfAbsent(c.getSimpleName() + " (class)", _ -> new TreeSet<>()).add("not final: subclassable from outside"); // CHECK-FINAL
        for (var c : census.space) if (accessible(c)) census.walk(c, c.getName(), new HashSet<>());
        census.hits.forEach((pos, why) -> System.out.println("HIT " + pos + "  <- " + why.stream().limit(3).collect(Collectors.joining("; "))
                                                                + (why.size() > 3 ? " (+" + (why.size() - 3) + ")" : "")));
        System.out.println("hit positions=" + census.hits.size());
        boolean allowOk = true;
        if (a.length > 3) {
            var allow = Arrays.stream(a[3].split(",")).sorted().toList();
            allowOk = allow.equals(publicTop);
            System.out.println("allow-list equal: " + allowOk + (allowOk ? "" : " expected " + allow));
        }
        System.out.println(census.hits.isEmpty() && allowOk ? "CENSUS GREEN" : "CENSUS RED");
        System.exit(census.hits.isEmpty() && allowOk ? 0 : 1);
    }

    /// Walk C's output positions; returns true iff any position of C hits.
    boolean walk(Class<?> c, String root, Set<Class<?>> stack) {
        if (!stack.add(c)) return false;
        boolean any = false;
        for (var m : methods(c)) {
            if (m.isBridge() || m.isSynthetic()) continue;
            var decl = m.getDeclaringClass();
            if (decl == Object.class || decl == Record.class || decl == Enum.class) continue;
            if (decl != c && !space.contains(decl)) continue;
            var pos = c.getSimpleName() + "#" + m.getName() + Arrays.stream(m.getParameterTypes()).map(Class::getSimpleName).collect(Collectors.joining(",", "(", ")"));
            if (c.isRecord() && m.getParameterCount() == 0 && Arrays.stream(c.getRecordComponents()).anyMatch(r -> r.getName().equals(m.getName())))
                pos = c.getSimpleName() + "." + m.getName() + " (component)";
            any |= reach(m.getGenericReturnType(), pos + " return", Map.of(), stack, new HashSet<>());
            for (var p : m.getGenericParameterTypes()) any |= param(p, pos + " param", stack);
        }
        for (var k : constructors(c))
            for (var p : k.getGenericParameterTypes()) any |= param(p, c.getSimpleName() + "#<init> param", stack);
        for (var f : fields(c)) {
            if (f.getDeclaringClass() != c && !space.contains(f.getDeclaringClass())) continue;
            any |= reach(f.getGenericType(), c.getSimpleName() + "." + f.getName() + " field", Map.of(), stack, new HashSet<>());
        }
        if (c.isRecord())
            for (var r : c.getRecordComponents()) any |= reach(r.getGenericType(), c.getSimpleName() + "." + r.getName() + " (component)", Map.of(), stack, new HashSet<>());
        stack.remove(c);
        return any;
    }

    boolean param(Type p, String pos, Set<Class<?>> stack) {
        boolean any = false;
        for (var arg : typeArgs(p)) any |= reach(arg, pos + " type-arg", Map.of(), stack, new HashSet<>());
        var e = erase(p);
        if (e != null && e.isInterface()) {
            var abs = Arrays.stream(e.getMethods()).filter(m -> Modifier.isAbstract(m.getModifiers())).toList();
            if (sam && abs.size() != 1) return any;
            if (fi && !e.isAnnotationPresent(FunctionalInterface.class)) return any;
            Map<TypeVariable<?>, Type> bind = new HashMap<>();
            if (sam && p instanceof ParameterizedType pt) {
                var vars = e.getTypeParameters();
                for (int i = 0; i < vars.length; i++) bind.put(vars[i], pt.getActualTypeArguments()[i]);
            }
            for (var am : abs)
                for (var gp : am.getGenericParameterTypes())
                    any |= reach(gp, pos + " callback " + e.getSimpleName() + "." + am.getName(), bind, stack, new HashSet<>());
        }
        return any;
    }

    boolean reach(Type t, String pos, Map<TypeVariable<?>, Type> bind, Set<Class<?>> stack, Set<Type> seen) {
        if (t instanceof TypeVariable<?> tv && bind.containsKey(tv)) t = bind.get(tv);
        if (!seen.add(t)) return false;
        boolean any = false;
        var e = erase(t);
        if (e != null && !e.isPrimitive() && !e.isArray()) {
            for (var f : forbidden) {
                if (e.isAssignableFrom(f) || f.isAssignableFrom(e)) {
                    hits.computeIfAbsent(pos, _ -> new TreeSet<>()).add(t.getTypeName() + " ~ " + f.getSimpleName());
                    any = true;
                }
            }
            if (accessible(e) && space.contains(e)) {
                boolean inner = classHit.containsKey(e) ? classHit.get(e) : walkMemo(e, stack);
                if (inner) { hits.computeIfAbsent(pos, _ -> new TreeSet<>()).add("via public " + e.getSimpleName()); any = true; }
            }
        }
        switch (t) {
            case ParameterizedType pt -> { for (var x : typeArgs(pt)) any |= reach(x, pos, bind, stack, seen); }
            case Class<?> k when !k.isArray() -> { for (var x : typeArgs(k)) any |= reach(x, pos, bind, stack, seen); }
            case WildcardType w -> { for (var x : w.getUpperBounds()) any |= reach(x, pos, bind, stack, seen);
                                     for (var x : w.getLowerBounds()) any |= reach(x, pos, bind, stack, seen); }
            case TypeVariable<?> v -> { for (var x : v.getBounds()) any |= reach(x, pos, bind, stack, seen); }
            case GenericArrayType g -> any |= reach(g.getGenericComponentType(), pos, bind, stack, seen);
            case Class<?> k when k.isArray() -> any |= reach(k.getComponentType(), pos, bind, stack, seen);
            default -> {}
        }
        return any;
    }

    boolean walkMemo(Class<?> e, Set<Class<?>> stack) {
        if (stack.contains(e)) return false;
        var saved = new TreeMap<>(hits);
        boolean r = walk(e, e.getName(), stack);
        // keep the class's own hits too (it is also walked as its own root)
        classHit.put(e, r);
        return r;
    }

    /// Public members, plus protected members declared by C or by an in-space superclass (reachable from a foreign subclass).
    List<Method> methods(Class<?> c) {
        var out = new ArrayList<>(Arrays.asList(c.getMethods()));
        for (var k = c; k != null && (k == c || space.contains(k)); k = k.getSuperclass()) for (var m : k.getDeclaredMethods()) if (Modifier.isProtected(m.getModifiers())) out.add(m); // CHECK-PROTECTED
        return out;
    }

    List<Constructor<?>> constructors(Class<?> c) {
        var out = new ArrayList<Constructor<?>>(Arrays.asList(c.getConstructors()));
        for (var k : c.getDeclaredConstructors()) if (Modifier.isProtected(k.getModifiers())) out.add(k); // CHECK-PROTECTED
        return out;
    }

    List<Field> fields(Class<?> c) {
        var out = new ArrayList<>(Arrays.asList(c.getFields()));
        for (var k = c; k != null && (k == c || space.contains(k)); k = k.getSuperclass()) for (var f : k.getDeclaredFields()) if (Modifier.isProtected(f.getModifiers())) out.add(f); // CHECK-PROTECTED
        return out;
    }

    /// The actual type arguments of a parameterized type; for a raw use of a generic class, its type parameters,
    /// which reach() follows to their erasure (an unbound one erases to Object and so hits every F member).
    static Type[] typeArgs(Type t) {
        if (t instanceof ParameterizedType pt) return pt.getActualTypeArguments();
        if (t instanceof Class<?> k && !k.isArray() && k.getTypeParameters().length > 0) return k.getTypeParameters(); // CHECK-RAW
        return new Type[0];
    }

    static Class<?> erase(Type t) {
        return switch (t) {
            case Class<?> c -> c;
            case ParameterizedType p -> (Class<?>) p.getRawType();
            case TypeVariable<?> v -> erase(v.getBounds()[0]);
            case WildcardType w -> erase(w.getUpperBounds()[0]);
            case GenericArrayType g -> erase(g.getGenericComponentType()).arrayType();
            default -> null;
        };
    }
}
