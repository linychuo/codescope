package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fingerprint coverage regressions: the cache key must change whenever the
 * set of files the loader indexes changes. The old implementation used a
 * 12-level walk (the loader walks source roots without a depth cap) and
 * skipped {@code build/} (the loader indexes Gradle {@code build/} trees),
 * so edits to those files left the key — and therefore the cached index —
 * unchanged.
 */
class IndexFingerprintTest {

    @Test
    void deepSourceIsFingerprinted(@TempDir Path tmp) throws Exception {
        Path deep = tmp.resolve("src/main/java/com/example");
        for (int i = 0; i < 10; i++) deep = deep.resolve("p" + i);
        Files.createDirectories(deep);
        Path file = deep.resolve("Deep.java");
        Files.writeString(file, "class Deep {}");
        String before = IndexFingerprint.compute(tmp, false);
        Files.writeString(file, "class Deep { int x; }");
        String after = IndexFingerprint.compute(tmp, false);
        assertNotEquals(before, after,
                "a source file deeper than the old 12-level cap must affect the cache key");
    }

    @Test
    void buildDirectorySourceIsFingerprinted(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("build/generated/Foo.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class Foo {}");
        String before = IndexFingerprint.compute(tmp, false);
        Files.writeString(file, "class Foo { int y; }");
        String after = IndexFingerprint.compute(tmp, false);
        assertNotEquals(before, after,
                "build/ sources are indexed by the loader, so they must be in the cache key");
    }

    @Test
    void sameSizeSameMtimeContentChangeIsFingerprinted(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("src/main/java/Foo.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class Foo {}");
        String before = IndexFingerprint.compute(tmp, false);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        // Same byte length, different content, original mtime restored: only
        // a content hash can catch this.
        Files.writeString(file, "class Fop {}");
        Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
        String after = IndexFingerprint.compute(tmp, false);
        assertNotEquals(before, after,
                "a content edit with preserved size and mtime must invalidate the cache");
    }
}
