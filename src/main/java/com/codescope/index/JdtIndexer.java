package com.codescope.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.dom.AST;
import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.CompilationUnit;

/** Walks Java source files and produces a {@link ProjectIndex}. */
public final class JdtIndexer {

    /**
     * @param sources   absolute paths to .java files
     * @param classpath absolute paths to jars / class dirs passed to ASTParser
     * @param sourcepath absolute paths to source roots (empty is fine)
     * @param projectRoot absolute path of project root, used to relativize file paths
     */
    public ProjectIndex build(List<Path> sources,
                              List<String> classpath,
                              List<String> sourcepath,
                              Path projectRoot) {
        return build(sources, classpath, sourcepath, projectRoot, false);
    }

    /**
     * As {@link #build(List, List, List, Path)}, with the
     * {@code includeTests} flag that the Java source walk already obeys:
     * mapper XML under {@code src/<...>/test/resources} is indexed only
     * when it is true (issue #9 follow-up).
     */
    public ProjectIndex build(List<Path> sources,
                              List<String> classpath,
                              List<String> sourcepath,
                              Path projectRoot,
                              boolean includeTests) {
        ProjectIndex index = new ProjectIndex();
        // Remember the root the loader passed (the effective/aggregator root)
        // so the service layer can resolve the index's relative paths for
        // source snippets even when --project pointed at a sub-module.
        index.setRoot(projectRoot == null ? null : projectRoot.toString());

        // MyBatis mapper XML (issue #9 item 4): the XML is the
        // implementation of a mapper interface method, so index its
        // statements alongside the Java sources. Scanned before the
        // early return so an XML-only project still gets its statements;
        // independent of the Java bindings, so it needs no parse pass.
        new MapperXmlIndexer(index, projectRoot).index(includeTests);

        if (sources.isEmpty()) return index;

        String[] cp = classpath.toArray(new String[0]);
        String[] sp = sourcepath.toArray(new String[0]);
        // Match the read charset (UTF-8) above. Passing null falls back to
        // the JVM default charset, which on a non-UTF-8 host (Windows CI,
        // legacy GBK locales) makes JDT re-decode sourcepath reads with a
        // different charset than the reader, corrupting identifiers and
        // silently dropping call edges. The encoding names array must have
        // the same length as the sourcepath array — JDT rejects mismatches
        // — so fill per-entry, leaving an empty array when sourcepath is
        // empty (the main file's encoding comes from setSource's char[],
        // not from this array).
        String[] encodingNames = new String[sp.length];
        java.util.Arrays.fill(encodingNames, "UTF-8");

        // Java 21 virtual thread per file: parsing is mostly CPU (AST build)
        // but each task also does file I/O (readString) and JDT binding
        // resolution, which can block on classpath jars. Virtual threads let
        // us spawn one per file without capping concurrency at available
        // cores, and the executor's close() blocks until all complete.
        //
        // The parse concurrency is bounded: every in-flight file holds its
        // AST plus JDT's resolved bindings, so an unbounded one-thread-per-file
        // pool grows memory with the project size. The bound keeps the live
        // set flat; the I/O-bound parts (file read, classpath jars) still
        // overlap. Measured on a 1406-file project: ~660 MB peak either way,
        // so this is a scalability guard rather than a tuned optimum.
        int parseConcurrency = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
        java.util.concurrent.Semaphore parsePermits = new java.util.concurrent.Semaphore(parseConcurrency);
        // Cancellation: MCP's notifications/cancelled interrupts the worker
        // thread, but the parse runs on pool threads, so the caller's
        // interrupt is observed through this flag + a direct check.
        java.util.concurrent.atomic.AtomicBoolean cancelFlag =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread caller = Thread.currentThread();
        java.util.function.BooleanSupplier cancelled =
                () -> cancelFlag.get() || caller.isInterrupted();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(sources.size());
            for (Path src : sources) {
                futures.add(pool.submit(() -> {
                    if (cancelled.getAsBoolean()) {
                        throw new BuildCancelledException("index build interrupted");
                    }
                    try {
                        parsePermits.acquire();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    try {
                        parseFile(src, cp, sp, encodingNames, projectRoot, index, cancelled);
                    } finally {
                        parsePermits.release();
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cancelFlag.set(true);
                    for (Future<?> g : futures) g.cancel(true);
                    throw new BuildCancelledException("index build interrupted", e);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    // parseFile catches its own RuntimeExceptions and records
                    // them via recordSkippedFile. If a real Error (OOM, etc.)
                    // escapes, let it propagate — silently swallowing it would
                    // mask a memory issue as a missing-file problem.
                    if (cause instanceof BuildCancelledException) {
                        cancelFlag.set(true);
                        for (Future<?> g : futures) g.cancel(true);
                        throw (BuildCancelledException) cause;
                    }
                    if (cause instanceof Error err) throw err;
                    // Otherwise assume the parseFile path already recorded it.
                }
            }
        }
        if (cancelFlag.get() || Thread.currentThread().isInterrupted()) {
            throw new BuildCancelledException("index build interrupted");
        }
        // Reverse-type-hierarchy pass: every virtual-dispatch method
        // declared on a type T is also method-hierarchy-related to
        // any same-named, same-arity method declared on a subtype of
        // T. The forward recordMethodHierarchy walk (driven by
        // JDT's binding-side supertype traversal) misses some edges
        // — most notably the "interface extends abstract class"
        // case, where the implementing interface's
        // binding.getInterfaces() returns empty even though the AST
        // exposes the abstract supertype as a superInterfaceType.
        // By the time we get here, the type hierarchy is fully
        // populated from the AST walk, so we can repair missing edges
        // deterministically: for each declared method M, find all
        // subtypes of M.declaringClass and look for a same-named,
        // same-arity method on each. The gate uses the per-method
        // modifier bitmask recorded at declaration time so we never
        // link private or static methods (which are not virtual
        // dispatch — see ProjectIndex.recordMethodDeclarationModifiers).
        new MethodHierarchyExtractor(index).repairMethodHierarchy();
        return index;
    }

    private void parseFile(Path src, String[] cp, String[] sp, String[] encodingNames,
                           Path projectRoot, ProjectIndex index,
                           java.util.function.BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new BuildCancelledException("index build interrupted");
        }
        char[] content;
        try {
            content = Files.readString(src, StandardCharsets.UTF_8).toCharArray();
        } catch (IOException | RuntimeException e) {
            // RuntimeException (SecurityException, a buggy FileSystemProvider,
            // ...) must be recorded too: build() only rethrows Errors from
            // parseFile, so an uncaught RuntimeException here would silently
            // drop the file with no skipped-files diagnostic.
            index.recordSkippedFile(src.toString(), "read error: " + e.getMessage());
            return;
        }

        ASTParser parser = ASTParser.newParser(AST.getJLSLatest());
        parser.setSource(content);
        parser.setUnitName(src.toString());
        parser.setEnvironment(cp, sp, encodingNames, true);
        parser.setResolveBindings(true);
        parser.setBindingsRecovery(true);
        parser.setKind(ASTParser.K_COMPILATION_UNIT);
        // Pin the language level to the newest the bundled JDT supports.
        // Left at the compiler baseline (Java 1.8), the parser rejects
        // records, var, text blocks, switch expressions, sealed types and
        // every other post-8 construct as a syntax error — the file is
        // then silently dropped, so its declarations, symbols and call
        // edges never reach the index. Parsing with a higher level is a
        // superset of the project's own level, so it is safe for older
        // sources too.
        Map<String, String> compilerOptions = JavaCore.getOptions();
        String compliance = JavaCore.latestSupportedJavaVersion();
        compilerOptions.put(JavaCore.COMPILER_COMPLIANCE, compliance);
        compilerOptions.put(JavaCore.COMPILER_SOURCE, compliance);
        compilerOptions.put(JavaCore.COMPILER_CODEGEN_TARGET_PLATFORM, compliance);
        // Accept preview language features for the pinned level. Without
        // this a project using them would have those files dropped as
        // syntax errors. Preview use only produces warnings, which the
        // indexer ignores (it only checks for a null AST).
        compilerOptions.put(JavaCore.COMPILER_PB_ENABLE_PREVIEW_FEATURES, JavaCore.ENABLED);
        parser.setCompilerOptions(compilerOptions);

        CompilationUnit cu;
        try {
            cu = (CompilationUnit) parser.createAST(null);
        } catch (RuntimeException e) {
            index.recordSkippedFile(src.toString(), "parse error: " + e.getMessage());
            return;
        }
        if (cu == null) {
            index.recordSkippedFile(src.toString(), "AST was null");
            return;
        }

        String relPath;
        try {
            relPath = relativize(src, projectRoot);
        } catch (IllegalArgumentException e) {
            index.recordSkippedFile(src.toString(), "path relativization failed: " + e.getMessage());
            return;
        }
        try {
            MethodHierarchyExtractor hierarchy = new MethodHierarchyExtractor(index);
            cu.accept(new CallSiteVisitor(index, hierarchy, relPath, cancelled));
        } catch (BuildCancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            // The visitor itself doesn't throw, but JDT's binding recovery
            // can throw a RuntimeException deep in a BindingResolver
            // callback when a project's source path is misconfigured.
            // The parse phase already returned a (possibly partial) AST;
            // record the failure and let the index carry on without this
            // file's contributions.
            index.recordSkippedFile(src.toString(), "visit error: " + e.getMessage());
        }
    }

    private static String relativize(Path file, Path root) {
        if (root == null) return file.toString();
        // Path#relativize only throws for an absolute/relative mismatch or
        // different filesystem roots; for a file outside `root` on the same
        // filesystem it returns a ".."-prefixed path rather than throwing.
        // Let a real throw surface to the skipped-files record instead of
        // masking it with an absolute path. Callers pass the effective
        // project root (ProjectLoader.LoadResult#root) so normal sources
        // stay inside the indexed tree.
        return root.relativize(file).toString();
    }
}
