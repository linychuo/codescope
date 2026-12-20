package com.codescope.analysis;

import static org.junit.jupiter.api.Assertions.*;
import com.codescope.index.JdtIndexer;
import com.codescope.index.ProjectIndex;
import com.codescope.model.MethodKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regressions for issues #7 and #8: hierarchy expansion must be filtered by
 * the receiver's static type.
 *
 * <p>Issue #7 (sibling subclass caller merge): tracing {@code ChildA#save}
 * used to pull in {@code ChildB#save}, because both are recorded as callers
 * of the shared ancestor {@code Parent#save} and the BFS expanded the
 * undirected hierarchy group without regard to the receiver.
 *
 * <p>Issue #8 (no receiver static type filter): a call site that JDT binds
 * to an ancestor method on a receiver that cannot be the target's class
 * (e.g. {@code new ChildA().save()} where {@code ChildA} inherits
 * {@code save} and the target is {@code ChildB#save}) used to surface as a
 * caller of the target.
 *
 * <p>The fix records each call site's receiver static type
 * ({@link ProjectIndex.CallSite#receiverType()}) and, when the BFS expands
 * a frame to an <em>ancestor</em> method, keeps only the call sites whose
 * receiver type is a supertype of the frame method's declaring class.
 */
class ReceiverTypeFilterTest {

    private static ProjectIndex build(Path srcDir, Path tmp, String... files) throws Exception {
        List<Path> sources = new java.util.ArrayList<>();
        for (String f : files) sources.add(srcDir.resolve(f));
        return new JdtIndexer().build(sources, List.of(),
                List.of(srcDir.getParent().getParent().toString()), tmp);
    }

    /** Flattens the set of class simple names appearing in a trace tree. */
    private static java.util.Set<String> callerClasses(CallNode node) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (CallNode c : node.callers) {
            out.add(c.className);
            out.addAll(callerClasses(c));
        }
        return out;
    }

    @Test
    void siblingOverrideCallersAreNotMerged(@TempDir Path tmp) throws Exception {
        // Parent#save(String) is overridden by two sibling subclasses, each
        // of which calls super.save(). Tracing ChildA#save must surface
        // CallerA (which calls ChildA#save) and CallerP (which calls save on
        // a Parent-typed reference) — but NOT ChildB#save, whose super call
        // targets Parent#save and can never dispatch to ChildA#save.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Parent.java"), """
                package com.example;
                public class Parent {
                    public void save(String s) {}
                }
                """);
        Files.writeString(srcDir.resolve("ChildA.java"), """
                package com.example;
                public class ChildA extends Parent {
                    @Override public void save(String s) { super.save(s); }
                }
                """);
        Files.writeString(srcDir.resolve("ChildB.java"), """
                package com.example;
                public class ChildB extends Parent {
                    @Override public void save(String s) { super.save(s); }
                }
                """);
        Files.writeString(srcDir.resolve("CallerA.java"), """
                package com.example;
                public class CallerA { void go() { new ChildA().save("x"); } }
                """);
        Files.writeString(srcDir.resolve("CallerB.java"), """
                package com.example;
                public class CallerB { void go() { new ChildB().save("x"); } }
                """);
        Files.writeString(srcDir.resolve("CallerP.java"), """
                package com.example;
                public class CallerP { void go(Parent p) { p.save("x"); } }
                """);
        ProjectIndex index = build(srcDir, tmp, "Parent.java", "ChildA.java", "ChildB.java",
                "CallerA.java", "CallerB.java", "CallerP.java");

        MethodKey childA = index.resolveTarget("com.example.ChildA", "save");
        assertNotNull(childA);
        CallChainAnalyzer.Result r = new CallChainAnalyzer().traceCallers(index, childA);
        assertTrue(r.found());

        java.util.Set<String> classes = callerClasses(r.root());
        assertTrue(classes.contains("com.example.CallerA"),
                "CallerA calls ChildA#save directly, must be present: " + classes);
        assertTrue(classes.contains("com.example.CallerP"),
                "a Parent-typed receiver can hold a ChildA, so CallerP must be present: " + classes);
        assertFalse(classes.contains("com.example.ChildB"),
                "issue #7: ChildB#save is a sibling override, not a caller of ChildA#save: "
                        + classes);
        assertFalse(classes.contains("com.example.CallerB"),
                "issue #7: CallerB calls ChildB#save, which must not leak into ChildA#save: "
                        + classes);
    }

    @Test
    void inheritedMethodCallOnSiblingReceiverIsFilteredOut(@TempDir Path tmp) throws Exception {
        // Issue #8: ChildA inherits save() from Parent (no override), so
        // `new ChildA().save("x")` binds to Parent#save with a ChildA
        // receiver. ChildB overrides save(). Tracing ChildB#save must not
        // attribute that ChildA-receiver call site to ChildB — a ChildA
        // instance can never dispatch to ChildB#save.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Parent.java"), """
                package com.example;
                public class Parent {
                    public void save(String s) {}
                }
                """);
        Files.writeString(srcDir.resolve("ChildA.java"), """
                package com.example;
                public class ChildA extends Parent { }
                """);
        Files.writeString(srcDir.resolve("ChildB.java"), """
                package com.example;
                public class ChildB extends Parent {
                    @Override public void save(String s) {}
                }
                """);
        Files.writeString(srcDir.resolve("CallerA.java"), """
                package com.example;
                public class CallerA { void go() { new ChildA().save("x"); } }
                """);
        Files.writeString(srcDir.resolve("CallerB.java"), """
                package com.example;
                public class CallerB { void go() { new ChildB().save("x"); } }
                """);
        Files.writeString(srcDir.resolve("CallerP.java"), """
                package com.example;
                public class CallerP { void go(Parent p) { p.save("x"); } }
                """);
        ProjectIndex index = build(srcDir, tmp, "Parent.java", "ChildA.java", "ChildB.java",
                "CallerA.java", "CallerB.java", "CallerP.java");

        MethodKey childB = index.resolveTarget("com.example.ChildB", "save");
        assertNotNull(childB);
        CallChainAnalyzer.Result r = new CallChainAnalyzer().traceCallers(index, childB);
        assertTrue(r.found());

        java.util.Set<String> classes = callerClasses(r.root());
        assertTrue(classes.contains("com.example.CallerB"),
                "CallerB calls ChildB#save directly, must be present: " + classes);
        assertTrue(classes.contains("com.example.CallerP"),
                "a Parent-typed receiver can hold a ChildB, so CallerP must be present: " + classes);
        assertFalse(classes.contains("com.example.CallerA"),
                "issue #8: CallerA's receiver is statically ChildA, which cannot dispatch to "
                        + "ChildB#save: " + classes);
    }

    @Test
    void interfaceReceiverFilterSeparatesSiblingImplementations(@TempDir Path tmp) throws Exception {
        // Same shape through an interface: A and B both implement I. B does
        // not redeclare m(), so `b.m()` binds to I#m on a B receiver. That
        // call site must not surface when tracing A#m.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("I.java"), """
                package com.example;
                public interface I { void m(); }
                """);
        Files.writeString(srcDir.resolve("A.java"), """
                package com.example;
                public class A implements I { @Override public void m() {} }
                """);
        Files.writeString(srcDir.resolve("B.java"), """
                package com.example;
                public class B implements I { }
                """);
        Files.writeString(srcDir.resolve("CallerA.java"), """
                package com.example;
                public class CallerA { void go() { new A().m(); } }
                """);
        Files.writeString(srcDir.resolve("CallerB.java"), """
                package com.example;
                public class CallerB { void go(B b) { b.m(); } }
                """);
        Files.writeString(srcDir.resolve("CallerI.java"), """
                package com.example;
                public class CallerI { void go(I i) { i.m(); } }
                """);
        ProjectIndex index = build(srcDir, tmp, "I.java", "A.java", "B.java",
                "CallerA.java", "CallerB.java", "CallerI.java");

        MethodKey aM = index.resolveTarget("com.example.A", "m");
        assertNotNull(aM);
        CallChainAnalyzer.Result r = new CallChainAnalyzer().traceCallers(index, aM);
        assertTrue(r.found());

        java.util.Set<String> classes = callerClasses(r.root());
        assertTrue(classes.contains("com.example.CallerA"),
                "CallerA calls A#m directly: " + classes);
        assertTrue(classes.contains("com.example.CallerI"),
                "an I-typed receiver can hold an A, so CallerI must be present: " + classes);
        assertFalse(classes.contains("com.example.CallerB"),
                "CallerB's receiver is statically B, which cannot dispatch to A#m: " + classes);
    }

    /** Runs the same resolution the tools use, with an explicit query class. */
    private static CallChainAnalyzer.Result traceWithQuery(ProjectIndex index,
                                                           String queryClass,
                                                           String cls, String name)
            throws Exception {
        MethodResolver.Result res = MethodResolver.resolve(index, cls, name, null, null);
        MethodKey display;
        List<MethodKey> seeds;
        if (res instanceof MethodResolver.Result.ProjectTarget pt) {
            display = pt.target();
            seeds = List.of(display);
        } else {
            MethodResolver.Result.LibrarySeeds ls = (MethodResolver.Result.LibrarySeeds) res;
            display = ls.display();
            seeds = ls.seeds();
        }
        return new CallChainAnalyzer().traceCallers(index, display, seeds, queryClass);
    }

    @Test
    void inheritedMethodQueryDoesNotPickUpSiblingOverrideCallers(@TempDir Path tmp)
            throws Exception {
        // Issue #8: ChildA inherits save() (no override), so querying
        // ChildA#save resolves to Parent#save. The receiver context must be
        // ChildA — a call on a ChildB receiver (which binds to the sibling
        // override ChildB#save) can never involve ChildA's inherited method.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Parent.java"), """
                package com.example;
                public class Parent { public void save(String s) {} }
                """);
        Files.writeString(srcDir.resolve("ChildA.java"), """
                package com.example;
                public class ChildA extends Parent { }
                """);
        Files.writeString(srcDir.resolve("ChildB.java"), """
                package com.example;
                public class ChildB extends Parent {
                    @Override public void save(String s) {}
                }
                """);
        Files.writeString(srcDir.resolve("CallerA.java"), """
                package com.example;
                public class CallerA { void go() { new ChildA().save("x"); } }
                """);
        Files.writeString(srcDir.resolve("CallerB.java"), """
                package com.example;
                public class CallerB { void go() { new ChildB().save("x"); } }
                """);
        Files.writeString(srcDir.resolve("CallerP.java"), """
                package com.example;
                public class CallerP { void go(Parent p) { p.save("x"); } }
                """);
        ProjectIndex index = build(srcDir, tmp, "Parent.java", "ChildA.java", "ChildB.java",
                "CallerA.java", "CallerB.java", "CallerP.java");

        CallChainAnalyzer.Result r = traceWithQuery(index, "com.example.ChildA",
                "com.example.ChildA", "save");
        assertTrue(r.found());
        java.util.Set<String> classes = callerClasses(r.root());
        assertTrue(classes.contains("com.example.CallerA"),
                "CallerA's receiver is ChildA — it invokes ChildA's inherited save, got: "
                        + classes);
        assertTrue(classes.contains("com.example.CallerP"),
                "a Parent-typed receiver can hold a ChildA, got: " + classes);
        assertFalse(classes.contains("com.example.CallerB"),
                "issue #8: CallerB's receiver is ChildB, which cannot hold a ChildA — its "
                        + "call must not surface under the inherited ChildA#save, got: " + classes);
    }

    @Test
    void parentMethodQueryStillIncludesOverrideCallers(@TempDir Path tmp) throws Exception {
        // The other half of issue #8's contract: tracing the declaring /
        // supertype method keeps the family semantics — an override's
        // callers are part of "what calls Parent#save" in the dispatch
        // family sense. This is what
        // HierarchyEdgeCaseTest.genericTypeVariableOverrideIsLinked locks in
        // for the generic case.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Parent.java"), """
                package com.example;
                public class Parent { public void save(String s) {} }
                """);
        Files.writeString(srcDir.resolve("ChildB.java"), """
                package com.example;
                public class ChildB extends Parent {
                    @Override public void save(String s) {}
                }
                """);
        Files.writeString(srcDir.resolve("CallerB.java"), """
                package com.example;
                public class CallerB { void go() { new ChildB().save("x"); } }
                """);
        ProjectIndex index = build(srcDir, tmp, "Parent.java", "ChildB.java", "CallerB.java");

        CallChainAnalyzer.Result r = traceWithQuery(index, "com.example.Parent",
                "com.example.Parent", "save");
        assertTrue(r.found());
        assertTrue(callerClasses(r.root()).contains("com.example.CallerB"),
                "tracing Parent#save must still surface the override's caller (family "
                        + "semantics), got: " + r.root().toJson());
    }

    @Test
    void calleeTreeOfInheritedMethodExcludesSiblingOverride(@TempDir Path tmp) throws Exception {
        // The callee-side counterpart of issue #8: ChildA inherits save(),
        // ChildB overrides it. trace_callees(ChildA#save) must show what
        // Parent#save calls (helper), not what the sibling override calls
        // (other).
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Parent.java"), """
                package com.example;
                public class Parent {
                    public void save(String s) { helper(); }
                    void helper() {}
                }
                """);
        Files.writeString(srcDir.resolve("ChildA.java"), """
                package com.example;
                public class ChildA extends Parent { }
                """);
        Files.writeString(srcDir.resolve("ChildB.java"), """
                package com.example;
                public class ChildB extends Parent {
                    @Override public void save(String s) { other(); }
                    void other() {}
                }
                """);
        ProjectIndex index = build(srcDir, tmp, "Parent.java", "ChildA.java", "ChildB.java");

        MethodResolver.Result res = MethodResolver.resolve(index, "com.example.ChildA",
                "save", null, null);
        MethodKey display = (res instanceof MethodResolver.Result.ProjectTarget pt)
                ? pt.target() : ((MethodResolver.Result.LibrarySeeds) res).display();
        List<MethodKey> seeds = (res instanceof MethodResolver.Result.ProjectTarget pt)
                ? List.of(pt.target()) : ((MethodResolver.Result.LibrarySeeds) res).seeds();
        CalleeChainAnalyzer.Result down =
                new CalleeChainAnalyzer().traceCallees(index, display, seeds, "com.example.ChildA");
        String json = down.root().toJson(null, "callees").toString();
        assertTrue(json.contains("helper"),
                "the inherited method's own callee must be present, got: " + json);
        assertFalse(json.contains("other"),
                "a sibling override's callee must not leak into the inherited method's tree, got: "
                        + json);
    }

    @Test
    void superCallOnThisIsAttributedToTheTargetClass(@TempDir Path tmp) throws Exception {
        // The super call inside ChildA must remain a caller of ChildA#save
        // (it dispatches on `this`, a ChildA). Recording the superclass as
        // the receiver type would wrongly drop it.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Parent.java"), """
                package com.example;
                public class Parent {
                    public void save(String s) {}
                }
                """);
        Files.writeString(srcDir.resolve("ChildA.java"), """
                package com.example;
                public class ChildA extends Parent {
                    @Override public void save(String s) { super.save(s); }
                }
                """);
        ProjectIndex index = build(srcDir, tmp, "Parent.java", "ChildA.java");

        MethodKey parentSave = index.resolveTarget("com.example.Parent", "save");
        assertNotNull(parentSave);
        assertTrue(index.callersOf(parentSave).stream()
                        .anyMatch(k -> k.declaringClass.equals("com.example.ChildA")),
                "super.save() in ChildA must be a caller of Parent#save");

        // And the receiver type recorded for that site is ChildA (this), not
        // Parent — the load-bearing fact for the issue #7 / #8 filter.
        Map<MethodKey, List<ProjectIndex.CallSite>> sites = index.callSitesOf(parentSave);
        ProjectIndex.CallSite superSite = sites.get(index.resolveTarget("com.example.ChildA", "save"))
                .get(0);
        assertEquals("com.example.ChildA", superSite.receiverType(),
                "super.save() dispatches on `this` (ChildA), not on the declaring superclass");
    }

    @Test
    void librarySuperInterfaceCallersAreNotDropped(@TempDir Path tmp) throws Exception {
        // H1: a call on a receiver whose static type is a library
        // sub-interface binds to the inherited library method. Querying that
        // library method used to drop the caller because library↔library
        // supertype edges were never recorded, so isSubtypeOf(List, Iterable)
        // was false.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Caller.java"), """
                package com.example;
                public class Caller {
                    void go(java.util.List<String> list) {
                        list.forEach(x -> { });
                    }
                }
                """);
        ProjectIndex index = new JdtIndexer().build(
                List.of(srcDir.resolve("Caller.java")),
                com.codescope.loader.ProjectLoader.jreClasspath(), List.of(), tmp);

        // The call binds to Iterable#forEach (List does not redeclare it).
        CallChainAnalyzer.Result r = traceWithQuery(index, "java.lang.Iterable",
                "java.lang.Iterable", "forEach");
        assertTrue(r.found());
        assertFalse(callerClasses(r.root()).isEmpty(),
                "a List receiver is an Iterable, so its forEach call must be a caller: "
                        + r.root().toJson());
        assertTrue(callerClasses(r.root()).contains("com.example.Caller"),
                "expected com.example.Caller in the chain, got: " + r.root().toJson());
    }

    @Test
    void anonymousClassReceiverOfInheritedInterfaceMethodIsNotDropped(@TempDir Path tmp)
            throws Exception {
        // H2: an anonymous class that does not override a default interface
        // method is bound to the interface declaration with the anonymous FQN
        // as the receiver. Without the anonymous supertype edge the receiver
        // filter drops the caller.
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Greeter.java"), """
                package com.example;
                public interface Greeter {
                    void greet();
                    default void hello() { }
                }
                """);
        Files.writeString(srcDir.resolve("Caller.java"), """
                package com.example;
                public class Caller {
                    void go() {
                        new Greeter() { public void greet() { } }.hello();
                    }
                }
                """);
        ProjectIndex index = build(srcDir, tmp, "Greeter.java", "Caller.java");

        CallChainAnalyzer.Result r = traceWithQuery(index, "com.example.Greeter",
                "com.example.Greeter", "hello");
        assertTrue(r.found());
        assertTrue(callerClasses(r.root()).contains("com.example.Caller"),
                "the anonymous class is a Greeter, so its hello() call must be a caller: "
                        + r.root().toJson());
    }

    @Test
    void unresolvedCallMatchesTheSourceFqnDespiteJdtRecovery(@TempDir Path tmp) throws Exception {
        // Issue #15 N9: a type missing from the classpath is recovered by JDT
        // into the compilation unit's package (source com.missing.Foo is
        // recorded as com.demo.Foo), so the unresolved call's receiver name
        // differs from the FQN the user wrote. Querying the source FQN must
        // still find the caller rather than silently reporting "no callers".
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/demo"));
        Files.writeString(srcDir.resolve("Miss.java"), """
                package com.demo;
                import com.missing.Foo;
                public class Miss { public void run(Foo f) { f.bar(); } }
                """);
        ProjectIndex index = new JdtIndexer().build(
                List.of(srcDir.resolve("Miss.java")), List.of(), List.of(), tmp);

        CallChainAnalyzer.Result r = traceWithQuery(index, "com.missing.Foo",
                "com.missing.Foo", "bar");
        assertTrue(r.found());
        assertTrue(callerClasses(r.root()).contains("com.demo.Miss"),
                "the caller must be attributed to the source FQN, got: " + r.root().toJson());
    }

    @Test
    void librarySuperInterfaceQueryIncludesSubInterfaceOverrideCallers(@TempDir Path tmp)
            throws Exception {
        // Issue #16 residual 1: querying a library super-interface
        // (Collection) must include callers recorded against a sub-interface
        // override (List#toArray).
        Path srcDir = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(srcDir.resolve("Caller.java"), """
                package com.example;
                public class Caller {
                    void go(java.util.List<String> l) { l.toArray(new String[0]); }
                }
                """);
        ProjectIndex index = new JdtIndexer().build(
                List.of(srcDir.resolve("Caller.java")),
                com.codescope.loader.ProjectLoader.jreClasspath(), List.of(), tmp);

        CallChainAnalyzer.Result r = traceWithQuery(index, "java.util.Collection",
                "java.util.Collection", "toArray");
        assertTrue(r.found());
        assertTrue(callerClasses(r.root()).contains("com.example.Caller"),
                "Collection#toArray must include the List#toArray caller, got: "
                        + r.root().toJson());
    }

    @Test
    void recoveredNameFallbackDoesNotLeakToAProjectType(@TempDir Path tmp) throws Exception {
        // Issue #15 N9 scope guard: the simple-name fallback must not
        // attribute an unresolved call to a *project* type that merely shares
        // the simple name in a different package.
        Path src = Files.createDirectories(tmp.resolve("src/main/java"));
        Path a = Files.createDirectories(src.resolve("com/a"));
        Files.writeString(a.resolve("Foo.java"),
                "package com.a; public class Foo { public void m() {} }");
        Path c = Files.createDirectories(src.resolve("com/caller"));
        Files.writeString(c.resolve("Caller.java"),
                "package com.caller; import com.b.Foo; "
                        + "public class Caller { void go(Foo f) { f.m(); } }");
        ProjectIndex index = new JdtIndexer().build(
                List.of(a.resolve("Foo.java"), c.resolve("Caller.java")), List.of(), List.of(), tmp);

        CallChainAnalyzer.Result r = traceWithQuery(index, "com.a.Foo", "com.a.Foo", "m");
        assertFalse(callerClasses(r.root()).contains("com.caller.Caller"),
                "a project-type query must not inherit a same-simple-name unresolved call, got: "
                        + r.root().toJson());
    }
}
