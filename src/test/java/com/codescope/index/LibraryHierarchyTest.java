package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import com.codescope.loader.ProjectLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #16 residual 2: library↔library supertype edges must exist for the
 * library types a project actually touches — both as call-site receivers and
 * as instantiated types — so a query on a library super-interface can see
 * callers recorded against a sub-interface / implementation.
 */
class LibraryHierarchyTest {

    @Test
    void createdLibraryTypeContributesSupertypeEdges(@TempDir Path tmp) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src/main/java/p"));
        Files.writeString(src.resolve("A.java"),
                "package p; public class A { void go() { new java.util.ArrayList<String>(); } }");
        ProjectIndex index = new JdtIndexer().build(
                List.of(src.resolve("A.java")), ProjectLoader.jreClasspath(), List.of(), tmp);

        assertTrue(index.isSubtypeOf("java.util.ArrayList", "java.util.List"),
                "`new ArrayList<>()` must make ArrayList → List navigable");
        assertTrue(index.isSubtypeOf("java.util.ArrayList", "java.util.Collection"),
                "the walk must continue past AbstractList to Collection");
    }

    @Test
    void receiverLibraryTypeContributesSupertypeEdges(@TempDir Path tmp) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src/main/java/p"));
        Files.writeString(src.resolve("A.java"),
                "package p; public class A { void go(java.util.HashSet<String> s) { s.add(\"x\"); } }");
        ProjectIndex index = new JdtIndexer().build(
                List.of(src.resolve("A.java")), ProjectLoader.jreClasspath(), List.of(), tmp);

        assertTrue(index.isSubtypeOf("java.util.HashSet", "java.util.Set"),
                "a HashSet receiver must make HashSet → Set navigable");
    }
}
