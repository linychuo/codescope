package com.codescope.mcp;

import java.nio.charset.StandardCharsets;

/**
 * Incremental scanner that finds the end of the first top-level JSON value
 * in a byte buffer, rescanning only the bytes appended since the previous
 * call.
 *
 * <p>Why this exists: {@link McpServer}'s read loop used to call
 * {@code buf.toByteArray()} and re-parse the whole buffer with a fresh
 * Jackson parser on every 4KB chunk. A frame split across N chunks therefore
 * cost O(N²) — a 16MB frame meant ~4000 full copies plus ~4000 full parser
 * passes. This scanner keeps its structural state across calls, so each byte
 * is examined exactly once and the buffer is never copied.
 *
 * <p>It is a <em>structural</em> scanner, not a full JSON validator: it finds
 * a balanced candidate end and lets Jackson validate the sliced frame (so
 * trailing commas, missing colons, etc. are still reported as parse errors).
 * What it adds on top of brace counting is a small literal classifier, so it
 * can tell an <em>incomplete</em> prefix ({@code {"r":n} → wait for more)
 * from an <em>invalid</em> one ({@code {"r":truex} → never valid) without
 * relying on Jackson's English error messages. That removes the coupling to
 * parser message text that used to live in {@code isStreamingIncomplete}.
 */
final class FrameScanner {

    /** Outcome of scanning a buffer. */
    enum Status {
        /** No complete top-level value yet; more bytes may complete it. */
        INCOMPLETE,
        /** A complete top-level value ends at {@link Result#endOffset()}. */
        FOUND,
        /** The buffer cannot become valid JSON; the caller should reset it. */
        ERROR
    }

    /** Result of one scan. Exactly one of {@code endOffset} / {@code error} is meaningful. */
    record Result(Status status, int endOffset, String error) {
        static Result incomplete() { return new Result(Status.INCOMPLETE, -1, null); }
        static Result found(int endOffset) { return new Result(Status.FOUND, endOffset, null); }
        static Result error(String message) { return new Result(Status.ERROR, -1, message); }
    }

    /** Classifier for a bare (non-string) token: keyword or number. */
    private static final int INVALID = 0;
    private static final int COMPLETE = 1;
    private static final int PREFIX = 2;

    // Scanner state, preserved across calls so the buffer can grow.
    private int scanned;
    private int depth;
    private boolean inString;
    private boolean escape;
    private int tokenStart = -1;
    /** True once a complete scalar value has been seen at depth 0. */
    private boolean sawScalar;

    /** Clears all state. Call after the buffer has been consumed or reset. */
    void reset() {
        scanned = 0;
        depth = 0;
        inString = false;
        escape = false;
        tokenStart = -1;
        sawScalar = false;
    }

    /**
     * Scans {@code bytes[0..len)} for the end of the first top-level JSON
     * value, resuming from the previous call. The buffer must be stable
     * between calls (bytes are only appended); a shorter buffer is treated as
     * a reset and rescanned from the start.
     */
    Result scan(byte[] bytes, int len) {
        if (len < scanned) reset();
        for (int i = scanned; i < len; i++) {
            Result r = processByte(bytes, i);
            if (r != null) {
                scanned = i + 1;
                return r;
            }
        }
        scanned = len;
        return atEndOfBuffer(bytes, len);
    }

    /** @return a terminal result, or null to keep scanning. */
    private Result processByte(byte[] bytes, int i) {
        byte b = bytes[i];
        if (inString) {
            if (escape) {
                escape = false;
            } else if (b == '\\') {
                escape = true;
            } else if (b == '"') {
                inString = false;
                if (depth == 0) sawScalar = true;
            }
            return null;
        }
        if (b == '"') {
            inString = true;
            return null;
        }
        if (b == '{' || b == '[') {
            Result err = closeToken(bytes, i);
            if (err != null) return err;
            depth++;
            return null;
        }
        if (b == '}' || b == ']') {
            Result err = closeToken(bytes, i);
            if (err != null) return err;
            depth--;
            if (depth < 0) return Result.error("unexpected closing bracket at byte " + i);
            if (depth == 0) return Result.found(i + 1);
            return null;
        }
        if (isWhitespace(b) || b == ',' || b == ':') {
            Result err = closeToken(bytes, i);
            if (err != null) return err;
            return null;
        }
        if (tokenStart < 0) tokenStart = i;
        return null;
    }

