package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regressions for #12: the skipped-file diagnostic must (a) name the file,
 * (b) not be replayed from the disk cache on a later hit, and (c) be
 * reported by every tool, not just the trace tools.
 */
class SkippedFilesDiagnosticTest {

    private static void writeMinimalProject(Path root) throws Exception {
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example"));
        Files.writeString(src.resolve("Good.java"), "package com.example; public class Good {}");
        Files.writeString(root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>x</groupId><artifactId>x</artifactId><version>1</version></project>");
    }

    @Test
    void suffixNamesTheSkippedFiles() {
        ProjectIndex index = new ProjectIndex();
        index.recordSkippedFile("src/main/java/Bad.java", "read error: malformed input");
        String msg = ProjectIndexCache.withSkippedFilesSuffix("Found 1 symbol.", index);
        assertTrue(msg.contains("skipped 1"), "must report the count, got: " + msg);
        assertTrue(msg.contains("src/main/java/Bad.java"),
                "the warning must name the file, not just a count, got: " + msg);
    }

    @Test
    void clearSkippedFilesRemovesTheDiagnostic() {
        ProjectIndex index = new ProjectIndex();
        index.recordSkippedFile("A.java", "reason");
        assertFalse(index.skippedFiles().isEmpty());
        index.clearSkippedFiles();
        assertTrue(index.skippedFiles().isEmpty());
    }

    @Test
    void diskCacheHitDoesNotReplaySkippedFiles(@TempDir Path tmp) throws Exception {
        Path root = Files.createDirectories(tmp.resolve("proj"));
        writeMinimalProject(root);
        // Invalid UTF-8 → readString throws → recorded as skipped.
        Files.write(root.resolve("src/main/java/com/example/Bad.java"),
                new byte[]{(byte) 0xC3, (byte) 0x28, (byte) 0x80});

        Path cacheDir = Files.createDirectories(tmp.resolve("cache"));
        String old = System.getProperty("codescope.cache.dir");
        System.setProperty("codescope.cache.dir", cacheDir.toString());
        try {
            ProjectIndexCache first = new ProjectIndexCache();
            ProjectIndex a = first.loadOrRebuild(root, false, false);
            assertFalse(a.skippedFiles().isEmpty(),
                    "the first build must record the unparseable file");

            // A fresh cache instance with an empty memory but the same disk
            // cache: the index is loaded from the serialized entry, whose
            // skippedFiles describe the previous build.
            ProjectIndexCache second = new ProjectIndexCache();
            ProjectIndex b = second.loadOrRebuild(root, false, false);
            assertTrue(b.skippedFiles().isEmpty(),
                    "a disk cache hit must not replay the previous build's skipped-file "
                            + "diagnostic (issue #12 N1), got: " + b.skippedFiles());
        } finally {
            if (old == null) System.clearProperty("codescope.cache.dir");
            else System.setProperty("codescope.cache.dir", old);
        }
    }
}
