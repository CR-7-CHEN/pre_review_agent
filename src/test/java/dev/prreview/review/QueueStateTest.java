package dev.prreview.review;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QueueStateTest {
    @Test void replayDoesNotReplaceNewestAndClosedPrCancelsWork() {
        QueueState queue = new QueueState();
        Pull a = new Pull("owner/repo", 7, "a".repeat(40));
        Pull b = new Pull("owner/repo", 7, "b".repeat(40));
        queue.accept("delivery-1", a, false, 1000);
        assertThat(queue.claim(1000,1,5000)).isEqualTo(a);
        queue.accept("delivery-2", b, false, 1100);
        queue.accept("delivery-1", a, false, 1200);
        assertThat(queue.claim(4000,1,5000)).isNull();
        queue.finish(a);
        assertThat(queue.claim(5999,1,5000)).isNull();
        assertThat(queue.claim(6000,1,5000)).isEqualTo(b);
        queue.accept("delivery-3", b, true, 6100);
        assertThat(queue.active(b)).isFalse();
        queue.finish(b);
        assertThat(queue.claim(20000,1,5000)).isNull();
    }
}
