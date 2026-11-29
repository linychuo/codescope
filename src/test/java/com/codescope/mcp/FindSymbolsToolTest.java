package com.codescope.mcp;

import static org.junit.jupiter.api.Assertions.*;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Argument-adapter tests for {@link FindSymbolsTool}. The service layer is
 * covered by {@code FindSymbolsServiceTest}; these lock in the tool-level
 * parsing contract the MCP server relies on to label a bad argument as
 * "Invalid arguments" rather than a generic tool failure.
 */
class FindSymbolsToolTest {

    /** A project path that is never touched: argument parsing fails before the service call. */
    private static final String UNUSED_PROJECT = "/nonexistent-codescope-project";

    private static Map<String, Object> args(Object limit, Object offset) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("query", "anything");
        m.put("project", UNUSED_PROJECT);
        if (limit != null) m.put("limit", limit);
        if (offset != null) m.put("offset", offset);
        return m;
    }

    @Test
    void nonIntegralLimitIsRejected() {
        FindSymbolsTool tool = new FindSymbolsTool();
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> tool.invoke(args(1.5, null)));
        assertTrue(ex.getMessage().contains("integer"),
                "the error must say the value is not an integer, got: " + ex.getMessage());
    }

    @Test
    void nonIntegralOffsetIsRejected() {
        FindSymbolsTool tool = new FindSymbolsTool();
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> tool.invoke(args(null, 2.25)));
        assertTrue(ex.getMessage().contains("integer"),
                "the error must say the value is not an integer, got: " + ex.getMessage());
    }

    @Test
    void outOfIntRangeLimitIsRejected() {
        // 4294967297 used to truncate to 1 via Number.intValue() and
        // silently select the wrong window.
        FindSymbolsTool tool = new FindSymbolsTool();
        assertThrows(IllegalArgumentException.class,
                () -> tool.invoke(args(4294967297L, null)));
    }
}
