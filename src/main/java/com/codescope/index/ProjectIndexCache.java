package com.codescope.index;

import com.codescope.loader.ProjectLoader;
import com.fasterxml.jackson.core.StreamWriteConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Shared LRU cache of {@link ProjectIndex} keyed by project root, plus the
 * Jackson {@link ObjectMapper} factory used by every {@code *Service} for
 * JSON envelopes. Centralized here so {@link TraceCallersService},
 * {@link FindCallSitesService}, and {@link FindSymbolsService} share a
 * single cache (a single MCP session that uses {@code trace_callers}
 * then {@code find_symbols} against the same project indexes it once,
 * not twice) and a single mapper-config code path.
 *
 * <p>The cache is bounded by {@link #MAX_CACHED_PROJECTS} entries;
 * further inserts evict the least-recently-used. Synchronized because
 * the MCP host may dispatch concurrent tool calls on different
 * threads, and the access-order LRU needs coherent writes.
 *
 * <p>{@link #loadOrRebuild} is the single entry point used by every
 * service. The per-key lock serializes builds for the same project;
 * {@code refresh=true} additionally evicts before building, under that same
 * lock, so a stale entry is never left visible while a rebuild is in
 * progress.
 */
public final class ProjectIndexCache {

    /** Max number of projects kept in the LRU at once. */
    static final int MAX_CACHED_PROJECTS = 8;

    /**
     * Cache key. A project is indexed separately for each
     * {@code (projectRoot, includeTests)} pair so that a session which
     * first indexes without tests and then asks for the test-inclusive
     * view doesn't get the test-less entry back, and vice versa. The LRU
     * cap on entries still applies, so flipping back and forth between
     * many such pairs in a single session will eventually evict.
     */
    record IndexCacheKey(Path projectRoot, boolean includeTests) {}

    private final JdtIndexer indexer;
    private final Map<IndexCacheKey, ProjectIndex> entries = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<IndexCacheKey, ProjectIndex> e) {
                    return size() > MAX_CACHED_PROJECTS;
                }
            });
    /**
     * Fixed-size lock strip for per-key build serialization. Bounded so a
     * long-lived server that indexes many distinct projects does not retain
     * one lock per project forever; distinct keys that hash to the same
     * stripe serialize, which is safe (the cache holds at most
     * {@link #MAX_CACHED_PROJECTS} entries, so stripe contention is rare).
     * The {@code entries} map stays globally locked for its short LRU
     * operations; only the slow build happens outside it.
     */
    private static final int LOCK_STRIPES = 64;
    private final ReentrantLock[] keyLocks = new ReentrantLock[LOCK_STRIPES];

    public ProjectIndexCache() {
        this(new JdtIndexer());
    }

    ProjectIndexCache(JdtIndexer indexer) {
        this.indexer = indexer;
        for (int i = 0; i < LOCK_STRIPES; i++) keyLocks[i] = new ReentrantLock();
    }

    private ReentrantLock lockFor(IndexCacheKey key) {
        return keyLocks[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
    }

    /**
     * Return the cached index for {@code projectRoot}, or build it if
     * absent. On {@code refresh=true} the cached entry is evicted first
     * so a concurrent caller cannot return a stale value mid-rebuild.
     *
     * <p>The build runs under a per-key lock but outside the cache mutex,
     * so different projects build concurrently while the LRU map stays
     * correct. IO failures during build are wrapped in
     * {@link UncheckedIOException}; the cache leaves the entry unset so a
     * future call (e.g. after the user fixes the project) will retry
     * rather than serve a poisoned entry.
     */
    public ProjectIndex loadOrRebuild(Path projectRoot, boolean refresh, boolean includeTests) {
        // Key on the effective root: a sub-module --project and the
        // aggregator itself index exactly the same tree, so they should
        // share one in-memory entry rather than building it twice.
        Path effective = ProjectLoader.discoverEffectiveRoot(projectRoot);
        IndexCacheKey key = new IndexCacheKey(effective, includeTests);
        ReentrantLock lock = lockFor(key);
        lock.lock();
        try {
            synchronized (entries) {
                if (!refresh) {
                    ProjectIndex cached = entries.get(key);
                    if (cached != null) return cached;
                }
                // refresh=true deliberately keeps the current entry visible
                // until the rebuild succeeds. Evicting first would leave the
                // cache empty when the rebuild throws, so the next
                // refresh=false call would fall through to the stale on-disk
                // entry; the caller would get an old index after believing a
                // rebuild had happened. Keeping the last-known-good entry
                // (and still propagating the exception) is the safer failure
                // mode.
            }
            ProjectIndex built = buildIndex(key, refresh);
            // No raced-insert check: this thread holds the per-key lock and
            // every write to `entries` happens under that same lock, so no
            // other thread could have published an entry for `key` while the
            // build was in flight.
            synchronized (entries) {
                entries.put(key, built);
                return built;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Builds (or loads from the disk cache) the index for {@code key}. The
     * disk cache is keyed by {@link IndexFingerprint} — the sources, mapper
     * XML, and pom contents — so a cache hit skips the Maven dependency
     * resolution and the whole JDT parse, which is the expensive part for
     * the CLI's one-shot invocations (issue #9 follow-up).
     *
     * <p>All cache operations are best-effort: a miss, an unreadable file,
     * or a write failure simply falls back to a normal build.
     */
    private ProjectIndex buildIndex(IndexCacheKey key, boolean refresh) {
        // Fingerprint the tree that is actually indexed. ProjectLoader
        // walks up to the aggregator for a sub-module --project, so the
        // index covers sibling modules; keying on the raw root would let a
        // sibling-module edit go unnoticed and serve a stale index.
        Path effectiveRoot = ProjectLoader.discoverEffectiveRoot(key.projectRoot());
        // Resolve the classpath (not the sources) before the cache lookup so
        // the dependency jars can feed the fingerprint: a jar replaced in the
        // local repository (SNAPSHOT update, same-version `mvn install`)
        // leaves pom.xml unchanged, and without the jar stats the old index
        // would be served (issue #13). classpathOnly skips the source walk —
        // a cache hit only needs the key, not the sources — and the classpath
        // resolution itself goes through ClasspathCache, so on a
        // pom/settings-unchanged hit it is a file read, not another Maven run.
        List<String> classpath;
        try {
            classpath = ProjectLoader.classpathOnly(key.projectRoot());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load project at " + key.projectRoot(), e);
        }
        String fingerprint =
                IndexFingerprint.compute(effectiveRoot, key.includeTests(), classpath);
        Path cacheFile = fingerprint == null
                ? null
                : IndexFingerprint.cacheDir().resolve("index-" + fingerprint + ".ser");
        if (!refresh && cacheFile != null) {
            ProjectIndex cached = ProjectIndexStore.load(cacheFile);
            if (cached != null) {
                // skippedFiles is a per-build diagnostic, not part of the
                // index content: clear it so a cache hit does not re-report a
                // file the user has since fixed (see #12 N1).
                cached.clearSkippedFiles();
                // Carry the freshness metadata onto the loaded index so the
                // service layer can expose it even when the serialized cache
                // predates the field.
                cached.setFingerprint(fingerprint);
                if (cached.builtAtMillis() == 0) {
                    try {
                        cached.setBuiltAtMillis(Files.getLastModifiedTime(cacheFile).toMillis());
                    } catch (IOException ignored) {
                        // Best-effort: the builtAt field stays 0 (unknown).
                    }
                }
                return cached;
            }
        }
        ProjectLoader.LoadResult load = loadProject(key);
        ProjectIndex built = indexer.build(load.sources(), load.classpath(), load.sourcepath(),
                load.root(), key.includeTests());
        built.setFingerprint(fingerprint);
        built.setBuiltAtMillis(System.currentTimeMillis());
        if (cacheFile != null) {
            try {
                ProjectIndexStore.save(built, cacheFile);
            } catch (IOException | RuntimeException e) {
                // Never fail a build because the cache could not be written.
            }
        }
        return built;
    }

    private ProjectLoader.LoadResult loadProject(IndexCacheKey key) {
        try {
            return new ProjectLoader().load(key.projectRoot(), key.includeTests());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load project at " + key.projectRoot(), e);
        }
    }

    /**
     * Shared Jackson {@link ObjectMapper} for every {@code *Service}.
     * Default {@code StreamWriteConstraints} cap nesting at 1000; we
     * raise it to {@value #MAX_NESTING_DEPTH} so deep call chains
     * emitted by {@link CallChainAnalyzer} serialize cleanly. A tree is
     * at most {@link CallChainAnalyzer}'s {@code MAX_DEPTH} (500) frames
     * deep, so the mapper's nesting limit is never the choke point.
     *
     * <p>Package-private so tests can exercise the same mapper the
     * services use, without going through the full Maven-project
     * loading path (which would take seconds to set up just to test
     * Jackson's nesting cap).
     */
    static final int MAX_NESTING_DEPTH = 50_000;

    public static ObjectMapper newObjectMapper() {
        ObjectMapper m = new ObjectMapper();
        m.getFactory().setStreamWriteConstraints(
                StreamWriteConstraints.builder()
                        .maxNestingDepth(MAX_NESTING_DEPTH)
                        .build());
        return m;
    }

    /**
     * Validate {@code projectRoot} as a Maven project root and load
     * (or rebuild) its index. Validation and IO failures are surfaced
     * through the caller's exception type via {@code exceptionFactory},
     * so each service can keep its own {@code XxxException} without
     * the helper knowing about every concrete error type.
     *
     * <p>Used by {@link TraceCallersService}, {@link FindCallSitesService},
     * and {@link FindSymbolsService} to consolidate the directory +
     * pom.xml + load-and-wrap dance that was previously duplicated in
     * each service.
     */
    public static <E extends Exception> ProjectIndex validateAndLoad(
            ProjectIndexCache cache, Path projectRoot, boolean refresh,
            boolean includeTests,
            Function<String, E> exceptionFactory) throws E {
        if (!Files.isDirectory(projectRoot)) {
            throw exceptionFactory.apply("Project root is not a directory: " + projectRoot);
        }
        if (!Files.isRegularFile(projectRoot.resolve("pom.xml"))) {
            throw exceptionFactory.apply("No pom.xml at " + projectRoot
                    + " — only Maven projects are supported in this version.");
        }
        try {
            return cache.loadOrRebuild(projectRoot, refresh, includeTests);
        } catch (UncheckedIOException e) {
            throw exceptionFactory.apply(e.getCause().getMessage());
        }
    }

    /**
     * Append the {@code "(skipped N unparseable file(s))"} suffix to a
     * user-facing message when the index has any skipped files.
     * Returns {@code message} unchanged otherwise. Centralized so the
     * wording stays consistent across services.
     */
    public static String withSkippedFilesSuffix(String message, ProjectIndex index) {
        List<String> skipped = index.skippedFiles();
        if (skipped.isEmpty()) return message;
        // recordSkippedFile stores "path: reason"; surface the paths so the
        // user can find the file rather than only seeing a count. Cap the
        // list to keep the message readable on a project with many bad files.
        int shown = Math.min(3, skipped.size());
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) names.append(", ");
            names.append(skippedPath(skipped.get(i)));
        }
        if (skipped.size() > shown) names.append(", …");
        return message + " (skipped " + skipped.size() + " unparseable file(s): "
                + names + ")";
    }

    /** The path half of a {@code "path: reason"} skipped-file entry. */
    private static String skippedPath(String entry) {
        int idx = entry.indexOf(": ");
        return idx >= 0 ? entry.substring(0, idx) : entry;
    }

    /**
     * Freshness metadata for the {@code index} block every tool result now
     * carries. {@code fingerprint} is the {@link IndexFingerprint} of the
     * sources the index was built from; {@code builtAt} is the build time in
     * ISO-8601 (or null when unknown). Together they let a caller see that a
     * process-lifetime cache entry may predate their edits, instead of the
     * tool silently returning a stale chain with no hint.
     */
    public static Map<String, Object> indexFreshness(ProjectIndex index) {
        Map<String, Object> out = new LinkedHashMap<>();
        String fingerprint = index == null ? null : index.fingerprint();
        out.put("fingerprint", fingerprint);
        out.put("builtAt", index == null || index.builtAtMillis() == 0
                ? null
                : java.time.Instant.ofEpochMilli(index.builtAtMillis()).toString());
        return out;
    }

    /**
     * Appends a compact freshness note to a user-facing message when the
     * index carries a fingerprint. The full fingerprint and build time are
     * in the {@code index} envelope block; this suffix is the at-a-glance
     * signal that the result may be stale after edits.
     */
    public static String withIndexSuffix(String message, ProjectIndex index) {
        if (index == null || index.fingerprint() == null) return message;
        String fp = index.fingerprint();
        String shortFp = fp.length() > 12 ? fp.substring(0, 12) : fp;
        String built = index.builtAtMillis() == 0
                ? "unknown"
                : java.time.Instant.ofEpochMilli(index.builtAtMillis()).toString();
        return message + " (index " + shortFp + "…, built " + built
                + "; pass refresh=true after editing sources)";
    }
}
