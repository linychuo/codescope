package com.codescope.index;

/**
 * Thrown when an index build is aborted because the calling thread was
 * interrupted — the MCP {@code notifications/cancelled} path interrupts the
 * tools/call worker so a long {@code trace_callers} does not keep burning
 * CPU after the host has cancelled it.
 *
 * <p>Package-private: it is an internal control-flow signal, never surfaced
 * to users as a diagnostic. {@link JdtIndexer} and {@link CallSiteVisitor}
 * rethrow it past their per-file {@code catch (RuntimeException)} handlers so
 * a cancelled build stops instead of being recorded as a skipped file.
 */
final class BuildCancelledException extends RuntimeException {
    BuildCancelledException(String message) {
        super(message);
    }

    BuildCancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}
