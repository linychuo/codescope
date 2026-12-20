package com.codescope.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * A content-and-mtime fingerprint of everything the index depends on:
 * every {@code .java} and {@code .xml} source under the project root, the
 * {@code pom.xml} contents, and the {@code includeTests} flag (issue #9
 * follow-up).
 *
 * <p>Used as the disk-cache key for {@link ProjectIndexStore}: a hit means
 * the serialized index is still valid, a miss rebuilds. Build output
 * ({@code target/}), VCS and other hidden directories are excluded, so
 * generated files do not churn the fingerprint.
 */
final class IndexFingerprint {

    /**
     * Bump when the serialized index layout changes, so caches written by
     * an older build are invalidated instead of failing to deserialize.
     */
    private static final String VERSION = "codescope-index-v2";

    /**
     * Directory-walk depth for the fingerprint. Unbounded on purpose: the
     * loader indexes every {@code .java} under a source root with no depth
     * cap, so a fixed fingerprint depth made edits to deeply nested files
     * invisible to the cache key (stale index). The walk still prunes
     * {@code target/}-style build output and hidden directories.
     */
    private static final int MAX_DEPTH = Integer.MAX_VALUE;

    private IndexFingerprint() {}

    /**
     * @return the hex fingerprint, or null if it could not be computed
     *         (a null key disables the cache for that call — building is
     *         always the safe fallback).
     */
    static String compute(Path projectRoot, boolean includeTests) {
        return compute(projectRoot, includeTests, List.of());
    }

    /**
     * As {@link #compute(Path, boolean)}, additionally folding in the
     * resolved classpath. Dependency jars are otherwise absent from the
     * fingerprint, so a replaced local-repository jar (a SNAPSHOT update or
     * a same-version {@code mvn install} overwrite) with an unchanged
     * {@code pom.xml} would keep the cache key and serve the old index
     * (issue #13).
     *
     * @param classpath the resolved classpath entries (jars / class dirs)
     */
    static String compute(Path projectRoot, boolean includeTests, List<String> classpath) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(VERSION.getBytes(StandardCharsets.UTF_8));
            md.update(Boolean.toString(includeTests).getBytes(StandardCharsets.UTF_8));

            // Prune excluded directories during the walk rather than after:
            // a build-output tree (target/) can hold hundreds of thousands
            // of files that the index never reads.
            List<Path> files = new ArrayList<>();
            collectFiles(projectRoot, files);
            files.sort(Comparator.comparing(Path::toString));

            // Sources and mapper XML: hash the content, not just path +
            // mtime + size. Same-size, same-mtime edits (a restored mtime,
            // some refactoring tools) would otherwise leave the cache key
            // unchanged and serve a stale index. Content hashing is the
            // only signal that always tracks the bytes the indexer reads.
            // Generated sources are included the same way; the previous
            // "generated files are rewritten on every build" concern is
            // handled by the fingerprint also covering their inputs (pom,
            // classpath) — and a regenerated-but-identical file produces
            // the same digest either way.
            for (Path p : files) {
                String name = p.getFileName().toString();
                if (name.endsWith(".java") || name.endsWith(".xml")) {
                    md.update(projectRoot.relativize(p).toString()
                            .getBytes(StandardCharsets.UTF_8));
                    md.update(Files.readAllBytes(p));
                }
            }
            // Pom contents: a dependency change does not always move the
            // mtime in a way that matters (and the classpath is the
            // expensive part of a build), so hash the bytes.
            for (Path p : files) {
                if (p.getFileName().toString().equals("pom.xml")) {
                    md.update(Files.readAllBytes(p));
                }
            }

