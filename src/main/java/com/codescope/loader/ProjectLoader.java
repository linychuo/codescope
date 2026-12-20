package com.codescope.loader;

import com.codescope.dependency.DependencyResolverFactory;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;

/** Locates Java source files, JRE jars, and a Maven classpath for a project root. */
public final class ProjectLoader {

    /**
     * Cap on directory-tree walks to prevent runaway scans in projects with
     * pathological depth (deeply-nested vendored deps, etc.).
     */
    private static final int MAX_DIRECTORY_DEPTH = 12;

    public record LoadResult(
            List<Path> sources,
            List<String> classpath,
            List<String> sourcepath,
            /**
             * The effective project root (the aggregator, when {@code projectRoot}
             * is a sub-module). File paths in the index are relativized against
             * this so they stay inside the indexed tree.
             */
            Path root) {}

    /**
     * Loads sources + classpath for a Maven project.
     *
     * Sources: every .java under any src/ directory.
     * Classpath: JRE modules + every dependency jar in pom.xml (transitive) +
     *            a small set of well-known DI/EE API jars that JDT needs to
     *            resolve bindings to {@code javax.inject.*} etc. when the
     *            project's pom doesn't declare them (e.g. CDI-style code
     *            that uses {@code Provider<T>} in a Spring project that
     *            gets {@code javax.inject} as a transitive dep at runtime,
     *            but where the dep doesn't appear in this module's pom).
     * Sourcepath: every src/&lt;...&gt;/java directory under the project, so JDT can
     *             resolve bindings across our own .java files.
     *
     * @param includeTests when {@code true}, include {@code src/.../test/java}
     *                     in sources and sourcepath; when {@code false},
     *                     only {@code src/.../main/java} is indexed.
     */
    public LoadResult load(Path projectRoot, boolean includeTests) throws IOException {
        // If --project points to a sub-module, walk up to the aggregator
        // so sibling modules' sources and dependencies are included.
        // See discoverEffectiveRoot.
        Path effective = discoverEffectiveRoot(projectRoot);
        List<Path> sources = collectSources(effective, includeTests);
        List<String> classpath = classpath(effective);
        List<String> sourcepath = collectSourceRoots(effective, includeTests);
        return new LoadResult(sources, usableClasspath(classpath), sourcepath, effective);
    }

    /**
     * Resolves the analysis classpath (Maven dependencies + JRE + bundled
     * fallback jars) without collecting sources. {@link
     * com.codescope.index.ProjectIndexCache} uses this to build its
     * fingerprint on a cache hit: the classpath must feed the key (so a
     * replaced jar invalidates it), but the sources are only needed to
     * build, so the source walk is skipped until a miss.
     */
    public static List<String> classpathOnly(Path projectRoot) throws IOException {
        return usableClasspath(classpath(discoverEffectiveRoot(projectRoot)));
    }

    private static List<String> classpath(Path effective) throws IOException {
        List<String> classpath = new ArrayList<>(
                DependencyResolverFactory.create(effective).resolve(effective));
        classpath.addAll(jreClasspath());
        classpath.addAll(wellKnownApiJars(classpath));
        return classpath;
    }

