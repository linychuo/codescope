package com.codescope.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Direct unit tests for {@link FindSymbolsService}. Covers the JSON
 * envelope, the indexer's symbol-population paths (types, methods,
 * constructors, regular fields, record components, enum constants), the
 * kind filter, the substring search, the limit cap, and the cache +
 * refresh wiring.
 */
class FindSymbolsServiceTest {

    private static final Path FIXTURE = Path.of("src/test/resources/fixture-project");

    @Test
    void searchByNameReturnsTypeSymbol() throws Exception {
        // The class Target is declared at Target.java:4 — verify the
        // envelope shape and that container is null for a top-level type.
        FindSymbolsService svc = new FindSymbolsService();
        String json = svc.findSymbolsJson("Target", "class", FIXTURE, false,
                false, FindSymbolsService.DEFAULT_LIMIT);
        JsonNode tree = new ObjectMapper().readTree(json);

        assertEquals("Target", tree.path("query").asText());
        assertEquals("class", tree.path("kind").asText());
        assertEquals("ok", tree.path("status").asText());

        JsonNode syms = tree.path("symbols");
        assertTrue(syms.isArray());
        assertEquals(1, syms.size(), "expected 1 class, got: " + syms);

        JsonNode target = syms.get(0);
        assertEquals("Target", target.path("name").asText());
        assertEquals("class", target.path("kind").asText());
        assertEquals("com.example.Target", target.path("fqn").asText());
        assertTrue(target.path("container").isNull(),
                "top-level class should have null container, got: " + target);
        assertEquals("src/main/java/com/example/Target.java", target.path("file").asText());
        // Target is declared at line 4 (line 3 is the Javadoc); we report
        // the type-name line, not the Javadoc line.
        assertEquals(4, target.path("line").asInt());
        assertTrue(target.path("signature").isNull());
        // Issue #9: the declaration line text.
        assertEquals("public class Target {", target.path("snippet").asText(),
                "symbol snippet should be the declaration line, got: " + target);
        // Issue #9: the match annotation. "Target" is an exact match.
        assertEquals("exact", target.path("match").path("type").asText());
        assertFalse(target.path("match").path("case_differs").asBoolean());
    }

    @Test
    void searchIsCaseInsensitive() throws Exception {
        // "TARGET" should match the class Target just like "Target" does.
        FindSymbolsService svc = new FindSymbolsService();
        String json = svc.findSymbolsJson("TARGET", "class", FIXTURE, false,
                false, FindSymbolsService.DEFAULT_LIMIT);
        JsonNode syms = new ObjectMapper().readTree(json).path("symbols");
        assertEquals(1, syms.size(), "case-insensitive substring failed: " + syms);
        assertEquals("com.example.Target", syms.get(0).path("fqn").asText());
    }

