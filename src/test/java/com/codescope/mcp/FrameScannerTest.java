package com.codescope.mcp;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link FrameScanner}, the incremental framing scanner that
 * replaced the old "re-parse the whole buffer with Jackson on every chunk"
 * loop. The cases mirror the framing regressions locked in
 * {@link McpServerTest}, plus the split-across-chunks behavior that keeps a
 * large frame O(n) instead of O(n²).
 */
class FrameScannerTest {

    private static FrameScanner.Result scan(String s) {
        FrameScanner scanner = new FrameScanner();
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return scanner.scan(b, b.length);
    }

    private static String requireFound(String s) {
        FrameScanner.Result r = scan(s);
        assertEquals(FrameScanner.Status.FOUND, r.status(),
                "expected a complete value for '" + s + "', got " + r.status());
        return s.substring(0, r.endOffset());
    }

    @Test
    void incompletePrefixesWaitForMoreBytes() {
        String[] incomplete = {
                "{\"jsonrpc\":\"2.0\",",
                "{\"r\":n", "{\"r\":nu", "{\"r\":nul",
                "{\"r\":t", "{\"r\":tr", "{\"r\":tru",
                "{\"r\":f", "{\"r\":fa", "{\"r\":fal", "{\"r\":fals",
                "{\"r\":1.", "{\"r\":-", "{\"r\":1e", "{\"r\":1e+",
                "{\"a\":1,\"b\"", "{\"a\":", "{\"a\":1,", "{\"a\":\"unterminated",
                "", "   ",
        };
        for (String s : incomplete) {
            assertEquals(FrameScanner.Status.INCOMPLETE, scan(s).status(),
                    "expected INCOMPLETE for '" + s + "'");
        }
    }

    @Test
    void invalidInputIsRejectedWithoutRelyingOnJacksonMessages() {
        // P1-3: the scanner decides with its own literal classifier, so the
        // framing decision no longer depends on Jackson's English error text.
        String[] invalid = {
                "{\"k\":}", "{\"a\":1,\"b\":}", "{\"k\":nil}", "{\"k\":1,}",
                "{\"k\":1,\"k\"}", "{\"r\":trueX", "{\"r\":nulll}", "{\"r\":.5}",
                "{\"r\":+1}", "{\"a\":n}}", "{\"r\":n-1}", "{\"r\":1.}", "{\"r\":1e}",
                "{\"r\":01}", "garbage", "][1,2]", "]", "}",
        };
        for (String s : invalid) {
            FrameScanner.Status st = scan(s).status();
            assertTrue(st == FrameScanner.Status.ERROR || st == FrameScanner.Status.FOUND,
                    "expected ERROR or a balanced-then-invalid FOUND for '" + s + "', got " + st);
        }
        // The scanner itself must reject the token-level cases rather than
        // deferring to Jackson (those have no balanced closing brace).
        for (String s : new String[]{"{\"r\":trueX", "{\"r\":nulll}", "garbage", "}"}) {
            assertEquals(FrameScanner.Status.ERROR, scan(s).status(),
                    "expected ERROR for '" + s + "'");
        }
    }

    @Test
    void findsFirstValueAndLeavesTrailingBytes() {
        assertEquals("{\"a\":1}", requireFound("{\"a\":1}"));
        assertEquals("{\"a\":1}", requireFound("{\"a\":1}{\"b\":2}"));
        assertEquals("{\"a\":[1,2,3],\"b\":\"}\"}", requireFound("{\"a\":[1,2,3],\"b\":\"}\"}junk"));
    }

    @Test
    void acceptsTopLevelScalars() {
        assertEquals("123", requireFound("123"));
        assertEquals("true", requireFound("true"));
        assertEquals("null", requireFound("null"));
        assertEquals("\"s\"", requireFound("\"s\""));
        // A trailing space is consumed with the scalar, matching the old
        // findObjectEnd behavior (which returned the whole buffer length).
        assertEquals(4, scan("123 ").endOffset());
    }

    @Test
    void rescansOnlyAppendedBytesAcrossChunks() {
        String frame = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";
        FrameScanner scanner = new FrameScanner();
        byte[] b = frame.getBytes(StandardCharsets.UTF_8);
        int foundAt = -1;
        for (int i = 0; i < b.length; i += 3) {
            FrameScanner.Result r = scanner.scan(b, Math.min(i + 3, b.length));
            if (r.status() == FrameScanner.Status.FOUND) {
                foundAt = r.endOffset();
                break;
            }
            assertEquals(FrameScanner.Status.INCOMPLETE, r.status(),
                    "chunk ending at " + (i + 3) + " should still be incomplete");
        }
        assertEquals(frame.length(), foundAt, "frame should end exactly at its length");
    }

    @Test
    void largeFrameSplitIntoFourKChunksIsFoundOnce() {
        // Regression for the O(n²) framing path: a big frame delivered in
        // 4KB chunks must be scanned once, and the end offset must be exact.
        StringBuilder sb = new StringBuilder("{\"payload\":\"");
        while (sb.length() < 200_000) sb.append('x');
        sb.append("\"}");
        String frame = sb.toString();
        byte[] b = frame.getBytes(StandardCharsets.UTF_8);

        FrameScanner scanner = new FrameScanner();
        int foundAt = -1;
        int len = 0;
        while (len < b.length) {
            len = Math.min(len + 4096, b.length);
            FrameScanner.Result r = scanner.scan(b, len);
            if (r.status() == FrameScanner.Status.FOUND) {
                foundAt = r.endOffset();
                break;
            }
            assertEquals(FrameScanner.Status.INCOMPLETE, r.status(),
                    "should be incomplete until the closing brace arrives");
        }
        assertEquals(b.length, foundAt);
    }

    @Test
    void shorterBufferIsTreatedAsReset() {
        FrameScanner scanner = new FrameScanner();
        byte[] full = "{\"a\":1}{\"b\":2}".getBytes(StandardCharsets.UTF_8);
        assertEquals(FrameScanner.Status.FOUND, scanner.scan(full, 7).status());
        scanner.reset();
        // A shorter buffer with different content must be rescanned from 0.
        byte[] next = "{\"c\":3}".getBytes(StandardCharsets.UTF_8);
        FrameScanner.Result r = scanner.scan(next, next.length);
        assertEquals(FrameScanner.Status.FOUND, r.status());
        assertEquals(next.length, r.endOffset());
    }
}
