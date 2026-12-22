package dev.prreview.admin;

import org.junit.jupiter.api.*;
import java.time.*;
import static org.assertj.core.api.Assertions.*;

class AttemptWindowTest {
    private Instant now=Instant.parse("2026-12-22T00:00:00Z");
    private final Clock clock=new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    @Test void theLockLastsItsFullLengthFromTheLastFailure() {
        var window=new AttemptWindow(3,Duration.ofMinutes(5),Duration.ofMinutes(5),clock);
        for(int i=0;i<3;i++) { assertThat(window.tryAcquire("a")).isTrue(); window.failed("a"); now=now.plusSeconds(60); }
        assertThat(window.tryAcquire("a")).isFalse();
        assertThat(window.tryAcquire("b")).isTrue();
        now=now.plusSeconds(239);
        assertThat(window.tryAcquire("a")).isFalse();
        now=now.plusSeconds(2);
        assertThat(window.tryAcquire("a")).isTrue();
    }
    @Test void attemptsStillInProgressCountTowardTheLimit() {
        var window=new AttemptWindow(2,Duration.ofMinutes(5),Duration.ofMinutes(5),clock);
        assertThat(window.tryAcquire("a")).isTrue();
        assertThat(window.tryAcquire("a")).isTrue();
        assertThat(window.tryAcquire("a")).isFalse();
        window.release("a");
        assertThat(window.tryAcquire("a")).isTrue();
    }
    @Test void oldAttemptsExpire() {
        var window=new AttemptWindow(1,Duration.ofMinutes(1),clock);
        assertThat(window.tryAcquire("a")).isTrue();
        assertThat(window.tryAcquire("a")).isFalse();
        now=now.plusSeconds(61);
        assertThat(window.tryAcquire("a")).isTrue();
    }
}