    @Test
    void matchAnnotationMarksCaseDifference() throws Exception {
        // Issue #9 (标注差异): "TARGET" matches the class Target only by
        // case, and the annotation must say so rather than looking like an
        // exact hit.
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode syms = new ObjectMapper().readTree(
                svc.findSymbolsJson("TARGET", "class", FIXTURE, false, false,
                        FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertEquals(1, syms.size(), "case-insensitive substring failed: " + syms);
        JsonNode match = syms.get(0).path("match");
        assertEquals("case_insensitive", match.path("type").asText());
        assertEquals("Target", match.path("matched").asText(),
                "matched text keeps the name's own casing");
        assertTrue(match.path("case_differs").asBoolean());
        assertEquals(0, match.path("distance").asInt());
    }

    @Test
    void substringMatchAnnotatesTheMatchedText() throws Exception {
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode syms = new ObjectMapper().readTree(
                svc.findSymbolsJson("arget", "class", FIXTURE, false, false,
                        FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertEquals(1, syms.size(), "substring should match Target: " + syms);
        JsonNode match = syms.get(0).path("match");
        assertEquals("substring", match.path("type").asText());
        assertEquals("arget", match.path("matched").asText());
        assertFalse(match.path("case_differs").asBoolean());
    }

    @Test
    void fuzzyMatchingIsOptInAndAnnotated() throws Exception {
        // Issue #9 (模糊): typo tolerance is off by default and, when on,
        // the hit is annotated with the edit distance.
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode without = new ObjectMapper().readTree(
                svc.findSymbolsJson("Targt", "class", FIXTURE, false, false,
                        FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertTrue(without.isEmpty(), "fuzzy must be off by default, got: " + without);

        JsonNode with = new ObjectMapper().readTree(
                svc.findSymbolsJson("Targt", "class", FIXTURE, false, false,
                        FindSymbolsService.DEFAULT_LIMIT, true)).path("symbols");
        boolean found = false;
        for (JsonNode s : with) {
            if ("com.example.Target".equals(s.path("fqn").asText())) {
                found = true;
                assertEquals("fuzzy", s.path("match").path("type").asText());
                assertEquals(1, s.path("match").path("distance").asInt());
            }
        }
        assertTrue(found, "fuzzy should match Target from 'Targt', got: " + with);
    }

    @Test
    void totalAndOffsetAreReported() throws Exception {
        // Issue #9 follow-up: find_symbols pages like find_call_sites —
        // `total` reports the full match count and `offset` skips matches
        // after the stable sort.
        FindSymbolsService svc = new FindSymbolsService();
        String first = svc.findSymbolsJson("leaf", "method", FIXTURE, false, false, 1, 0, false);
        JsonNode t1 = new ObjectMapper().readTree(first);
        int total = t1.path("total").asInt();
        assertTrue(total >= 2, "expected several leaf methods, got: " + t1);
        assertEquals(1, t1.path("symbols").size(), "limit=1 must cap the window, got: " + t1);
        assertTrue(t1.path("message").asText().contains("of " + total),
                "a truncated window must say so, got: " + t1.path("message").asText());

        String second = svc.findSymbolsJson("leaf", "method", FIXTURE, false, false, 1, 1, false);
        JsonNode t2 = new ObjectMapper().readTree(second);
        assertEquals(total, t2.path("total").asInt(), "total must be window-independent");
        assertEquals(1, t2.path("symbols").size());
        assertNotEquals(t1.path("symbols").get(0).path("fqn").asText(),
                t2.path("symbols").get(0).path("fqn").asText(),
                "offset=1 must page to a different match");
    }

    @Test
    void negativeOffsetIsRejected() {
        FindSymbolsService svc = new FindSymbolsService();
        assertThrows(FindSymbolsService.FindSymbolsException.class,
                () -> svc.findSymbolsJson("x", null, FIXTURE, false, false, 10, -1, false));
    }

    @Test
    void mapperSqlContentIsSearchable() throws Exception {
        // Issue #9 follow-up: mapper statements are searchable by SQL body,
        // not only by statement id.
        Path tmp = Files.createTempDirectory("codescope-fs-sql-");
        try {
            copyDir(FIXTURE, tmp);
            Files.createDirectories(tmp.resolve("src/main/resources/com/example"));
            Files.writeString(tmp.resolve("src/main/java/com/example/SqlMapper.java"), """
                    package com.example;
                    public interface SqlMapper { String findUser(); }
                    """);
            Files.writeString(tmp.resolve("src/main/resources/com/example/SqlMapper.xml"), """
                    <?xml version="1.0"?>
                    <mapper namespace="com.example.SqlMapper">
                      <select id="findUser" resultType="String">SELECT * FROM app_user</select>
                    </mapper>
                    """);

            FindSymbolsService svc = new FindSymbolsService();
            String json = svc.findSymbolsJson("app_user", "mapper-statement",
                    tmp, true, false, 100, 0, false);
            JsonNode syms = new ObjectMapper().readTree(json).path("symbols");
            assertEquals(1, syms.size(), "SQL content search must find the statement, got: " + syms);
            assertEquals("detail", syms.get(0).path("match").path("field").asText());
            assertTrue(syms.get(0).path("match").path("matched").asText().contains("app_user"));
            assertTrue(syms.get(0).path("detail").asText().contains("SELECT * FROM app_user"));
        } finally {
            deleteRecursively(tmp);
        }
    }

    @Test
    void substringSearchMatchesAcrossNames() throws Exception {
        // "lea" should match every method whose name contains "lea"
        // (leaf, leafWithArg, distanceFromOrigin) plus possibly other
        // identifiers. We just check the count is non-zero and includes
        // the two Target methods we know about.
        FindSymbolsService svc = new FindSymbolsService();
        String json = svc.findSymbolsJson("leaf", null, FIXTURE, false,
                false, FindSymbolsService.DEFAULT_LIMIT);
        JsonNode syms = new ObjectMapper().readTree(json).path("symbols");
        List<String> fqns = new ArrayList<>();
        for (JsonNode s : syms) fqns.add(s.path("fqn").asText());
        // Both leaf and leafWithArg in Target should match.
        assertTrue(fqns.contains("com.example.Target#leaf/0"),
                "expected leaf/0 in matches, got: " + fqns);
        assertTrue(fqns.contains("com.example.Target#leafWithArg/1"),
                "expected leafWithArg/1 in matches, got: " + fqns);
    }

    @Test
    void kindFilterSeparatesTypeFromField() throws Exception {
        // "Target" matches both the class Target and the field `target`
        // declared in Mid. With kind=class, only the class comes back.
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode all = new ObjectMapper().readTree(
                svc.findSymbolsJson("Target", null, FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertTrue(all.size() >= 2, "expected class+field, got: " + all);

        JsonNode classes = new ObjectMapper().readTree(
                svc.findSymbolsJson("Target", "class", FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertEquals(1, classes.size(), "kind=class should narrow to 1: " + classes);
        assertEquals("class", classes.get(0).path("kind").asText());

        JsonNode fields = new ObjectMapper().readTree(
                svc.findSymbolsJson("Target", "field", FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertEquals(1, fields.size(), "kind=field should narrow to 1: " + fields);
        assertEquals("field", fields.get(0).path("kind").asText());
        assertEquals("com.example.Mid.target", fields.get(0).path("fqn").asText());
        assertEquals("com.example.Mid", fields.get(0).path("container").asText());
    }

    @Test
    void regularClassFieldIsIndexed() throws Exception {
        // Cycle.self, Mid.target, Top.mid, SideBranch.top — all regular
        // class fields declared with FieldDeclaration. Query for a unique
        // fragment of each name and verify the field is found.
        FindSymbolsService svc = new FindSymbolsService();

        // Cycle.self — query "self" matches only this field
        JsonNode self = new ObjectMapper().readTree(
                svc.findSymbolsJson("self", "field", FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        List<String> selfFqns = toFqns(self);
        assertTrue(selfFqns.contains("com.example.Cycle.self"),
                "expected Cycle.self, got: " + selfFqns);

        // Top.mid — query "mid" matches this field by name
        JsonNode mid = new ObjectMapper().readTree(
                svc.findSymbolsJson("mid", "field", FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        List<String> midFqns = toFqns(mid);
        assertTrue(midFqns.contains("com.example.Top.mid"),
                "expected Top.mid, got: " + midFqns);
    }

    @Test
    void enumConstantsAreIndexedAsFields() throws Exception {
        // Kind { ALPHA, BETA, GAMMA } — enum constants are
        // EnumConstantDeclaration, not FieldDeclaration. Verify the
        // indexer picks them up.
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode syms = new ObjectMapper().readTree(
                svc.findSymbolsJson("ALPHA", null, FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        List<String> fqns = toFqns(syms);
        assertTrue(fqns.contains("com.example.Kind.ALPHA"),
                "expected Kind.ALPHA, got: " + fqns);
    }

    @Test
    void enumAndRecordAndAnnotationKindsAreRecorded() throws Exception {
        // For each special-form type, search by its name with no kind
        // filter and verify the matching symbol has the right kind.
        // We don't search with kind=class because Point is a record,
        // not a class — the kind filter would exclude it.
        //
        // The parser is pinned to a modern compliance level (see
        // JdtIndexer.parseFile), so top-level records are visited as
        // RecordDeclaration and indexed like any other type. The record
        // assertions live in CallChainAnalyzerTest
        // (#recordDeclarationAndMethodsAreIndexed / #recordTypeIsSearchable);
        // here we cover the enum and annotation kinds.
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode k = new ObjectMapper().readTree(
                svc.findSymbolsJson("Kind", null, FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        assertTrue(toFqns(k).contains("com.example.Kind"),
                "expected Kind in matches, got: " + k);
        assertEquals("enum", k.get(0).path("kind").asText());

        JsonNode m = new ObjectMapper().readTree(
                svc.findSymbolsJson("Marker", null, FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        boolean foundAnnotation = false;
        for (JsonNode s : m) {
            if ("com.example.Marker".equals(s.path("fqn").asText())
                    && "annotation".equals(s.path("kind").asText())) {
                foundAnnotation = true;
                break;
            }
        }
        assertTrue(foundAnnotation, "expected Marker annotation kind, got: " + m);
    }

    @Test
    void constructorSymbolIsRecorded() throws Exception {
        // The fixture's classes have only implicit default constructors,
        // which JDT does NOT expose as MethodDeclaration nodes in the
        // AST (and therefore not in our symbol table). To exercise the
        // constructor-recording path we add a class with an explicit
        // constructor to a tmp project.
        Path tmp = Files.createTempDirectory("codescope-fs-ctor-");
        try {
            copyDir(FIXTURE, tmp);
            String src = """
                    package com.example;
                    public class WithCtor {
                        public WithCtor() { this(0); }
                        public WithCtor(int n) { System.out.println(n); }
                    }
                    """;
            Files.writeString(tmp.resolve("src/main/java/com/example/WithCtor.java"), src);

            FindSymbolsService svc = new FindSymbolsService();
            JsonNode syms = new ObjectMapper().readTree(
                    svc.findSymbolsJson("WithCtor", "constructor", tmp, true,
                            false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
            List<String> fqns = toFqns(syms);
            // JDT gives the constructor MethodDeclaration the class
            // simple name (not "<init>"). WithCtor has 2 explicit
            // constructors (arity 0 and 1), so we expect both.
            assertTrue(fqns.contains("com.example.WithCtor#WithCtor/0"),
                    "expected WithCtor#WithCtor/0, got: " + fqns);
            assertTrue(fqns.contains("com.example.WithCtor#WithCtor/1"),
                    "expected WithCtor#WithCtor/1, got: " + fqns);
        } finally {
            deleteRecursively(tmp);
        }
    }

    @Test
    void methodSymbolCarriesContainerAndSignature() throws Exception {
        // Target.leaf has 0 params. FQN is com.example.Target#leaf/0,
        // container is com.example.Target, signature is the empty param
        // list (we surface it so a search hit tells you which overload).
        FindSymbolsService svc = new FindSymbolsService();
        JsonNode syms = new ObjectMapper().readTree(
                svc.findSymbolsJson("leaf", "method", FIXTURE, false,
                        false, FindSymbolsService.DEFAULT_LIMIT)).path("symbols");
        JsonNode leaf = null;
        for (JsonNode s : syms) {
            if ("com.example.Target#leaf/0".equals(s.path("fqn").asText())) {
                leaf = s;
                break;
            }
        }
        assertNotNull(leaf, "expected leaf/0 method, got: " + syms);
        assertEquals("com.example.Target", leaf.path("container").asText());
        assertEquals("", leaf.path("signature").asText(),
                "zero-arg method should have empty signature string");
    }

    @Test
    void noMatchReturnsEmptyArrayWithDiagnostic() throws Exception {
        FindSymbolsService svc = new FindSymbolsService();
        String json = svc.findSymbolsJson("nonexistent_xyzzy", null, FIXTURE, false,
                false, FindSymbolsService.DEFAULT_LIMIT);
        JsonNode tree = new ObjectMapper().readTree(json);
        assertEquals("ok", tree.path("status").asText());
        assertEquals(0, tree.path("symbols").size());
        String msg = tree.path("message").asText();
        assertTrue(msg.contains("nonexistent_xyzzy"),
                "message should name the query, got: " + msg);
    }

    @Test
    void limitCapsResultCount() throws Exception {
        // Common-name query that matches many symbols. limit=2 should
        // return at most 2.
        FindSymbolsService svc = new FindSymbolsService();
        String json = svc.findSymbolsJson("a", null, FIXTURE, false, false, 2);
        JsonNode syms = new ObjectMapper().readTree(json).path("symbols");
        assertTrue(syms.size() <= 2, "limit=2 should cap, got: " + syms.size());
        if (syms.size() == 2) {
            // Verify the truncation message is set.
            String msg = new ObjectMapper().readTree(json).path("message").asText();
            assertTrue(msg.contains("capped") || msg.contains("refine"),
                    "expected truncation hint, got: " + msg);
        }
    }

    @Test
    void blankQueryThrows() {
        FindSymbolsService svc = new FindSymbolsService();
        FindSymbolsService.FindSymbolsException ex = assertThrows(
                FindSymbolsService.FindSymbolsException.class,
                () -> svc.findSymbolsJson("", null, FIXTURE, false, false, 100));
        assertTrue(ex.getMessage().contains("query"),
                "should mention query, got: " + ex.getMessage());
    }

    @Test
    void unknownKindThrows() {
        FindSymbolsService svc = new FindSymbolsService();
        FindSymbolsService.FindSymbolsException ex = assertThrows(
                FindSymbolsService.FindSymbolsException.class,
                () -> svc.findSymbolsJson("anything", "garbage", FIXTURE, false, false, 100));
        assertTrue(ex.getMessage().contains("garbage"),
                "should name the bad kind, got: " + ex.getMessage());
    }

    @Test
    void missingPomThrows() throws Exception {
        // A temp dir without pom.xml must be rejected with a Maven-only message.
        Path tmp = Files.createTempDirectory("codescope-fs-nopom-");
        try {
            FindSymbolsService svc = new FindSymbolsService();
            FindSymbolsService.FindSymbolsException ex = assertThrows(
                    FindSymbolsService.FindSymbolsException.class,
                    () -> svc.findSymbolsJson("anything", null, tmp, false, false, 100));
            assertTrue(ex.getMessage().contains("pom.xml"),
                    "should mention pom.xml, got: " + ex.getMessage());
        } finally {
            deleteRecursively(tmp);
        }
    }

    @Test
    void refreshAfterFileEditPicksUpNewSymbols() throws Exception {
        // Edit a source file to add a new class, query without refresh
        // (cached, stale), then with refresh (sees the new file).
        // The query "Zylqx" matches only the new class+method names.
        Path tmp = Files.createTempDirectory("codescope-fs-refresh-");
        try {
            copyDir(FIXTURE, tmp);
            FindSymbolsService svc = new FindSymbolsService();

            // 1) Initial: "Zylqx" matches nothing.
            String first = svc.findSymbolsJson("Zylqx", null, tmp, false, false, 100);
            assertEquals(0, new ObjectMapper().readTree(first).path("symbols").size());

            // 2) Add a new class.
            String newSrc = """
                    package com.example;
                    public class Zylqx {
                        public void zylqx() { System.out.println("hi"); }
                    }
                    """;
            Files.writeString(tmp.resolve("src/main/java/com/example/Zylqx.java"), newSrc);

            // 3) Without refresh, the cached index does NOT see the new file.
            String stale = svc.findSymbolsJson("Zylqx", null, tmp, false, false, 100);
            assertEquals(0, new ObjectMapper().readTree(stale).path("symbols").size(),
                    "cached result must not pick up the new file");

            // 4) With refresh=true, both the new class and its method show up.
            String fresh = svc.findSymbolsJson("Zylqx", null, tmp, true, false, 100);
            JsonNode syms = new ObjectMapper().readTree(fresh).path("symbols");
            assertTrue(syms.size() >= 2,
                    "refresh should find the new class+method, got: " + syms);
        } finally {
            deleteRecursively(tmp);
        }
    }

    @Test
    void syntheticKindIsAcceptedNotRejected() throws Exception {
        // kind="synthetic" should be accepted (not rejected as unknown).
        // Initially returns empty since no synthetics are recorded yet;
        // Tasks 2-4 add the recording.
        FindSymbolsService svc = new FindSymbolsService();
        String json = svc.findSymbolsJson("clinit", "synthetic", FIXTURE, false,
                false, FindSymbolsService.DEFAULT_LIMIT);
        // status should be "ok" — not an error response
        assertTrue(json.contains("\"status\":\"ok\""),
                "kind=synthetic should be accepted, got: " + json);
    }

    // --- helpers (mirror FindCallSitesServiceTest) ---

    private static List<String> toFqns(JsonNode syms) {
        List<String> out = new ArrayList<>();
        for (JsonNode s : syms) out.add(s.path("fqn").asText());
        return out.stream().sorted(Comparator.naturalOrder()).collect(Collectors.toList());
    }

    private static void copyDir(Path src, Path dst) throws java.io.IOException {
        try (var s = Files.walk(src)) {
            s.forEach(p -> {
                try {
                    Path rel = src.relativize(p);
                    Path target = dst.resolve(rel.toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Files.copy(p, target);
                    }
                } catch (java.io.IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    @Test
    void validKindsHaveStableDocumentedOrder() {
        // Set.of's iteration order is randomized per JVM run, which leaked
        // into the "Valid: ..." diagnostics. Keep the advertised order.
        assertEquals(
                List.of("class", "interface", "enum", "record", "annotation",
                        "method", "constructor", "field", "synthetic",
                        "mapper-statement"),
                new ArrayList<>(FindSymbolsService.VALID_KINDS));
    }

    @Test
    void skippedFileDiagnosticIsReportedLikeOtherTools(@TempDir Path tmp) throws Exception {
        // Issue #12 N3: find-symbols used to omit the skipped-file warning
        // that trace-callers / find-call-sites / trace-callees all carried.
        Path src = Files.createDirectories(tmp.resolve("src/main/java/com/example"));
        Files.writeString(tmp.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>x</groupId><artifactId>x</artifactId><version>1</version></project>");
        Files.writeString(src.resolve("Good.java"), "package com.example; public class Good {}");
        Files.write(src.resolve("Bad.java"),
                new byte[]{(byte) 0xC3, (byte) 0x28, (byte) 0x80});

        // refresh=true: a disk-cache hit would (correctly, per #12 N1) not
        // replay the previous build's skipped-file diagnostic.
        String json = new FindSymbolsService().findSymbolsJson(
                "Good", "class", tmp, true, false, FindSymbolsService.DEFAULT_LIMIT);
        String message = new ObjectMapper().readTree(json).path("message").asText();
        assertTrue(message.contains("skipped 1"),
                "find-symbols must report skipped files like the other tools, got: " + message);
        assertTrue(message.contains("Bad.java"),
                "the warning must name the file, got: " + message);
    }

    private static void deleteRecursively(Path p) throws java.io.IOException {
        if (!Files.exists(p)) return;
        try (var s = Files.walk(p)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(child -> {
                try { Files.deleteIfExists(child); } catch (java.io.IOException ignored) {}
            });
        }
    }
}