    /**
     * Keep only classpath entries JDT can consume: class directories and jar
     * files. Maven's dependency plugin puts a {@code .pom} on the classpath
     * for a dependency whose packaging is {@code pom} (BOM-style imports);
     * JDT tries to open it as a zip and logs a {@code ZipException} stack
     * trace for every parsed file, which floods stderr on a large
     * multi-module project. Such an entry carries no types, so dropping it
     * changes no binding.
     */
    static List<String> usableClasspath(List<String> entries) {
        List<String> out = new ArrayList<>(entries.size());
        for (String e : entries) {
            if (e == null || e.isBlank()) continue;
            if (Files.isDirectory(Path.of(e))
                    || e.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * Bundled fallback for standard API jars that are often used but rarely
     * declared in a project pom. JDT's binding resolver returns null for
     * a method invocation whose receiver type can't be resolved — that
     * silently drops the call edge, which makes
     * {@code trace_callers} stop one level above the dropped call. CDI-style
     * code is the common case: {@code @Inject Provider<X>} is everywhere in
     * JSR-330 / Jakarta EE codebases, and {@code javax.inject} frequently
     * arrives as a transitive runtime dep that the user-facing module's pom
     * doesn't list, so the dependency resolver never sees it.
     *
     * <p>Each entry is loaded from a classpath resource bundled inside
     * {@code codescope.jar} (no network, no system jars) and added only
     * if the project classpath doesn't already contain the corresponding
     * package — duplicating jars on the classpath is wasteful and can
     * confuse JDT's binding resolution.
     *
     * <p>Keep this list short. Every entry grows the codescope jar and
     * slows down classpath scans; only add APIs that show up in
     * real-world projects and that are too small to be worth a network
     * fetch.
     */
    private static List<String> wellKnownApiJars(List<String> projectClasspath) {
        List<String> out = new ArrayList<>();
        for (String[] entry : WELL_KNOWN_APIS) {
            String resource = entry[0];
            String pkgPrefix = entry[1];
            if (containsPackage(projectClasspath, pkgPrefix)) continue;
            Path extracted = extractBundledResource(resource);
            if (extracted != null) out.add(extracted.toString());
        }
        return out;
    }

    /**
     * Cache of resource-name → extracted-on-disk path. Each well-known
     * API jar is materialized exactly once per JVM, not once per
     * {@link #load} call — a long-running MCP server that indexes many
     * distinct projects would otherwise leave one temp file per project
     * behind (since {@code load} runs on every cache miss and on
     * explicit {@code refresh:true}). The file is held by this cache for
     * the JVM's lifetime and is also marked delete-on-exit as a
     * belt-and-braces measure.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Path> EXTRACTED_BUNDLED
            = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Copy a resource bundled inside {@code codescope.jar} out to a temp
     * file, returning the absolute path. JDT's classpath expects a real
     * file on disk (not a {@code jar:file:.../codescope.jar!/...} URL),
     * so we materialize the resource rather than passing the URL
     * through. Each unique {@code resource} is extracted at most once per
     * JVM (see {@link #EXTRACTED_BUNDLED}); repeat calls return the same
     * path. Returns null if the resource can't be found or written.
     */
    private static Path extractBundledResource(String resource) {
        return EXTRACTED_BUNDLED.computeIfAbsent(resource, ProjectLoader::extractFresh);
    }

    private static Path extractFresh(String resource) {
        ClassLoader cl = ProjectLoader.class.getClassLoader();
        try (java.io.InputStream in = cl.getResourceAsStream(resource)) {
            if (in == null) return null;
            Path tmp = Files.createTempFile("codescope-", "-" + resource);
            try {
                Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                // createTempFile succeeded but the copy failed: without this
                // the empty temp file would leak for the life of the JVM.
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best-effort
                }
                return null;
            }
            tmp.toFile().deleteOnExit();
            return tmp;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Cheap check: does any classpath entry (jar file or classes dir) contain
     * a class file under {@code pkgPrefix}? For jars, look for a directory
     * entry like {@code javax/inject/}; for class dirs, check the directory
     * directly. Used to decide whether to add the bundled fallback jar —
     * if the user already has it on the classpath (declared in pom, or via
     * a sibling module), don't duplicate.
     */
    private static boolean containsPackage(List<String> classpath, String pkgPrefix) {
        String pathPrefix = pkgPrefix.replace('.', '/');
        for (String entry : classpath) {
            try {
                if (entry.endsWith(".jar")) {
                    try (java.util.jar.JarFile jf = new java.util.jar.JarFile(entry)) {
                        if (jf.getEntry(pathPrefix + "/") != null) return true;
                    }
                } else {
                    Path p = Path.of(entry, pathPrefix);
                    if (Files.isDirectory(p)) return true;
                }
            } catch (IOException e) {
                // unreadable entry — skip
            }
        }
        return false;
    }

    /**
     * {@code [resource-on-codescope-classpath, java-package-prefix]}.
     * Each row is the bundled API jar plus the package we use to detect
     * whether the project already has it (avoid duplicating).
     */
    private static final String[][] WELL_KNOWN_APIS = {
            { "javax.inject-1.jar", "javax.inject" },
    };

    /**
     * Returns the directory that should be used as the effective project
     * root for indexing. If {@code projectRoot} contains a pom.xml that
     * has a {@code <parent>} reference (i.e. it is a sub-module), walk
     * up the chain to the aggregator — the nearest ancestor whose pom
     * has {@code <modules>...</modules>}. Otherwise, return
     * {@code projectRoot} unchanged.
     *
     * <p>This makes {@code --project} forgiving: pointing at any sub-module
     * gives the same view as pointing at the aggregator, so cross-module
     * call edges (e.g. {@code Helper.coreMethod} called by
     * {@code app.Entry.run}) are visible regardless of which directory the
     * user started from.
     *
     * <p>Bounded depth to defend against pathological
     * {@code relativePath} values; the loop is also self-terminating
     * because we only walk up, not sideways.
     */
    public static Path discoverEffectiveRoot(Path projectRoot) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return projectRoot;
        }
        Path current = projectRoot;
        for (int depth = 0; depth < MAX_PARENT_WALK_DEPTH; depth++) {
            Path pom = current.resolve("pom.xml");
            if (!Files.isRegularFile(pom)) {
                // No pom here — give up walking up.
                return current;
            }
            if (!hasParentSection(pom)) {
                // No <parent> in this pom — it's the aggregator (or a
                // standalone project). Stop here.
                return current;
            }
            // This pom has a <parent>. Try to find the parent directory.
            Path parentDir = resolveParentDirectory(current, pom);
            if (parentDir == null) {
                // Can't resolve parent — stop here so we don't guess.
                return current;
            }
            current = parentDir;
        }
        return current;
    }

    /**
     * Cap on the parent-pom walk to defend against cycles (e.g. a
     * {@code relativePath} that points at a child, or a circular
     * symbolic-link setup). 8 levels is more than enough for any real
     * Maven layout.
     */
    private static final int MAX_PARENT_WALK_DEPTH = 8;

    /** Opening {@code <parent>} tag, tolerant of attributes and line breaks. */
    private static final Pattern PARENT_TAG = Pattern.compile("<parent(?:\\s|>)");

    /** {@code <relativePath>}value{@code </relativePath>}, any whitespace. */
    private static final Pattern RELATIVE_PATH_TAG =
            Pattern.compile("<relativePath\\s*>(.*?)</relativePath>", Pattern.DOTALL);

    /** Self-closing {@code <relativePath/>} — Maven's "disable local lookup". */
    private static final Pattern RELATIVE_PATH_EMPTY =
            Pattern.compile("<relativePath\\s*/>");

    /** Lightweight check: does this pom declare a {@code <parent>}? */
    private static boolean hasParentSection(Path pom) {
        try {
            // Match against the whole document, not line by line: a legal
            // single-line pom starts with {@code <?xml} and would never have a
            // line that starts with {@code <parent>}. The lookahead excludes
            // {@code <parenthetical>} and matches the closing {@code >} too.
            return PARENT_TAG.matcher(Files.readString(pom, StandardCharsets.UTF_8)).find();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Resolve the parent directory for a child pom. Returns null if the
     * parent's location can't be determined — caller should stop the
     * walk-up rather than guess.
     *
     * <p>Maven's {@code <parent><relativePath>} default is
     * {@code ../pom.xml}, so we look one directory up first. If a
     * {@code relativePath} is specified, we follow it; if it points
     * outside the project tree or doesn't exist, we fall back to a
     * sibling search (a pom in any ancestor directory).
     */
    private static Path resolveParentDirectory(Path current, Path pom) {
        // An explicit <relativePath> wins over Maven's default of
        // ../pom.xml. Checking the default first (the previous behavior)
        // resolved the wrong aggregator when both existed.
        String rel = readRelativePath(pom);
        if (rel != null) {
            if (rel.isEmpty()) {
                // <relativePath/>: Maven disables the local filesystem
                // lookup. Do not fall back to the default ../pom.xml — the
                // parent is resolved from the repository instead.
                return null;
            }
            // relativePath is a path to the parent pom.xml (or its
            // directory). Maven treats values ending in "pom.xml" as
            // a file and others as a directory.
            Path resolved = current.resolve(rel).toAbsolutePath().normalize();
            // Defense against a hostile or malformed <relativePath>:
            //   - Absolute paths (e.g. "/etc/passwd") replace the
            //     receiver in Path.resolve(), letting the walk escape
            //     the project tree entirely.
            //   - Resolved paths that don't contain `current` mean we
            //     ended up sideways or below `current`, which a parent
            //     pom shouldn't.
            // Maven's documented contract is `relativePath` is relative
            // to the child module's directory; in any well-formed
            // project that means `current` is a descendant of the
            // resolved directory. Ignore anything that fails this
            // check and fall through to the default/fallback.
            Path dir = Files.isDirectory(resolved) ? resolved : resolved.getParent();
            if (dir != null && current.toAbsolutePath().normalize().startsWith(dir)
                    && Files.exists(resolved)) {
                return dir;
            }
        }
        // Default Maven relativePath: ../pom.xml
        Path defaultParent = current.getParent();
        if (defaultParent != null
                && Files.isRegularFile(defaultParent.resolve("pom.xml"))) {
            return defaultParent;
        }
        // Last resort: walk up to the nearest directory that has a
        // pom.xml without a <parent> (the aggregator). This handles
        // the case where relativePath is missing/wrong.
        Path ancestor = current.getParent();
        while (ancestor != null) {
            Path ancestorPom = ancestor.resolve("pom.xml");
            if (Files.isRegularFile(ancestorPom) && !hasParentSection(ancestorPom)) {
                return ancestor;
            }
            ancestor = ancestor.getParent();
        }
        return null;
    }

    /**
     * Extract the {@code <relativePath>} value from a child pom.
     *
     * @return the path text; {@code ""} for the self-closing
     *         {@code <relativePath/>} (Maven: disable the local lookup);
     *         or null when the element is absent (use the default
     *         {@code ../pom.xml}).
     */
    private static String readRelativePath(Path pom) {
        try {
            String content = Files.readString(pom, StandardCharsets.UTF_8);
            if (RELATIVE_PATH_EMPTY.matcher(content).find()) return "";
            Matcher m = RELATIVE_PATH_TAG.matcher(content);
            if (m.find()) {
                return m.group(1).trim();
            }
            return null;
        } catch (IOException e) {
            // ignore
        }
        return null;
    }

    /** Walks every src/ directory under the project (multi-module aware) and returns every .java file. */
    public static List<Path> collectSources(Path projectRoot, boolean includeTests) throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path root : collectSourceRoots0(projectRoot, includeTests)) {
            try (Stream<Path> s = Files.walk(root)) {
                s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .forEach(out::add);
            }
        }
        // Overlapping source roots (a pom-declared directory that contains a
        // walk-discovered one, or the same directory reached via both paths)
        // would otherwise yield the same file twice; the indexer would then
        // record duplicate declarations and call sites for it. De-duplicate
        // on the normalized path but keep the original path objects so the
        // caller's relative/absolute shape is preserved (JdtIndexer
        // relativizes against the root it is given).
        Set<String> seen = new java.util.HashSet<>();
        List<Path> deduped = new ArrayList<>(out.size());
        for (Path p : out) {
            if (seen.add(p.toAbsolutePath().normalize().toString())) deduped.add(p);
        }
        return deduped;
    }

    /** Every src/&lt;...&gt;/main/java directory under the project root (plus src/&lt;...&gt;/test/java when {@code includeTests}). */
    public static List<String> collectSourceRoots(Path projectRoot, boolean includeTests) {
        return collectSourceRoots0(projectRoot, includeTests).stream().map(Path::toString).toList();
    }

    private static List<Path> collectSourceRoots0(Path projectRoot, boolean includeTests) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(projectRoot)) return out;
        try (Stream<Path> s = Files.walk(projectRoot, MAX_DIRECTORY_DEPTH)) {
            s.filter(Files::isDirectory)
                    // we want a directory whose name is "java"
                    .filter(p -> p.getFileName().toString().equals("java"))
                    // whose parent is "main" (e.g. src/main/java, core/src/main/java,
                    // and annotation-processor outputs like
                    // target/generated-sources/annotations/main/java) — always
                    // included — or "test" (e.g. src/test/java) when the caller
                    // asked for test sources to be indexed.
                    .filter(p -> {
                        Path parent = p.getParent();
                        if (parent == null) return false;
                        String parentName = parent.getFileName().toString();
                        if (parentName.equals("main")) return true;
                        if (includeTests && parentName.equals("test")) return true;
                        return false;
                    })
                    // node_modules is the only path segment we still refuse to
                    // descend into wholesale. target/ and build/ used to be
                    // blanket-excluded here, but that hides real source roots
                    // under target/generated-sources/... (MapStruct, JAXB,
                    // Spring Data, etc.). Compiled bytecode dirs like
                    // target/classes are filtered out naturally by the .java
                    // extension check in collectSources, so we don't need
                    // a directory-level blacklist for them.
                    .filter(p -> !relativeSegmentEquals(p, projectRoot, "node_modules"))
                    .forEach(out::add);
        } catch (IOException e) {
            // best-effort
        }
        out.addAll(pomDeclaredSourceRoots(projectRoot, includeTests));
        // A pom-declared source directory is often the same as a
        // walk-discovered one (e.g. <sourceDirectory>src/main/java</sourceDirectory>);
        // de-duplicate so collectSources doesn't walk it twice. Keep the
        // original path objects (see collectSources).
        Set<String> seen = new java.util.HashSet<>();
        List<Path> deduped = new ArrayList<>(out.size());
        for (Path p : out) {
            if (seen.add(p.toAbsolutePath().normalize().toString())) deduped.add(p);
        }
        return deduped;
    }

