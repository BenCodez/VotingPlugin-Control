package com.bencodez.votingplugin.control.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class WebSessionStoreTest {
    private long seconds;
    private final WebSessionStore store = new WebSessionStore(new Clock() {
        @Override public Instant instant() { return Instant.ofEpochSecond(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
    });

    @Test void idleExpiryIsInclusiveAndSlidesOnUse() {
        var session = store.create("v1");
        seconds = 1799;
        assertEquals(session, store.authenticate(session.id(), "v1"));
        seconds += 1800;
        assertNull(store.authenticate(session.id(), "v1"));
    }

    @Test void activityCannotExtendEightHourLimit() {
        var session = store.create("v1");
        for (seconds = 900; seconds < 8 * 3600; seconds += 900) {
            assertEquals(session, store.authenticate(session.id(), "v1"));
        }
        assertNull(store.authenticate(session.id(), "v1"));
    }

    @Test void rotationAndLogoutInvalidateSessionsPermanently() {
        var first = store.create("v1");
        var second = store.create("v1");
        assertNotEquals(first.csrfToken(), second.csrfToken());
        assertNull(store.authenticate(first.id(), "v2"));
        assertNull(store.authenticate(first.id(), "v1"));
        assertEquals(second, store.authenticate(second.id(), "v1"));
        store.remove(second.id());
        assertNull(store.authenticate(second.id(), "v1"));
    }

    @Test void hundredAndFirstSessionEvictsTheOldest() {
        var first = store.create("v1");
        var second = store.create("v1");
        for (int i = 2; i < 101; i++) store.create("v1");
        assertNull(store.authenticate(first.id(), "v1"));
        assertEquals(second, store.authenticate(second.id(), "v1"));
    }
}
