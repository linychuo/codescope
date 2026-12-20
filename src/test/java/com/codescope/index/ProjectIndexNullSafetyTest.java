package com.codescope.index;

import static org.junit.jupiter.api.Assertions.*;
import com.codescope.model.MethodKey;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Issue #15 N7/N8: two public {@link ProjectIndex} methods dereferenced
 * their arguments unconditionally and threw NPE on null. Neither is
 * reachable from the CLI/MCP path (the only callers pass non-null), but the
 * API should not blow up if a caller does.
 */
class ProjectIndexNullSafetyTest {

    private static final MethodKey FROM = new MethodKey("C", "m", 0, List.of());
    private static final MethodKey TO = new MethodKey("C", "n", 0, List.of());

    @Test
    void recordCallSiteWithNullLocationIsIgnored() {
        ProjectIndex index = new ProjectIndex();
        assertDoesNotThrow(() -> index.recordCallSite(FROM, TO, null, "C"));
        assertTrue(index.callSitesOfSet(TO).isEmpty(),
                "a null location must not produce a call site");
    }

    @Test
    void delegationOfNullReceiverReturnsNull() {
        ProjectIndex index = new ProjectIndex();
        index.recordDelegation(FROM, "C", TO);
        assertNull(index.delegationOf(FROM, null),
                "a null receiver must miss rather than NPE");
        assertEquals(TO, index.delegationOf(FROM, "C"));
    }
}
