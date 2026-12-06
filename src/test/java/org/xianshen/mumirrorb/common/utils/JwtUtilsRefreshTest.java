package org.xianshen.mumirrorb.common.utils;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

class JwtUtilsRefreshTest {
    private JwtUtils utils(long expirationMs, long renewBeforeMs) {
        JwtUtils utils = new JwtUtils();
        ReflectionTestUtils.setField(utils, "secret", "test-secret-key-with-more-than-32-bytes-long");
        ReflectionTestUtils.setField(utils, "expiration", expirationMs);
        ReflectionTestUtils.setField(utils, "renewBeforeMs", renewBeforeMs);
        return utils;
    }

    @Test
    void renewsOnlyWhenTheRemainingLifetimeIsBelowTheThreshold() {
        JwtUtils soon = utils(60_000L, 120_000L);
        String token = soon.generateToken("user-1", "tester");
        String refreshed = soon.refreshIfNeeded(token);
        assertNotNull(refreshed);
        assertEquals("user-1", soon.getUserIdFromToken(refreshed));
        assertEquals("tester", soon.getUsernameFromToken(refreshed));

        JwtUtils stable = utils(1_000L, 0L);
        assertNull(stable.refreshIfNeeded(stable.generateToken("user-1", "tester")));
    }

    @Test
    void doesNotRenewAnInvalidToken() {
        assertNull(utils(1_000L, 2_000L).refreshIfNeeded("not-a-token"));
    }
}
