package com.codescope.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Minimal MCP (Model Context Protocol) server over stdio. Speaks JSON-RPC 2.0.
 *
 * <p>Features:
 * <ul>
 *   <li>Lenient framing: tolerates missing newlines, multiple JSON objects
 *       per line, and JSON split across reads.</li>
 *   <li>Outgoing requests: supports server→client calls (e.g. {@code roots/list}
 *       to fetch the host's workspace roots after {@code initialize}).</li>
 * </ul>
 */
public final class McpServer {

    private static final int STDIN_CHUNK_SIZE = 4096;
    private static final long REQUEST_ID_BASE = 1_000_000L;  // avoids collision with client-side small ids
    private static final int ROOTS_FETCH_TIMEOUT_SECONDS = 2;
    /**
     * Cap on waiting for in-flight tools/call workers after stdin EOF. The
     * one-shot pipe pattern ({@code printf ... | java -jar ...}) closes stdin
     * immediately after the request; without waiting, the read loop exits and
     * the JVM kills the worker before it writes its response.
     */
    private static final long TOOL_CALL_EOF_WAIT_MILLIS = 10 * 60 * 1000L;
    /**
     * Cap on one stdin frame. A host that streams an unterminated object
     * would otherwise make the accumulation buffer grow without bound.
     * Override with {@code -Dcodescope.max.frame.bytes=<n>} when a host
     * legitimately sends larger messages (e.g. a very large roots list).
     */
    private static final int MAX_FRAME_BYTES = Integer.getInteger(
            "codescope.max.frame.bytes", 16 * 1024 * 1024);

    private final ObjectMapper json = new ObjectMapper();
    private final ToolRegistry tools = new ToolRegistry();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Object stdoutLock = new Object();

    public McpServer() {
    }

    private final AtomicLong nextId = new AtomicLong(REQUEST_ID_BASE);
    // package-private so unit tests can drive server→client round-trips.
    final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();

    // In-flight tools/call worker threads, keyed by the request id in its
    // raw JSON form (numeric or string), so a `notifications/cancelled` can
    // interrupt the worker and EOF can wait for it. Only tools/call is
    // dispatched asynchronously (see dispatchAsync).
    private final Map<String, ToolWorker> inFlightToolCalls = new ConcurrentHashMap<>();
    /**
     * Maps a request's canonical id key (see {@link #idKey(Object)}) to its
     * unique in-flight key, so a {@code notifications/cancelled} can find the
     * worker. The canonical key keeps a numeric {@code 1}, a string
     * {@code "1"}, and a non-numeric string such as {@code "abc"} distinct;
     * a bare {@code String.valueOf} would collide the first two and make the
     * third un-cancellable.
     */
    private final Map<String, String> toolKeyById = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong toolCallSeq = new java.util.concurrent.atomic.AtomicLong();

    /**
     * An in-flight tools/call worker. {@code cancelled} makes a cancellation
     * that lands between the worker being registered and {@code start()}
     * effective even though interrupting an unstarted thread is not reliable;
     * {@code thread} is the handle used for joining and interrupting.
     */
    private record ToolWorker(Thread thread, AtomicBoolean cancelled) {}

    /** Notified (off the I/O thread) with the first workspace root the host advertises. */
    private volatile Consumer<String> defaultProjectRootSink;

    /**
     * Wrapper over System.in whose {@link #close()} only sets a flag — we
     * never close the underlying System.in because that would permanently
     * break stdio for the rest of the JVM. The flag is checked by
     * {@link #run()} to exit the read loop on {@link #stop()}.
     */
    private final CloseableInputStream stdin = new CloseableInputStream(System.in);

    public McpServer register(Tool tool) {
        tools.register(tool);
        return this;
    }

    /**
     * Register a callback for the host's first advertised workspace root. Fires at
     * most once, asynchronously after {@code initialize}, and only if the client
     * advertises the {@code roots} capability.
     */
    public McpServer onDefaultProjectRoot(Consumer<String> sink) {
        this.defaultProjectRootSink = sink;
        return this;
    }

    public void run() throws IOException {
        InputStream in = stdin;
        // ExposedBuffer hands FrameScanner its backing array without an
        // O(n) copy, and FrameScanner resumes from the last scanned byte
        // instead of re-walking the buffer. Together they keep a large
        // frame split across many chunks O(n) overall rather than O(n²):
        // each byte is copied zero times and examined exactly once.
        ExposedBuffer buf = new ExposedBuffer();
        FrameScanner scanner = new FrameScanner();
        byte[] chunk = new byte[STDIN_CHUNK_SIZE];
        int n;
        while (running.get() && (n = in.read(chunk)) != -1) {
            for (int i = 0; i < n; i++) {
                byte b = chunk[i];
                // Skip pure framing whitespace. Per RFC 8259, raw control
                // characters (including \r and \n) MUST NOT appear inside
                // JSON strings — they have to be escaped as \r / \n. So
                // stripping them at the byte level is safe against
                // spec-compliant hosts and never corrupts string values.
                if (b == (byte) '\n' || b == (byte) '\r') continue;
                buf.write(b);
            }
            // Drain every complete object the chunk contributed. The
            // loop handles a chunk that contains more than one. On
            // success tryParseAndDispatch removes the consumed bytes
            // (preserving any trailing data) and resets the scanner for
            // the remaining tail; on parse error it resets the buffer.
            while (tryParseAndDispatch(buf, true, scanner)) {
                // keep going until the buffer holds no complete object
            }
        }
        // EOF (or stop): wait for in-flight tools/call workers so their
        // responses are written before the process exits. Without this, the
        // one-shot pipe pattern (`printf ... | java -jar ...`) loses the
        // tool response: the read loop exits on EOF while the worker is still
        // indexing.
        awaitInFlightToolCalls();
    }

    /**
     * Wait for the in-flight tools/call workers to finish. Each worker
     * removes itself from {@link #inFlightToolCalls} as it completes; the
     * snapshot avoids racing with that removal. A worker is bounded by the
     * Maven timeout and the indexer caps, so this terminates; the generous
     * per-thread cap is a belt-and-braces guard against a wedged worker.
     */
    private void awaitInFlightToolCalls() {
        for (ToolWorker w : List.copyOf(inFlightToolCalls.values())) {
            try {
                w.thread().join(TOOL_CALL_EOF_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Try to consume the first complete JSON object from {@code buf}.
     * On success, dispatches it, removes only the consumed bytes (preserving
     * any trailing data), and returns {@code true}. On incomplete input,
     * returns {@code false} and leaves the buffer untouched. On a parse
     * error, replies once with id=null and resets the whole buffer.
     *
     * <p>Robust against trailing noise: if the buffer holds
     * {@code {valid}{junk}}, the first object is dispatched and the junk
     * stays in the buffer for the next round.
     */
    /** @return true if a complete object was consumed from {@code buf}. */
    boolean tryParseAndDispatch(ByteArrayOutputStream buf) {
        return tryParseAndDispatch(buf, false);
    }

    /**
     * As {@link #tryParseAndDispatch(ByteArrayOutputStream)}, with control
     * over whether {@code tools/call} runs off the read loop.
     *
     * @param asyncToolCalls when true, a {@code tools/call} request is
     *        handed to a worker thread so a slow index build does not
     *        block reads (and cancellation / other requests keep flowing);
     *        when false, everything runs on the calling thread — the
     *        historical behavior, kept for direct unit tests.
     */
    boolean tryParseAndDispatch(ByteArrayOutputStream buf, boolean asyncToolCalls) {
        // No persistent scanner: a fresh one rescans this buffer from the
        // start. Direct unit tests and one-shot callers use this form; the
        // read loop uses the FrameScanner overload so a frame split across
        // chunks is scanned once, not once per chunk.
        return tryParseAndDispatch(buf, asyncToolCalls, new FrameScanner());
    }

    /**
     * As {@link #tryParseAndDispatch(ByteArrayOutputStream, boolean)}, with
     * the caller-owned {@link FrameScanner} that carries structural state
     * across calls. The scanner is {@linkplain FrameScanner#reset() reset}
     * whenever a frame is consumed or an error resets the buffer, so the
     * next call rescans only the remaining tail.
     */
    boolean tryParseAndDispatch(ByteArrayOutputStream buf, boolean asyncToolCalls,
                                FrameScanner scanner) {
        if (buf.size() == 0) return false;
        // ExposedBuffer avoids the O(n) copy an ordinary ByteArrayOutputStream
        // would force; the scanner reads the backing array in place.
        byte[] bytes = buf instanceof ExposedBuffer eb ? eb.backing() : buf.toByteArray();
        int length = buf.size();
        FrameScanner.Result scanned = scanner.scan(bytes, length);
        if (scanned.status() == FrameScanner.Status.INCOMPLETE) {
            // Bound the buffer so a host that streams an unterminated object
            // cannot grow it without limit.
            if (length > MAX_FRAME_BYTES) {
                sendError(null, -32700, "Parse error: frame exceeds "
                        + MAX_FRAME_BYTES + " bytes");
                buf.reset();
                scanner.reset();
                return true;
            }
            return false;   // incomplete — keep reading
        }
        if (scanned.status() == FrameScanner.Status.ERROR) {
            sendError(null, -32700, "Parse error: " + scanned.error());
            buf.reset();
            scanner.reset();
            return true;
        }
        int consumed = scanned.endOffset();
        try {
            byte[] frame = new byte[consumed];
            System.arraycopy(bytes, 0, frame, 0, consumed);
            // A syntactically valid non-object (array, string, number, null)
            // is not a JSON-RPC message. Label it Invalid Request rather than
            // Parse error; batch arrays are rejected, not processed.
            if (!json.readTree(frame).isObject()) {
                sendError(null, -32600, "Invalid Request: expected a JSON object");
                buf.reset();
                scanner.reset();
                return true;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> msg = json.readValue(frame, Map.class);
            // Drop the consumed bytes; keep any trailing data for the next
            // round by copying it back to the start of the buffer.
            int tailLen = length - consumed;
            if (tailLen == 0) {
                buf.reset();
            } else {
                byte[] tail = new byte[tailLen];
                System.arraycopy(bytes, consumed, tail, 0, tailLen);
                buf.reset();
                buf.write(tail, 0, tailLen);
            }
            // The scanner has read past the frame end; start it over on the
            // tail so the next call does not carry stale depth/token state.
            scanner.reset();
            if (asyncToolCalls) {
                dispatchAsync(msg);
            } else {
                handle(msg);
            }
            return true;
        } catch (Exception e) {
            // Malformed object: reply with id=null and drop the bad bytes.
            // There's no reliable way to find the next valid object after
            // a parse error, so clear the buffer rather than risk looping.
            sendError(null, -32700, "Parse error: " + e.getMessage());
            buf.reset();
            scanner.reset();
            return true;
        }
    }

    /**
     * Dispatch a parsed message from the read loop. Only
     * {@code tools/call} is handed to a worker thread — it is the one
     * method that can block for seconds while a project is indexed.
     * Everything else (initialize, tools/list, ping, responses,
     * notifications) is handled on the read thread, preserving the
     * existing single-threaded ordering for the protocol plumbing.
     */
    private void dispatchAsync(Map<String, Object> msg) {
        if (!"tools/call".equals(msg.get("method"))) {
            safeHandle(msg);
            return;
        }
        Object idObj = msg.get("id");
        // Track every request that has an id — numeric or string, including
        // non-numeric strings — so EOF waits for its response and a
        // cancellation can find it. A missing id is a notification: nothing
        // to reply to, so it needs no tracking.
        String rawId = idKey(idObj);
        if (rawId == null) {
            Thread t = Thread.ofVirtual().name("tool-call-anon")
                    .unstarted(() -> safeHandle(msg));
            t.start();
            return;
        }
        String key = "call-" + toolCallSeq.incrementAndGet();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ToolWorker[] holder = new ToolWorker[1];
        Thread t = Thread.ofVirtual().name("tool-call-" + rawId).unstarted(() -> {
            // A cancel that won the race against start() must still stop the
            // work; the interrupt flag alone is not dependable pre-start.
            if (cancelled.get()) return;
            try {
                safeHandle(msg);
            } finally {
                inFlightToolCalls.remove(key, holder[0]);
                toolKeyById.remove(rawId, key);
            }
        });
        holder[0] = new ToolWorker(t, cancelled);
        toolKeyById.put(rawId, key);
        inFlightToolCalls.put(key, holder[0]);
        t.start();
    }

    /**
     * Canonical, type-preserving map key for a JSON-RPC request id. JSON-RPC
     * 2.0 allows Number or String ids; {@code String.valueOf} would collapse
     * a numeric {@code 1} and the string {@code "1"} onto the same key (and
     * a non-numeric string is not usable by {@code coerceId} at all). The
     * type prefix keeps every id distinct so cancellation targets the worker
     * that actually owns the id.
     */
    private static String idKey(Object idObj) {
        if (idObj == null) return null;
        if (idObj instanceof String s) return "s:" + s;
        if (idObj instanceof Number n) return "n:" + n;
        return "o:" + idObj;
    }

    /**
     * Handle a message on a worker thread. {@link #handle} throws
     * {@link IOException} only from {@code respond()}/{@code writeLine()}
     * (broken pipe); there is no reliable id to reply to from a worker,
     * so log to stderr — the same channel {@code sendError} uses.
     */
    private void safeHandle(Map<String, Object> msg) {
        try {
            handle(msg);
        } catch (IOException e) {
            System.err.println("[codescope] failed to handle message: " + e);
        }
    }

    public void stop() {
        running.set(false);
        stdin.close();
        // Cancel any in-flight server→client requests so the virtual threads
        // waiting on them exit promptly instead of running out the timeout.
        // Each sendRequestAwait's finally block will still remove its entry
        // from `pending`; the cancel() here just unblocks the .get().
        for (CompletableFuture<JsonNode> f : pending.values()) {
            f.cancel(true);
        }
        // Interrupt any in-flight tools/call workers so they don't keep
        // running against a closing stdin.
        for (ToolWorker w : inFlightToolCalls.values()) {
            w.cancelled().set(true);
            w.thread().interrupt();
        }
    }

    // package-private for direct unit tests; not part of the public API.
    @SuppressWarnings("unchecked")
    void handle(Map<String, Object> msg) throws IOException {
        // Response to a server-initiated request?
        if (msg.containsKey("result") || msg.containsKey("error")) {
            Long responseId = coerceId(msg.get("id"));
            if (responseId != null) {
                CompletableFuture<JsonNode> fut = pending.remove(responseId);
                if (fut != null) {
                    if (msg.containsKey("error")) {
                        // An error response must surface to the caller as
                        // an exceptional completion. Completing normally
                        // with a NullNode would let the caller think the
                        // request succeeded and then crash on
                        // .get("expectedField") deep in its own code.
                        fut.completeExceptionally(new RuntimeException(
                                formatErrorResponse(msg.get("error"))));
                    } else {
                        fut.complete(json.valueToTree(msg.get("result")));
                    }
                    return;
                }
            }
            // Log a stray response (id we didn't issue, or whose future
            // already timed out and was removed from `pending`) so a
            // misbehaving host is diagnosable. Stderr only, not JSON-RPC:
            // there's no id we could reply to, so a -32600 reply would
            // just be noise to the next legitimate caller.
            System.err.println("[codescope] stray response with id=" + responseId
                    + (msg.containsKey("error") ? " (error)" : "") + " — ignored");
            return;
        }

        Object id = msg.get("id");
        // Use safe type narrowing rather than blind casts: JSON-RPC §4
        // requires "method" to be a string and §4.2 requires "params" to be
        // a structured value. A blind (String)/(Map) cast on a malformed
        // host message would throw ClassCastException out of handle(),
        // which the frame layer would then mislabel as Parse error
        // (-32700). The correct mapping is Invalid Request / Invalid params.
        Object methodObj = msg.get("method");
        String method = (methodObj instanceof String s) ? s : null;
        Object paramsObj = msg.get("params");
        Map<String, Object> params;
        if (paramsObj == null) {
            params = null;
        } else if (paramsObj instanceof Map<?, ?> m) {
            params = (Map<String, Object>) m;
        } else {
            // Type-broken params: -32602 for requests, silent drop for
            // notifications (the host has no way to receive an error
            // response for a notification anyway — id is missing).
            if (id != null) sendError(id, -32602, "Invalid params: must be an object");
            return;
        }

        if (id == null) {
            if ("notifications/cancelled".equals(method)) {
                // MCP 2024-11-05 names the parameter "requestId". Accept the
                // legacy "id" too so older/non-conforming hosts still work.
                Object cancelledIdObj = params == null ? null
                        : params.get("requestId") != null
                                ? params.get("requestId") : params.get("id");
                // Server→client requests are correlated by numeric id.
                Long cancelledId = coerceId(cancelledIdObj);
                if (cancelledId != null) {
                    CompletableFuture<JsonNode> fut = pending.remove(cancelledId);
                    if (fut != null) fut.cancel(true);
                }
                // Also interrupt an in-flight tools/call worker. The read
                // loop is the only thread that can receive this notification
                // during a slow tool call, so reaching here means the call has
                // been running on a worker. idKey preserves the id's type so
                // a numeric 1, a string "1", and a non-numeric string each
                // resolve to their own worker (JSON-RPC allows all three).
                if (cancelledIdObj != null) {
                    String key = toolKeyById.remove(idKey(cancelledIdObj));
                    ToolWorker tool = key == null ? null : inFlightToolCalls.remove(key);
                    if (tool != null) {
                        tool.cancelled().set(true);
                        tool.thread().interrupt();
                    }
                }
                return;
            }
            if ("notifications/initialized".equals(method)) {
                return;
            }
            return;
        }

        if (methodObj != null && method == null) {
            // Non-string method: §4 violation. Distinct from missing
            // method, which is also -32600 but with a different message.
            sendError(id, -32600, "Invalid request: 'method' must be a string");
            return;
        }
        if (method == null) {
            sendError(id, -32600, "Invalid request: missing 'method'");
            return;
        }

        try {
            switch (method) {
                case "initialize" -> {
                    respond(id, initializeResult());
                    if (clientHasRootsCapability(params)) {
                        // Virtual thread: this is a one-shot blocking call that
                        // spends most of its time waiting on a stdio response
                        // (or the timeout), so a platform thread would be
                        // overkill. Java 21+ virtual threads are the right fit.
                        Thread.ofVirtual().name("fetch-roots").start(this::tryFetchRoots);
                    }
                }
                case "ping"       -> respond(id, Map.of());
                case "tools/list" -> respond(id, Map.of("tools", tools.list()));
                case "tools/call" -> {
                    Map<String, Object> result = invokeTool(params);
                    // A cancelled request's client is gone; a late response is
                    // noise (and can interleave with the host's next request).
                    if (Thread.currentThread().isInterrupted()) return;
                    respond(id, result);
                }
                default           -> sendError(id, -32601, "Method not found: " + method);
            }
        } catch (Exception e) {
            // Cancelled mid-flight: nothing to report to a client that left.
            if (Thread.currentThread().isInterrupted()) return;
            sendError(id, -32603, "Internal error: " + e.getMessage());
        }
    }

    /**
     * Formats a JSON-RPC 2.0 error object for inclusion in an exception
     * message. Extracts {@code code} and {@code message} fields when
     * present; falls back to the raw value otherwise. The goal is human
     * readability — {@code Map.toString()} produces
     * {@code {code=X, message=Y}} with nondeterministic key order, which
     * makes stack traces harder to read and grep.
     */
    private static String formatErrorResponse(Object errorObj) {
        if (errorObj instanceof Map<?, ?> em) {
            Object code = em.get("code");
            Object message = em.get("message");
            if (code != null && message != null) {
                return "server returned error " + code + ": " + message;
            }
            if (message != null) {
                return "server returned error: " + message;
            }
        }
        return "server returned error: " + errorObj;
    }

    @SuppressWarnings("unchecked")
    private static boolean clientHasRootsCapability(Map<String, Object> initParams) {
        if (initParams == null) return false;
        Object caps = initParams.get("capabilities");
        if (!(caps instanceof Map<?, ?> m)) return false;
        return m.containsKey("roots");
    }

    private void tryFetchRoots() {
        try {
            JsonNode result = sendRequestAwait("roots/list", null,
                    ROOTS_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            JsonNode roots = result.get("roots");
            if (roots == null || !roots.isArray() || roots.isEmpty()) return;
            String uri = roots.get(0).path("uri").asText(null);
            if (uri == null || uri.isBlank() || !uri.startsWith("file://")) return;
            String path;
            try {
                // Paths.get(URI) handles the Windows drive form
                // (file:///C:/...) that URI.getPath() mangles into /C:/...
                path = java.nio.file.Paths.get(java.net.URI.create(uri)).toString();
            } catch (IllegalArgumentException e) {
                return;
            }
            Consumer<String> sink = defaultProjectRootSink;
            if (sink != null) sink.accept(path);
        } catch (Exception e) {
            // Most common cases: client doesn't support roots, response timed
            // out, or the first root isn't a file:// URI. All are normal for
            // a non-roots host; log to stderr so a future "why didn't the
            // default project work?" question has an answer.
            System.err.println("[codescope] roots/list failed: " + e);
            // client doesn't support / timed out / malformed -> no default
        }
    }

    /** Send a request and synchronously wait for the response. */
    JsonNode sendRequestAwait(String method, Object params, long amount, TimeUnit unit)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        long id = nextId.getAndIncrement();
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        if (params != null) req.put("params", params);

        // Register the future BEFORE writing the request. A host that
        // responds very fast (e.g. local loopback) could otherwise have its
        // response arrive on the I/O thread between writeLine() and
        // pending.put(), in which case the I/O thread's pending.remove(id)
        // would return null and the response would be silently dropped.
        CompletableFuture<JsonNode> fut = new CompletableFuture<>();
        pending.put(id, fut);
        try {
            writeLine(json.writeValueAsBytes(req));
            return fut.get(amount, unit);
        } finally {
            // Clean up unconditionally: a throw from writeLine (broken pipe)
            // would otherwise leak the future in `pending` until process exit.
            pending.remove(id);
        }
    }

    /**
     * JSON-RPC 2.0 allows {@code id} to be a Number, String, or null. Our
     * request/response correlation only uses numeric ids internally, so we
     * coerce strings via {@link Long#parseLong} and reject anything else.
     * Returns null if the value cannot be interpreted as a long.
     */
    private static Long coerceId(Object idObj) {
        if (idObj instanceof Number n) return n.longValue();
        if (idObj instanceof String s) {
            try { return Long.parseLong(s); }
            catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private Map<String, Object> initializeResult() {
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("tools", Map.of());
        Map<String, Object> serverInfo = new LinkedHashMap<>();
        serverInfo.put("name", "codescope");
        serverInfo.put("version", "0.1.0");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", "2024-11-05");
        result.put("capabilities", caps);
        result.put("serverInfo", serverInfo);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeTool(Map<String, Object> params) {
        if (params == null) {
            return toolErrorResult("Missing params");
        }
        Object nameObj = params.get("name");
        if (!(nameObj instanceof String name)) {
            return toolErrorResult("Missing or non-string 'name'");
        }
        // Defensive type check on `arguments` (same idea as the `method` /
        // `params` narrowing in handle()): a buggy or hostile host could
        // send arguments as a list, string, or number, and a blind
        // (Map<String,Object>) cast would throw ClassCastException that
        // would propagate out of the call dispatcher. The host's request
        // shape is the user's problem to fix, so the right label is
        // "Invalid arguments" — not a generic "Tool execution failed".
        Object argsObj = params.get("arguments");
        Map<String, Object> args = null;
        if (argsObj == null) {
            args = Map.of();
        } else if (argsObj instanceof Map<?, ?> m) {
            args = (Map<String, Object>) m;
        } else {
            return toolErrorResult("Invalid arguments: 'arguments' must be an object");
        }
        Tool t = tools.get(name);
        if (t == null) {
            return toolErrorResult("Unknown tool: " + name);
        }
        try {
            return wrap(t.invoke(args));
        } catch (IllegalArgumentException e) {
            return toolErrorResult("Invalid arguments: " + e.getMessage());
        } catch (RuntimeException | IOException e) {
            // Tool contract: implementations translate user-facing failures
            // into ToolResult.error. Anything reaching here is a real bug —
            // surface it as "Tool execution failed".
            return toolErrorResult("Tool execution failed: " + e.getMessage());
        }
    }

    /** Wraps a tool result in the {@code tools/call} response shape. */
    private static Map<String, Object> wrap(Tool.ToolResult r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", r.content());
        if (r.isError()) out.put("isError", true);
        return out;
    }

    private static Map<String, Object> toolErrorResult(String message) {
        return wrap(Tool.ToolResult.error(message));
    }

    private void respond(Object id, Object result) throws IOException {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        writeLine(json.writeValueAsBytes(resp));
    }

    private void sendError(Object id, int code, String message) {
        try {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", code);
            err.put("message", message);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("jsonrpc", "2.0");
            // JSON-RPC 2.0 requires the id member in error responses; null is
            // the legal value when the request id couldn't be determined.
            resp.put("id", id);
            resp.put("error", err);
            writeLine(json.writeValueAsBytes(resp));
        } catch (IOException e) {
            // A misconfigured pipe (broken parent process, redirected
            // stdout to a non-writable file, etc.) leaves us with nowhere
            // to send the JSON-RPC error. Stderr is the only remaining
            // channel — log there so the failure is visible at all.
            System.err.println("[codescope] failed to write error response: " + e);
        }
    }

    private void writeLine(byte[] payload) throws IOException {
        synchronized (stdoutLock) {
            System.out.write(payload);
            System.out.write('\n');
            System.out.flush();
        }
    }

    static final class ToolRegistry {
        private final Map<String, Tool> byName = new LinkedHashMap<>();

        void register(Tool t) {
            Tool prev = byName.putIfAbsent(t.name(), t);
            if (prev != null) {
                throw new IllegalStateException("Duplicate tool name: " + t.name());
            }
        }

        Tool get(String name) { return byName.get(name); }

        List<Map<String, Object>> list() {
            List<Map<String, Object>> out = new ArrayList<>(byName.size());
            for (Tool t : byName.values()) out.add(t.definition());
            return out;
        }
    }

    /**
     * {@link ByteArrayOutputStream} that exposes its backing array so the
     * read loop's {@link FrameScanner} can scan in place. Without this the
     * scanner would need {@code toByteArray()}, an O(n) copy on every chunk
     * that made large frames quadratic all on its own.
     */
    static final class ExposedBuffer extends ByteArrayOutputStream {
        byte[] backing() { return buf; }
    }

    /**
     * InputStream wrapper whose {@link #close()} only sets a flag — the
     * underlying {@code System.in} is never closed, so stdio stays usable
     * for the rest of the JVM. A read already blocked inside
     * {@code System.in} is not interrupted; the flag is checked before
     * each new read, so a stopped server stops issuing them (and the
     * shutdown hook / process exit ends the blocked one).
     */
    private static final class CloseableInputStream extends InputStream {
        private final InputStream delegate;
        private volatile boolean closed = false;

        CloseableInputStream(InputStream delegate) { this.delegate = delegate; }

        @Override public int read() throws IOException { ensureOpen(); return delegate.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            ensureOpen();
            return delegate.read(b, off, len);
        }
        @Override public int available() throws IOException {
            ensureOpen();
            return delegate.available();
        }
        @Override public void close() { closed = true; }

        private void ensureOpen() throws IOException {
            if (closed) throw new IOException("stdin closed");
        }
    }
}
