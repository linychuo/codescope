package com.codescope.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** End-to-end: launches the fat jar, speaks JSON-RPC 2.0 over stdio, verifies responses. */
// Each test spawns a subprocess and polls stdout via blocking reads.
// A regression that causes the server to hang (e.g. a broken
// roots/list path) could otherwise block CI forever. Cold-start cost
// for the subprocess + JDT classloader is normally ~3s, so 60s is
// generous.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class McpServerStdioTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path FIXTURE = Path.of("src/test/resources/fixture-project");

    @Test
    void handlesInitializeAndToolsCall() throws Exception {
        Process proc = startServer();

        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
             OutputStream in = proc.getOutputStream()) {

            // 1) initialize
            send(in, """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}
                    """);
            JsonNode initResp = readJson(out);
            assertEquals("2.0", initResp.get("jsonrpc").asText());
            assertEquals(1, initResp.get("id").asInt());
            assertEquals("codescope", initResp.path("result").path("serverInfo").path("name").asText());

            // 2) tools/list
            send(in, """
                    {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                    """);
            JsonNode listResp = readJson(out);
            JsonNode tools = listResp.path("result").path("tools");
            assertTrue(tools.isArray() && tools.size() >= 1, "expected at least one tool");
            JsonNode trace = null;
            for (JsonNode t : tools) {
                if ("trace_callers".equals(t.path("name").asText())) { trace = t; break; }
            }
            assertNotNull(trace, "trace_callers tool not advertised");
            assertTrue(trace.path("inputSchema").path("properties").has("class"));
            assertTrue(trace.path("inputSchema").path("properties").has("method"));
            assertTrue(trace.path("inputSchema").path("properties").has("project"));

            // 3) tools/call -> trace_callers on Target.leaf
            String args = JSON.writeValueAsString(java.util.Map.of(
                    "class", "com.example.Target",
                    "method", "leaf",
                    "project", FIXTURE.toAbsolutePath().toString()));
            String call = String.format(
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"trace_callers\",\"arguments\":%s}}\n",
                    args);
            send(in, call);
            JsonNode callResp = readJson(out);
            assertEquals(3, callResp.get("id").asInt());
            JsonNode content = callResp.path("result").path("content");
            assertTrue(content.isArray() && content.size() >= 1, "expected content array");
            String text = content.get(0).path("text").asText();

            // The text is the JSON tree we serialized. Parse it and check the chain.
            JsonNode tree = JSON.readTree(text);
            String target = tree.path("target").path("signature").asText();
            assertEquals("com.example.Target#leaf/0", target);

            JsonNode callers = tree.path("target").path("callers");
            assertTrue(callers.isArray() && !callers.isEmpty(), "expected at least one caller");
            assertEquals("com.example.Mid#callsLeaf/0", callers.get(0).path("signature").asText());
            assertEquals("com.example.Top#entryPoint/0",
                    callers.get(0).path("callers").get(0).path("signature").asText());
            assertEquals("com.example.SideBranch#branch/0",
                    callers.get(0).path("callers").get(0).path("callers").get(0).path("signature").asText());
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void oneShotPipeStillDeliversToolResponse() throws Exception {
        // The documented one-shot pattern (`printf ... | java -jar ...`) closes
        // stdin immediately after the request. The read loop must wait for the
        // in-flight tools/call worker, otherwise the JVM exits before the
        // response is written and the pipe yields nothing.
        Process proc = startServer();
        try {
            BufferedReader out = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            OutputStream in = proc.getOutputStream();
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}\n");
            String args = JSON.writeValueAsString(java.util.Map.of(
                    "class", "com.example.Target",
                    "method", "leaf",
                    "project", FIXTURE.toAbsolutePath().toString()));
            send(in, String.format(
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"trace_callers\",\"arguments\":%s}}\n",
                    args));
            in.close();   // EOF right after the request, like the shell pipe

            assertEquals(1, readJson(out).path("id").asInt(), "initialize response");
            JsonNode callResp = readJson(out);
            assertEquals(2, callResp.path("id").asInt(),
                    "tools/call response must arrive after stdin EOF");
            JsonNode content = callResp.path("result").path("content");
            assertTrue(content.isArray() && content.size() >= 1,
                    "tools/call response must carry content");
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void oneShotPipeWithStringIdDeliversResponse() throws Exception {
        // JSON-RPC allows string ids. The worker must be tracked for EOF
        // waiting regardless of id type, or the response is lost.
        Process proc = startServer();
        try {
            BufferedReader out = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            OutputStream in = proc.getOutputStream();
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":\"init\",\"method\":\"initialize\",\"params\":{}}\n");
            String args = JSON.writeValueAsString(java.util.Map.of(
                    "class", "com.example.Target",
                    "method", "leaf",
                    "project", FIXTURE.toAbsolutePath().toString()));
            send(in, String.format(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"trace_callers\",\"arguments\":%s}}\n",
                    args));
            in.close();

            assertEquals("init", readJson(out).path("id").asText(), "initialize response");
            JsonNode callResp = readJson(out);
            assertEquals("abc", callResp.path("id").asText(),
                    "string-id tools/call response must arrive after stdin EOF");
            assertTrue(callResp.path("result").path("content").size() >= 1,
                    "string-id tools/call response must carry content");
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void returnsErrorForUnknownMethod() throws Exception {
        Process proc = startServer();
        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
             OutputStream in = proc.getOutputStream()) {

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"nope\",\"arguments\":{}}}\n");
            JsonNode resp = readJson(out);
            assertTrue(resp.path("result").path("isError").asBoolean(),
                    "expected isError=true for unknown tool, got " + resp);
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void fetchesRootsWhenClientAdvertisesCapability() throws Exception {
        Process proc = startServer();

        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
             OutputStream in = proc.getOutputStream()) {

            // 1) initialize, declaring `roots` capability
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"capabilities\":{\"roots\":{}}}}\n");
            System.err.println("[t] sent initialize");
            JsonNode initResp = readJson(out);
            assertEquals("codescope", initResp.path("result").path("serverInfo").path("name").asText());

            // 2) server should follow up with a `roots/list` request — respond with one root
            JsonNode rootsReq = readJson(out);
            assertEquals("roots/list", rootsReq.path("method").asText(),
                    "expected server to call roots/list, got " + rootsReq);
            long rootsReqId = rootsReq.path("id").asLong();
            String rootsResp = "{\"jsonrpc\":\"2.0\",\"id\":" + rootsReqId
                    + ",\"result\":{\"roots\":[{\"uri\":\"file://" + FIXTURE.toAbsolutePath()
                    + "\",\"name\":\"fixture\"}]}}\n";
            send(in, rootsResp);

            // 3) a small grace period for the server to record the default
            Thread.sleep(300);

            // 4) tools/call WITHOUT a `project` arg should now succeed using the root
            String args = JSON.writeValueAsString(java.util.Map.of(
                    "class", "com.example.Target",
                    "method", "leaf"));
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"trace_callers\",\"arguments\":" + args + "}}\n");
            System.err.println("[t] sent tools/call");
            JsonNode callResp = readJson(out);
            String text = callResp.path("result").path("content").get(0).path("text").asText();
            assertFalse(callResp.path("result").path("isError").asBoolean(),
                    "expected successful call, got error: " + text);
            JsonNode tree = JSON.readTree(text);
            assertEquals("com.example.Target#leaf/0", tree.path("target").path("signature").asText());
            assertTrue(tree.path("target").path("callers").size() >= 1);
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void doesNotFetchRootsWhenClientDoesNotAdvertise() throws Exception {
        Process proc = startServer();
        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
             OutputStream in = proc.getOutputStream()) {

            // initialize WITHOUT roots capability
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"capabilities\":{}}}\n");
            JsonNode initResp = readJson(out);
            assertEquals("codescope", initResp.path("result").path("serverInfo").path("name").asText());

            // Verify the server didn't send any other message in the meantime:
            // tools/list should be the next thing we get.
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n");
            JsonNode listResp = readJson(out);
            assertEquals(2, listResp.path("id").asInt());
            assertTrue(listResp.path("result").path("tools").isArray());
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void survivesNullResultFromRootsList() throws Exception {
        // A buggy or quirky host might answer roots/list with `result: null`
        // (or with result missing the `roots` key, or with a non-array
        // roots). None of these should crash the server or leave it
        // unresponsive — tryFetchRoots is best-effort, and a tools/call
        // afterwards must still work (provided an explicit project).
        Process proc = startServer();

        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
             OutputStream in = proc.getOutputStream()) {

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"capabilities\":{\"roots\":{}}}}\n");
            JsonNode initResp = readJson(out);
            assertEquals("codescope", initResp.path("result").path("serverInfo").path("name").asText());

            // Server should follow up with roots/list
            JsonNode rootsReq = readJson(out);
            assertEquals("roots/list", rootsReq.path("method").asText());
            long rootsReqId = rootsReq.path("id").asLong();
            // Respond with `result: null` — the degenerate case
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":" + rootsReqId + ",\"result\":null}\n");

            // The server must still answer tools/list normally
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n");
            JsonNode listResp = readJson(out);
            assertEquals(2, listResp.path("id").asInt());
            assertTrue(listResp.path("result").path("tools").isArray());

            // And tools/call with an explicit project must work
            String args = JSON.writeValueAsString(java.util.Map.of(
                    "class", "com.example.Target",
                    "method", "leaf",
                    "project", FIXTURE.toAbsolutePath().toString()));
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"trace_callers\",\"arguments\":" + args + "}}\n");
            JsonNode callResp = readJson(out);
            assertEquals(3, callResp.path("id").asInt());
            assertFalse(callResp.path("result").path("isError").asBoolean(),
                    "tools/call after null roots/list should still succeed, got: " + callResp);
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Test
    void notificationsCancelledByRequestIdStopsInFlightToolCall() throws Exception {
        // End-to-end protocol regression (issue #14): a conforming host sends
        // the spec's `requestId` parameter. The in-flight tools/call must be
        // aborted (no late response) and the server must stay responsive.
        Process proc = startServer();
        try {
            BufferedReader out = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            OutputStream in = proc.getOutputStream();
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}\n");
            assertEquals(1, readJson(out).path("id").asInt(), "initialize response");

            // refresh=true forces an index rebuild, so the call is slow enough
            // for the cancel to land while it is still running.
            String args = JSON.writeValueAsString(java.util.Map.of(
                    "class", "com.example.Target",
                    "method", "leaf",
                    "refresh", true,
                    "project", FIXTURE.toAbsolutePath().toString()));
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"trace_callers\",\"arguments\":" + args + "}}\n");
            // The MCP 2024-11-05 parameter name.
            send(in, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                    + "\"params\":{\"requestId\":2}}\n");

            // The cancelled call must not answer; the next response is the ping.
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}\n");
            JsonNode resp = readJson(out);
            assertEquals(3, resp.path("id").asInt(),
                    "cancelled call must not produce a late response and the server "
                            + "must stay responsive, got: " + resp);
        } finally {
            proc.destroy();
            proc.waitFor(5, TimeUnit.SECONDS);
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    private Process startServer() throws Exception {
        // Always launch via the surefire-supplied classpath. It is reliably
        // available (mvn test always populates java.class.path) and exercises
        // the same Main entry point that a packaged jar would.
        String cp = System.getProperty("java.class.path");
        if (cp == null || cp.isEmpty()) {
            throw new IllegalStateException("no classpath available");
        }
        // Bound the subprocess's Maven call: a tool call that shells out to
        // mvn must not hang the whole suite if the network/local repo wedges.
        ProcessBuilder pb = new ProcessBuilder("java",
                "-Dcodescope.mvn.timeout=30", "-cp", cp, "com.codescope.Main");
        Process proc = pb
                .redirectError(ProcessBuilder.Redirect.PIPE)
                .redirectOutput(ProcessBuilder.Redirect.PIPE)
                .start();
        // Drain stderr to a side thread so a startup failure (ClassNotFound,
        // JDT native loader, etc.) surfaces as test output instead of a
        // silent EOF on stdout.
        Thread t = new Thread(() -> {
            try (var r = new BufferedReader(new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    System.err.println("[server-stderr] " + line);
                }
            } catch (Exception ignored) { }
        }, "server-stderr-drain");
        t.setDaemon(true);
        t.start();
        return proc;
    }

    private static void send(OutputStream in, String json) throws Exception {
        in.write(json.getBytes(StandardCharsets.UTF_8));
        in.flush();
    }

    private static JsonNode readJson(BufferedReader out) throws Exception {
        // Lines until we find a non-empty one that parses as JSON
        String line;
        while ((line = out.readLine()) != null) {
            if (line.isBlank()) continue;
            try {
                return JSON.readTree(line);
            } catch (Exception ignored) {
                // skip non-JSON lines (defensive)
            }
        }
        throw new IllegalStateException("server closed stdout before responding — "
                + "likely the subprocess failed to start (check the surefire classpath, "
                + "JDT native hooks, or stdout buffering)");
    }
}