            // The tool's own bytecode: a rebuild that changes index
            // semantics must invalidate the cache too, not just source
            // edits. Uses the code-source location (the shaded jar, or
            // target/classes under `mvn test`).
            try {
                java.net.URL location = IndexFingerprint.class.getProtectionDomain()
                        .getCodeSource().getLocation();
                Path codeSource = Paths.get(location.toURI());
                if (Files.isDirectory(codeSource)) {
                    // `mvn test` runs from target/classes: a directory's
                    // mtime only moves when entries are added/removed, so
                    // hash every class file's mtime instead.
                    try (Stream<Path> classes = Files.walk(codeSource)) {
                        for (Path c : classes.filter(Files::isRegularFile).sorted().toList()) {
                            md.update(Long.toString(Files.getLastModifiedTime(c).toMillis())
                                    .getBytes(StandardCharsets.UTF_8));
                        }
                    }
                } else {
                    // Shaded jar: its own mtime and size.
                    md.update(Long.toString(Files.getLastModifiedTime(codeSource).toMillis())
                            .getBytes(StandardCharsets.UTF_8));
                    md.update(Long.toString(Files.size(codeSource)).getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
                // No code source (exotic class loading): the rest of the
                // fingerprint still applies.
            }

            // Dependency jars: (path, mtime, size). A jar replaced in the
            // local repository without a pom change must invalidate the
            // cached index. The bundled fallback jar is extracted to a
            // per-JVM temp file, so entries under java.io.tmpdir are skipped
            // — their path would otherwise defeat the cache on every launch.
            String tmpDir = System.getProperty("java.io.tmpdir");
            Path tmpPath = tmpDir == null ? null : Paths.get(tmpDir).toAbsolutePath().normalize();
            if (classpath != null) {
                for (String entry : classpath) {
                    if (entry == null || entry.isEmpty()) continue;
                    Path p;
                    try {
                        p = Paths.get(entry).toAbsolutePath().normalize();
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (tmpPath != null && p.startsWith(tmpPath)) continue;
                    digestClasspathEntry(md, p);
                }
            }

            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Folds one classpath entry into the fingerprint. For jars this is an
     * entry-level digest (name + size + CRC) rather than just mtime + size:
     * a mirror/CI cache that preserves mtime can otherwise serve a stale
     * index when a same-size jar's bytes change (issue #16 residual 3). The
     * central directory is read without decompressing the archive.
     */
    private static void digestClasspathEntry(MessageDigest md, Path p) {
        md.update(p.toString().getBytes(StandardCharsets.UTF_8));
        try {
            md.update(Long.toString(Files.getLastModifiedTime(p).toMillis())
                    .getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            md.update("missing".getBytes(StandardCharsets.UTF_8));
        }
        if (Files.isDirectory(p)) {
            md.update("dir".getBytes(StandardCharsets.UTF_8));
            return;
        }
        md.update(Long.toString(fileSize(p)).getBytes(StandardCharsets.UTF_8));
        if (!p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
            return;
        }
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(p.toFile())) {
            List<java.util.zip.ZipEntry> entries = new ArrayList<>();
            var e = zip.entries();
            while (e.hasMoreElements()) entries.add(e.nextElement());
            entries.sort(Comparator.comparing(java.util.zip.ZipEntry::getName));
            for (java.util.zip.ZipEntry ze : entries) {
                md.update(ze.getName().getBytes(StandardCharsets.UTF_8));
                md.update(Long.toString(ze.getSize()).getBytes(StandardCharsets.UTF_8));
                md.update(Long.toString(ze.getCrc()).getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ex) {
            md.update("unreadable".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static long fileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return -1L;
        }
    }

    /** Collects the regular files under {@code root}, pruning excluded trees. */
    private static void collectFiles(Path root, List<Path> out) {
        try {
            Files.walkFileTree(root, java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class),
                    MAX_DEPTH, new java.nio.file.SimpleFileVisitor<>() {
                        @Override
                        public java.nio.file.FileVisitResult preVisitDirectory(
                                Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                            if (dir.equals(root)) return java.nio.file.FileVisitResult.CONTINUE;
                            String name = dir.getFileName().toString();
                            if (name.startsWith(".") || name.equals("node_modules")) {
                                return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                            }
                            // Only {@code target/} is pruned. {@code build/}
                            // is deliberately NOT: the loader indexes Gradle
                            // {@code build/generated-sources/...} trees, so a
                            // fingerprint that skipped {@code build/} would
                            // miss edits to files the index actually contains.
                            if (name.equals("target")) {
                                // ProjectLoader deliberately indexes
                                // annotation-processor output under
                                // target/generated-sources (MapStruct, JAXB,
                                // Spring Data). Those files are index inputs,
                                // so they must be fingerprinted too; the rest
                                // of build output is not.
                                for (String gen : new String[]{
                                        "generated-sources", "generated-test-sources"}) {
                                    Path g = dir.resolve(gen);
                                    if (Files.isDirectory(g)) walkInto(g, out);
                                }
                                return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                            }
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }

                        @Override
                        public java.nio.file.FileVisitResult visitFile(
                                Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                            out.add(file);
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }

                        @Override
                        public java.nio.file.FileVisitResult visitFileFailed(Path file,
                                                                            IOException exc) {
                            // Unreadable entries are skipped, like the rest of
                            // the loader's best-effort walks.
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            // best-effort: an unreadable tree just omits those files
        }
    }

    /** Adds every regular file under {@code dir} (depth-bounded), best-effort. */
    private static void walkInto(Path dir, List<Path> out) {
        try (Stream<Path> s = Files.walk(dir, MAX_DEPTH)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                out.add(p);
            }
        } catch (IOException e) {
            // best-effort: an unreadable generated tree just omits those files
        }
    }

    /** The cache directory, overridable for tests. */
    static Path cacheDir() {
        String override = System.getProperty("codescope.cache.dir");
        if (override != null && !override.isBlank()) return Paths.get(override);
        String home = System.getProperty("user.home");
        return Paths.get(home == null ? "." : home, ".cache", "codescope");
    }
}