    /**
     * Source roots a project declares in its pom via
     * {@code <build><sourceDirectory>} / {@code <testSourceDirectory>}.
     * The conventional {@code src/<...>/main/java} discovery covers the
     * default layout; this adds the non-standard ones Maven lets a project
     * configure. Every pom under the project is consulted, so a custom
     * source directory in any multi-module child is picked up too.
     */
    private static List<Path> pomDeclaredSourceRoots(Path projectRoot, boolean includeTests) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(projectRoot)) return out;
        try (Stream<Path> s = Files.walk(projectRoot, MAX_DIRECTORY_DEPTH)) {
            s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals("pom.xml"))
                    .filter(p -> !relativeSegmentEquals(p.getParent(), projectRoot, "target"))
                    // Match collectSourceRoots0: never descend into
                    // node_modules, so a frontend project's vendored poms do
                    // not contribute source roots.
                    .filter(p -> !relativeSegmentEquals(p.getParent(), projectRoot, "node_modules"))
                    .forEach(pom -> addDeclaredRoots(out, pom, includeTests));
        } catch (IOException e) {
            // best-effort
        }
        return out;
    }

    private static void addDeclaredRoots(List<Path> out, Path pom, boolean includeTests) {
        Path moduleDir = pom.getParent();
        if (moduleDir == null) return;
        // Normalize to absolute so ${project.basedir} substitution yields an
        // absolute path; a relative project root would otherwise double the
        // prefix when addIfDirectory resolves the declared root.
        moduleDir = moduleDir.toAbsolutePath().normalize();
        try (InputStream in = new FileInputStream(pom.toFile())) {
            Model model = new MavenXpp3Reader().read(in);
            // Property lookup must span the parent chain: the inherited
            // sourceDirectory string can reference a property declared in a
            // parent pom, which MavenXpp3Reader does not flatten into the
            // child model.
            Map<String, String> properties = new LinkedHashMap<>();
            copyProperties(model, properties);
            Build build = model.getBuild();
            String sourceDir = build != null ? build.getSourceDirectory() : null;
            String testSourceDir = build != null ? build.getTestSourceDirectory() : null;
            // Maven model inheritance: a child inherits the parent's build
            // settings when it doesn't declare its own. Walk the parent chain
            // (bounded) to pick up an inherited source directory; the
            // conventional src/main/java discovery still covers the default
            // layout, so this only matters for custom layouts in multi-module
            // projects.
            if (sourceDir == null || (includeTests && testSourceDir == null)) {
                Path current = moduleDir;
                Path currentPom = pom;
                for (int hop = 0; hop < MAX_PARENT_WALK_DEPTH; hop++) {
                    Path parentDir = resolveParentDirectory(current, currentPom);
                    if (parentDir == null) break;
                    Path parentPom = parentDir.resolve("pom.xml");
                    if (!Files.isRegularFile(parentPom)) break;
                    try (InputStream pin = new FileInputStream(parentPom.toFile())) {
                        Model parentModel = new MavenXpp3Reader().read(pin);
                        copyProperties(parentModel, properties);
                        Build parentBuild = parentModel.getBuild();
                        if (parentBuild != null) {
                            if (sourceDir == null) sourceDir = parentBuild.getSourceDirectory();
                            if (includeTests && testSourceDir == null) {
                                testSourceDir = parentBuild.getTestSourceDirectory();
                            }
                        }
                    } catch (Exception e) {
                        break;
                    }
                    current = parentDir;
                    currentPom = parentPom;
                    if (sourceDir != null && (!includeTests || testSourceDir != null)) break;
                }
            }
            addIfDirectory(out, moduleDir,
                    resolveModelValue(properties, sourceDir, moduleDir));
            if (includeTests) {
                addIfDirectory(out, moduleDir,
                        resolveModelValue(properties, testSourceDir, moduleDir));
            }
        } catch (Exception e) {
            // best-effort: a malformed pom shouldn't break source discovery
        }
    }

    /**
     * Copies a model's {@code <properties>} into {@code target} without
     * overwriting entries already present, so a child pom's declarations win
     * over the parent's.
     */
    private static void copyProperties(Model model, Map<String, String> target) {
        if (model == null || model.getProperties() == null) return;
        for (Map.Entry<Object, Object> e : model.getProperties().entrySet()) {
            target.putIfAbsent(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
    }

    private static void addIfDirectory(List<Path> out, Path base, String relative) {
        if (relative == null || relative.isBlank()) return;
        Path resolved = base.resolve(relative).toAbsolutePath().normalize();
        if (Files.isDirectory(resolved) && !out.contains(resolved)) out.add(resolved);
    }

    /**
     * Substitutes {@code ${...}} references from the accumulated module +
     * ancestor properties, falling back to the system properties and Maven's
     * built-in {@code project.basedir} / {@code basedir}.
     */
    private static String resolveModelValue(Map<String, String> properties, String value,
                                            Path moduleDir) {
        if (value == null) return null;
        Matcher m = Pattern.compile("\\$\\{([^}]+)\\}").matcher(value);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String replacement = properties.get(key);
            if (replacement == null) {
                if ("project.basedir".equals(key) || "basedir".equals(key)) {
                    replacement = moduleDir.toString();
                } else {
                    replacement = System.getProperty(key, "");
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static boolean relativeSegmentEquals(Path p, Path root, String segment) {
        if (root == null) return false;
        Path rel = root.relativize(p);
        for (Path part : rel) {
            if (part.toString().equals(segment)) return true;
        }
        return false;
    }

    /**
     * Returns the JRE jars needed for binding resolution.
     * Java 9+: lib/jrt-fs.jar (the system module image).
     * Java 8: lib/rt.jar + a couple others.
     */
    public static List<String> jreClasspath() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null) return List.of();
        List<String> cp = new ArrayList<>();

        Path jrt = Path.of(javaHome, "lib", "jrt-fs.jar");
        if (Files.isRegularFile(jrt)) {
            cp.add(jrt.toString());
            return cp;
        }

        for (String name : new String[]{"rt.jar", "resources.jar", "jsse.jar"}) {
            Path p = Path.of(javaHome, "lib", name);
            if (Files.isRegularFile(p)) cp.add(p.toString());
        }
        return cp;
    }
}
