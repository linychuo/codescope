package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #14 N5: an MCP {@code notifications/cancelled} interrupts the
 * tools/call worker, so the index build must observe the interruption and
 * abort instead of parsing every remaining file to completion.
 */
class BuildCancellationTest {

    @Test
    void astWalkAbortsWhenCancelled() {
        ProjectIndex index = new ProjectIndex();
        CallSiteVisitor visitor = new CallSiteVisitor(index, new MethodHierarchyExtractor(index),
                "F.java", () -> true);
        assertThrows(BuildCancelledException.class, () -> visitor.preVisit2(null));
    }

    @Test
    void astWalkContinuesWhenNotCancelled() {
        ProjectIndex index = new ProjectIndex();
        CallSiteVisitor visitor = new CallSiteVisitor(index, new MethodHierarchyExtractor(index),
                "F.java", () -> false);
        assertTrue(visitor.preVisit2(null));
    }

    @Test
    void buildAbortsWhenCallerIsInterrupted(@TempDir Path tmp) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(src.resolve("A.java"), "package com.example; public class A {}");
        List<Path> sources = List.of(src.resolve("A.java"));

        Thread.currentThread().interrupt();
        try {
            assertThrows(BuildCancelledException.class, () ->
                    new JdtIndexer().build(sources, List.of(), List.of(), tmp));
        } finally {
            Thread.interrupted();   // clear the flag for the rest of the suite
        }
    }
}
