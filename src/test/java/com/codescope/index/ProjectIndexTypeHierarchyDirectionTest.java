package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import com.codescope.model.MethodKey;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Direction semantics of the type-hierarchy index.
 *
 * <p>{@link ProjectIndex#recordTypeHierarchy} records a directed edge
 * (child &rarr; parent), but the index used to store it bidirectionally
 * in a single map. That made {@code subtypesOf} return supertypes too,
 * and made the ancestor walks in {@code resolveTarget} /
 * {@code findInvokedKeys} traverse downward into subclasses — so a
 * query for a method a class does not declare could resolve to a
 * subclass's declaration.
 */
class ProjectIndexTypeHierarchyDirectionTest {

    private static MethodKey k(String cls, String name, int arity, String... params) {
        return new MethodKey(cls, name, arity, List.of(params));
    }

    @Test
    void subtypesOfReturnsOnlyDirectSubtypes() {
        ProjectIndex idx = new ProjectIndex();
        idx.recordTypeHierarchy("com.example.Child", "com.example.Parent");
        assertTrue(idx.subtypesOf("com.example.Parent").contains("com.example.Child"),
                "a direct subtype must be returned");
        assertFalse(idx.subtypesOf("com.example.Child").contains("com.example.Parent"),
                "a supertype is not a subtype");
        assertTrue(idx.subtypesOf("com.example.Child").isEmpty(),
                "a leaf type has no subtypes");
    }

    @Test
    void supertypesOfReturnsOnlyDirectSupertypes() {
        ProjectIndex idx = new ProjectIndex();
        idx.recordTypeHierarchy("com.example.Child", "com.example.Parent");
        assertTrue(idx.supertypesOf("com.example.Child").contains("com.example.Parent"),
                "a direct supertype must be returned");
        assertFalse(idx.supertypesOf("com.example.Parent").contains("com.example.Child"),
                "a subtype is not a supertype");
    }

    @Test
    void resolveTargetDoesNotResolveToSubclassDeclaration() throws Exception {
        ProjectIndex idx = new ProjectIndex();
        // A does not declare m; B extends A and declares m.
        idx.putDeclaration(k("com.example.B", "m", 0), new ProjectIndex.SourceLoc("B.java", 1));
        idx.recordTypeHierarchy("com.example.B", "com.example.A");
        assertNull(idx.resolveTarget("com.example.A", "m", null, null),
                "A does not declare m; resolving upward must not fall through to B#m");
    }

    @Test
    void resolveTargetStillWalksUpToAncestorDeclaration() throws Exception {
        ProjectIndex idx = new ProjectIndex();
        // A declares m; B extends A and does not.
        idx.putDeclaration(k("com.example.A", "m", 0), new ProjectIndex.SourceLoc("A.java", 1));
        idx.recordTypeHierarchy("com.example.B", "com.example.A");
        MethodKey resolved = idx.resolveTarget("com.example.B", "m", null, null);
        assertNotNull(resolved, "B inherits m from A");
        assertEquals("com.example.A", resolved.declaringClass);
    }

    @Test
    void findInvokedKeysDoesNotResolveToSubclassCallEdges() {
        ProjectIndex idx = new ProjectIndex();
        // A is a project-declared type (though it does not declare m); the
        // downward walk must not leak B#m into a query for A#m.
        idx.recordSymbol(new ProjectIndex.Symbol(
                "A", "class", "com.example.A", "com.example", "A.java", 1, null));
        MethodKey bM = k("com.example.B", "m", 0);
        idx.putDeclaration(bM, new ProjectIndex.SourceLoc("B.java", 1));
        idx.recordInvocation(k("com.example.Caller", "go", 0), bM);
        idx.recordTypeHierarchy("com.example.B", "com.example.A");
        assertTrue(idx.findInvokedKeys("com.example.A", "m", null, null).isEmpty(),
                "A has no call edges under it; B's edges must not leak upward");
    }

    @Test
    void librarySupertypeOfAProjectClassStillWalksDown() {
        // A project subclass of a JDK type: querying the JDK supertype must
        // still include the project subclass's override edges — the downward
        // walk is skipped only for project-declared query classes.
        ProjectIndex idx = new ProjectIndex();
        idx.recordSymbol(new ProjectIndex.Symbol(
                "MyList", "class", "com.example.MyList", "com.example", "MyList.java", 1, null));
        MethodKey myToString = k("com.example.MyList", "toString", 0);
        idx.putDeclaration(myToString, new ProjectIndex.SourceLoc("MyList.java", 2));
        idx.recordInvocation(k("com.example.Caller", "go", 0), myToString);
        idx.recordTypeHierarchy("com.example.MyList", "java.util.ArrayList");

        List<MethodKey> out = idx.findInvokedKeys("java.util.ArrayList", "toString", 0, null);
        assertTrue(out.contains(myToString),
                "a library supertype must walk down into a project subclass override, got: " + out);
    }
}
