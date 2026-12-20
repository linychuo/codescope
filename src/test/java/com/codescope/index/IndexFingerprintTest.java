package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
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
    void targetGeneratedSourcesAreFingerprinted(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("target/generated-sources/annotations/com/x/G.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class G {}");
        String before = IndexFingerprint.compute(tmp, false);
        Files.writeString(file, "class G { int z; }");
        String after = IndexFingerprint.compute(tmp, false);
        assertNotEquals(before, after,
                "target/generated-sources is indexed by the loader, so it must be in the key");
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

    @Test
    void classpathJarChangeIsFingerprinted() throws Exception {
        // Issue #13: a jar replaced in the local repository with an unchanged
        // pom must change the cache key. target/ is deliberately outside
        // java.io.tmpdir so the entry is not skipped as the bundled jar.
        Path root = Files.createDirectory(Path.of("target/fp-classpath-root"));
        Path jar = root.resolve("lib.jar");
        Files.writeString(jar, "v1");
        try {
            String before = IndexFingerprint.compute(root, false, List.of(jar.toString()));
            Files.writeString(jar, "v1-replaced-with-a-different-size");
            String after = IndexFingerprint.compute(root, false, List.of(jar.toString()));
            assertNotEquals(before, after,
                    "a replaced dependency jar must change the cache key");
        } finally {
            Files.deleteIfExists(jar);
            Files.deleteIfExists(root);
        }
    }

    @Test
    void tempDirClasspathEntryIsIgnored(@TempDir Path tmp) throws Exception {
        // The bundled fallback jar is extracted to a per-JVM temp file; its
        // path/mtime must not defeat the cache on every launch.
        Path jar = Files.writeString(tmp.resolve("bundled.jar"), "v1");
        String before = IndexFingerprint.compute(tmp, false, List.of(jar.toString()));
        Files.writeString(jar, "v2-changed");
        String after = IndexFingerprint.compute(tmp, false, List.of(jar.toString()));
        assertEquals(before, after,
                "a classpath entry under java.io.tmpdir must not affect the fingerprint");
    }

    private static void writeJar(Path jar, String entryName, String content) throws Exception {
        try (java.util.zip.ZipOutputStream zos =
                     new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            zos.putNextEntry(new java.util.zip.ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }

    @Test
    void classpathJarContentChangeWithSameSizeAndMtimeIsFingerprinted() throws Exception {
        // Issue #16 residual 3: a jar whose bytes change while size and mtime
        // stay the same must still invalidate the cache.
        Path root = Files.createDirectory(Path.of("target/fp-jar-root"));
        Path jar = root.resolve("lib.jar");
        writeJar(jar, "com/acme/A.txt", "aaaa");
        long mtime = Files.getLastModifiedTime(jar).toMillis();
        String before = IndexFingerprint.compute(root, false, List.of(jar.toString()));
        writeJar(jar, "com/acme/A.txt", "bbbb");   // same entry name and size
        Files.setLastModifiedTime(jar, FileTime.fromMillis(mtime));
        String after = IndexFingerprint.compute(root, false, List.of(jar.toString()));
        try {
            assertNotEquals(before, after,
                    "a same-size, same-mtime jar content swap must change the cache key");
        } finally {
            Files.deleteIfExists(jar);
            Files.deleteIfExists(root);
        }
    }
}
