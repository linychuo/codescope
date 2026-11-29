package com.codescope.dependency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class MvnCliDependencyResolverTest {

    @Test
    void throwsWhenNoPomFound(@TempDir Path tmp) {
        MvnCliDependencyResolver r = new MvnCliDependencyResolver();
        IOException e = assertThrows(IOException.class, () -> r.resolve(tmp));
        assertTrue(e.getMessage().contains("pom.xml"), "got: " + e.getMessage());
    }

    @Test
    void parsesClasspathOutput(@TempDir Path tmp) throws Exception {
        // Simulate the content that mvn dependency:build-classpath writes:
        // a colon-separated list of absolute jar paths.
        Path outputFile = tmp.resolve("classpath.out");
        Files.writeString(outputFile,
                "/home/user/.m2/repository/com/google/guava/guava/32.1.3/guava-32.1.3.jar"
                + File.pathSeparator
                + "/home/user/.m2/repository/org/junit/jupiter/junit-jupiter/5.10.3/junit-jupiter-5.10.3.jar");

        MvnCliDependencyResolver r = new MvnCliDependencyResolver();
        List<String> cp = r.parseClasspathFile(outputFile);
        assertEquals(2, cp.size(), "got: " + cp);
        assertTrue(cp.get(0).endsWith("guava-32.1.3.jar"));
        assertTrue(cp.get(1).endsWith("junit-jupiter-5.10.3.jar"));
    }

    @Test
    void emptyOutputReturnsEmptyList(@TempDir Path tmp) throws Exception {
        Path outputFile = tmp.resolve("empty.cp");
        Files.writeString(outputFile, "");

        MvnCliDependencyResolver r = new MvnCliDependencyResolver();
        List<String> cp = r.parseClasspathFile(outputFile);
        assertTrue(cp.isEmpty(), "expected empty, got: " + cp);
    }

    @Test
    void resolveMvnCommandDefaultsToMvn(@TempDir Path tmp) throws Exception {
        // No wrapper, no MAVEN_HOME -> returns "mvn" (or "mvn.cmd" on Windows)
        String cmd = MvnCliDependencyResolver.resolveMvnCommand(tmp);
        if (System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            assertEquals("mvn.cmd", cmd);
        } else {
            assertEquals("mvn", cmd);
        }
    }

    @Test
    void resolveMvnCommandFindsMvnwWrapper(@TempDir Path tmp) throws Exception {
        // Create a fake mvnw wrapper in the project root
        Path wrapper = tmp.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/bash\necho fake mvnw");
        wrapper.toFile().setExecutable(true);

        String cmd = MvnCliDependencyResolver.resolveMvnCommand(tmp);
        assertTrue(cmd.endsWith("mvnw"), "expected mvnw wrapper, got: " + cmd);
    }

    @Test
    void resolveMvnCommandFindsMvnwCmdOnWindows(@TempDir Path tmp) throws Exception {
        // Both mvnw and mvnw.cmd exist in the project root.
        Files.writeString(tmp.resolve("mvnw"), "#!/bin/bash");
        tmp.resolve("mvnw").toFile().setExecutable(true);
        Files.writeString(tmp.resolve("mvnw.cmd"), "@echo fake");

        String cmd = MvnCliDependencyResolver.resolveMvnCommand(tmp);
        // On Linux: should prefer mvnw over mvnw.cmd
        // On Windows: should prefer mvnw.cmd over mvnw
        boolean isWin = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
        if (isWin) {
            assertTrue(cmd.endsWith("mvnw.cmd"), "expected mvnw.cmd on Windows, got: " + cmd);
        } else {
            assertTrue(cmd.endsWith("mvnw"), "expected mvnw on Linux, got: " + cmd);
        }
    }

    @Test
    void buildCommandDropsEmptyExtraArgs(@TempDir Path tmp) throws Exception {
        // A leading/trailing space in -Dcodescope.mvn.args makes
        // String.split("\\s+") emit an empty first/last element; passing
        // that empty string through to Maven is at best ignored and at
        // worst a malformed invocation.
        System.setProperty("codescope.mvn.args", "  -gs   /tmp/settings.xml  ");
        try {
            List<String> cmd = new MvnCliDependencyResolver()
                    .buildCommand(tmp, tmp.resolve("cp.out"));
            assertFalse(cmd.contains(""), "command must not contain empty args: " + cmd);
            assertTrue(cmd.contains("-gs"), "got: " + cmd);
            assertTrue(cmd.contains("/tmp/settings.xml"), "got: " + cmd);
        } finally {
            System.clearProperty("codescope.mvn.args");
        }
    }

    @Test
    void resolveTimesOutWhenMavenRunsTooLong() throws Exception {
        // This test asserts the Maven invocation itself, so it needs a real
        // mvn; skip cleanly on a container/CI image without one.
        org.junit.jupiter.api.Assumptions.assumeTrue(isMvnAvailable(), "mvn not available");
        // A zero-second timeout forces the wait to expire immediately. The
        // fixture project's mvn invocation takes seconds, so this reliably
        // exercises the timeout path instead of a real build.
        System.setProperty("codescope.mvn.timeout", "0");
        // This test asserts the Maven invocation itself, so an entry another
        // test cached for the same fixture must not short-circuit it.
        ClasspathCache.clear();
        try {
            MvnCliDependencyResolver r = new MvnCliDependencyResolver();
            IOException e = assertThrows(IOException.class, () -> r.resolve(
                    Path.of("src/test/resources/fixture-project")));
            assertTrue(e.getMessage().contains("timed out"), "got: " + e.getMessage());
            assertTrue(e.getMessage().contains("CODESCOPE_MVN_ARGS"), "got: " + e.getMessage());
        } finally {
            System.clearProperty("codescope.mvn.timeout");
            ClasspathCache.clear();
        }
    }

    @Test
    void resolvesInFixtureProject() throws Exception {
        // Integration test: run against the fixture project (no deps, just
        // verify the mvn command succeeds and returns something).
        org.junit.jupiter.api.Assumptions.assumeTrue(isMvnAvailable(), "mvn not available");
        MvnCliDependencyResolver r = new MvnCliDependencyResolver();
        List<String> cp = r.resolve(Path.of("src/test/resources/fixture-project"));
        // The fixture project has no dependencies, so the classpath
        // should be empty or contain only the project's own output dir.
        assertNotNull(cp);
    }

    @Test
    void missingSiblingArtifactGetsInstallHint(@TempDir Path tmp) throws Exception {
        writeAggregator(tmp, "core", "app");
        // Mirrors the real Maven output for an aggregator module whose
        // sibling has not been installed into the local repository.
        String mavenOutput = "mvn dependency:build-classpath failed (exit=1): "
                + "[ERROR] Could not find artifact com.ex:core:jar:2.0 in central";
        IOException hint = MvnCliDependencyResolver.withSiblingInstallHint(
                new IOException(mavenOutput), tmp);
        // The original Maven output must survive, so the user can still see
        // which module failed.
        assertTrue(hint.getMessage().contains("Could not find artifact com.ex:core:jar:2.0"),
                "got: " + hint.getMessage());
        assertTrue(hint.getMessage().contains("模块 core"), "got: " + hint.getMessage());
        assertTrue(hint.getMessage().contains("mvn install -DskipTests"), "got: " + hint.getMessage());
    }

    @Test
    void missingExternalArtifactGetsConditionalHint(@TempDir Path tmp) throws Exception {
        writeAggregator(tmp, "core", "app");
        String mavenOutput = "[ERROR] Could not find artifact org.acme:nope:jar:1.0 in central";
        IOException hint = MvnCliDependencyResolver.withSiblingInstallHint(
                new IOException(mavenOutput), tmp);
        assertTrue(hint.getMessage().contains("org.acme:nope"), "got: " + hint.getMessage());
        // Not one of the aggregator's modules, so the hint must stay
        // conditional rather than claiming a module mapping.
        assertTrue(hint.getMessage().contains("兄弟模块"), "got: " + hint.getMessage());
        assertFalse(hint.getMessage().contains("模块 org.acme"), "got: " + hint.getMessage());
    }

    @Test
    void cachedFailureWordingStillGetsInstallHint(@TempDir Path tmp) throws Exception {
        writeAggregator(tmp, "core", "app");
        // Once a failed lookup is cached in ~/.m2 (*.lastUpdated), Maven
        // prints this instead of "Could not find artifact", and the common
        // way users hit it is a fresh clone of an aggregator.
        String mavenOutput = "mvn dependency:build-classpath failed (exit=1): "
                + "[ERROR] com.ex:core:jar:3.0 was not found in "
                + "https://repo.maven.apache.org/maven2 during a previous attempt. "
                + "This failure was cached in the local repository";
        IOException hint = MvnCliDependencyResolver.withSiblingInstallHint(
                new IOException(mavenOutput), tmp);
        assertTrue(hint.getMessage().contains("模块 core"), "got: " + hint.getMessage());
        assertTrue(hint.getMessage().contains("mvn install -DskipTests"), "got: " + hint.getMessage());
    }

    @Test
    void projectCoordinatesOnSameLineDoNotShadowTheMissingArtifact(@TempDir Path tmp) throws Exception {
        writeAggregator(tmp, "core", "app");
        // Maven sometimes keeps "Could not resolve dependencies for project
        // com.ex:app:jar:3.0" on the same line as the missing artifact; the
        // project's own coordinates must not be mistaken for the dependency.
        String mavenOutput = "[ERROR] Failed to execute goal on project app: Could not resolve "
                + "dependencies for project com.ex:app:jar:3.0: Could not find artifact "
                + "com.ex:core:jar:3.0 in central";
        IOException hint = MvnCliDependencyResolver.withSiblingInstallHint(
                new IOException(mavenOutput), tmp);
        assertTrue(hint.getMessage().contains("模块 core"), "got: " + hint.getMessage());
        assertFalse(hint.getMessage().contains("模块 app"), "got: " + hint.getMessage());
    }

    @Test
    void unresolvedListWordingGetsInstallHint(@TempDir Path tmp) throws Exception {
        writeAggregator(tmp, "core", "app");
        String mavenOutput = "[ERROR] The following artifacts could not be resolved: "
                + "com.ex:core:jar:3.0 (compile)";
        IOException hint = MvnCliDependencyResolver.withSiblingInstallHint(
                new IOException(mavenOutput), tmp);
        assertTrue(hint.getMessage().contains("模块 core"), "got: " + hint.getMessage());
        assertTrue(hint.getMessage().contains("mvn install -DskipTests"), "got: " + hint.getMessage());
    }

    @Test
    void timeoutGetsProxyHint() {
        // On a fresh machine the usual cause is a stalled dependency
        // download, so the timeout message must say what to do about it.
        IOException e = MvnCliDependencyResolver.withTimeoutHint(
                new IOException("mvn dependency:build-classpath timed out after 600s"));
        assertTrue(e.getMessage().contains("timed out after 600s"), "got: " + e.getMessage());
        assertTrue(e.getMessage().contains("CODESCOPE_MVN_ARGS"), "got: " + e.getMessage());
        assertTrue(e.getMessage().contains("-gs"), "got: " + e.getMessage());
    }

    @Test
    void nonTimeoutFailureIsReturnedUnchangedByTimeoutHint() {
        IOException original = new IOException(
                "mvn dependency:build-classpath failed (exit=1): COMPILATION ERROR");
        assertSame(original, MvnCliDependencyResolver.withTimeoutHint(original));
    }

    @Test
    void nonDependencyFailureIsReturnedUnchanged(@TempDir Path tmp) throws Exception {
        writeAggregator(tmp, "core", "app");
        IOException original = new IOException(
                "mvn dependency:build-classpath failed (exit=1): COMPILATION ERROR");
        // Timeouts, interrupts and build errors carry no coordinates; adding
        // an install hint there would be noise.
        assertSame(original, MvnCliDependencyResolver.withSiblingInstallHint(original, tmp));
    }

    /** Writes a minimal aggregator pom plus one pom per named module. */
    private static void writeAggregator(Path root, String... modules) throws Exception {
        StringBuilder mods = new StringBuilder();
        for (String m : modules) {
            mods.append("<module>").append(m).append("</module>");
            Path dir = root.resolve(m);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("pom.xml"),
                    "<project><modelVersion>4.0.0</modelVersion>"
                            + "<groupId>com.ex</groupId><artifactId>" + m + "</artifactId>"
                            + "<version>2.0</version></project>");
        }
        Files.writeString(root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>com.ex</groupId><artifactId>root</artifactId>"
                        + "<version>2.0</version><packaging>pom</packaging>"
                        + "<modules>" + mods + "</modules></project>");
    }

    /**
     * True when a usable {@code mvn} is reachable via {@code MAVEN_HOME} or
     * {@code PATH}. The two integration tests shell out to Maven, so they
     * must skip (not fail) on a container/CI image without it.
     */
    private static boolean isMvnAvailable() {
        String mavenHome = System.getenv("MAVEN_HOME");
        if (mavenHome != null && !mavenHome.isBlank()) {
            if (Files.isRegularFile(Path.of(mavenHome, "bin", "mvn"))
                    || Files.isRegularFile(Path.of(mavenHome, "bin", "mvn.cmd"))) return true;
        }
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(File.pathSeparator)) {
            if (Files.isRegularFile(Path.of(dir, "mvn"))
                    || Files.isRegularFile(Path.of(dir, "mvn.cmd"))) return true;
        }
        return false;
    }
}