    /**
     * Classifies and closes the bare token {@code bytes[tokenStart..i)} that
     * the current byte terminates. A terminated token must be a complete
     * literal; a strict prefix ({@code n}, {@code tru}, {@code 1.}) can no
     * longer be extended, so it is an error here.
     */
    private Result closeToken(byte[] bytes, int i) {
        if (tokenStart < 0) return null;
        int start = tokenStart;
        tokenStart = -1;
        int kind = classifyBareToken(bytes, start, i);
        if (kind == COMPLETE) {
            if (depth == 0) sawScalar = true;
            return null;
        }
        return Result.error("invalid token '" + token(bytes, start, i)
                + "' at byte " + start);
    }

    /** Classifies the buffer tail after the last byte has been processed. */
    private Result atEndOfBuffer(byte[] bytes, int len) {
        if (inString || escape) return Result.incomplete();
        if (tokenStart >= 0) {
            int start = tokenStart;
            tokenStart = -1;
            int kind = classifyBareToken(bytes, start, len);
            if (kind == INVALID) {
                return Result.error("invalid token '" + token(bytes, start, len)
                        + "' at byte " + start);
            }
            if (kind == COMPLETE) {
                if (depth == 0) return Result.found(len);
                return Result.incomplete();
            }
            return Result.incomplete();   // PREFIX — more bytes may extend it
        }
        if (depth == 0 && sawScalar) return Result.found(len);
        return Result.incomplete();
    }

    private static String token(byte[] bytes, int start, int end) {
        return new String(bytes, start, end - start, StandardCharsets.US_ASCII);
    }

    private static boolean isWhitespace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r';
    }

    /**
     * Classifies a bare token as a JSON literal or number.
     * Keywords: exact match is {@link #COMPLETE}; a strict prefix of
     * {@code null}/{@code true}/{@code false} is {@link #PREFIX}; anything
     * else falls through to the number check.
     */
    private static int classifyBareToken(byte[] b, int start, int end) {
        int len = end - start;
        if (len == 0) return PREFIX;
        String tok = token(b, start, end);
        if (tok.equals("null") || tok.equals("true") || tok.equals("false")) return COMPLETE;
        if (isStrictPrefixOfKeyword(tok)) return PREFIX;
        return classifyNumber(b, start, end);
    }

    private static boolean isStrictPrefixOfKeyword(String tok) {
        if (tok.isEmpty()) return false;
        return "null".startsWith(tok) && !tok.equals("null")
                || "true".startsWith(tok) && !tok.equals("true")
                || "false".startsWith(tok) && !tok.equals("false");
    }

    /**
     * Classifies a JSON number, or a prefix of one. A trailing partial
     * number ({@code 1.}, {@code 1e}, {@code -}) is {@link #PREFIX} because
     * more digits can still arrive; a malformed one ({@code .5}, {@code +1},
     * {@code 01}) is {@link #INVALID}.
     */
    private static int classifyNumber(byte[] b, int start, int end) {
        int i = start;
        if (i < end && b[i] == '-') i++;
        // Integer part.
        if (i >= end) return PREFIX;                 // "-" so far
        if (b[i] == '0') {
            i++;
            if (i < end && isDigit(b[i])) return INVALID;   // leading zero: 01
        } else if (b[i] >= '1' && b[i] <= '9') {
            while (i < end && isDigit(b[i])) i++;
        } else {
            return INVALID;                          // ".5", "+1", "n", ...
        }
        // Fraction.
        if (i < end && b[i] == '.') {
            i++;
            if (i >= end) return PREFIX;             // "1."
            if (!isDigit(b[i])) return INVALID;
            while (i < end && isDigit(b[i])) i++;
        }
        // Exponent.
        if (i < end && (b[i] == 'e' || b[i] == 'E')) {
            i++;
            if (i < end && (b[i] == '+' || b[i] == '-')) i++;
            if (i >= end) return PREFIX;             // "1e", "1e+"
            if (!isDigit(b[i])) return INVALID;
            while (i < end && isDigit(b[i])) i++;
        }
        return i == end ? COMPLETE : INVALID;
    }

    private static boolean isDigit(byte b) {
        return b >= '0' && b <= '9';
    }
}
