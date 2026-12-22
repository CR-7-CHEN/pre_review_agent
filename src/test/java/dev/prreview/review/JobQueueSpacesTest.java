package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.space.Space;
import dev.prreview.space.SpaceRegistry;
import dev.prreview.storage.DatabaseStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobQueueSpacesTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final SpaceRegistry registry = mock(SpaceRegistry.class);
    final List<String> started = new CopyOnWriteArrayList<>();
    final Semaphore finish = new Semaphore(0);
    JobQueue queue;

    private Space space(int id, String workers) {
        Policy policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.resolve("s" + id).toString())
            .withProperty("REVIEW_CONCURRENCY", workers));
        ReviewService reviews = mock(ReviewService.class);
        doAnswer(inv -> {
            started.add(id + ":" + inv.<Pull>getArgument(0).number());
            finish.acquire();
            return null;
        }).when(reviews).review(any(), any());
        Space space = new Space(id, policy, mock(DatabaseStore.class), null, null, mock(Archive.class), null, null, reviews, mock(PrStateSyncService.class));
        when(registry.get(id)).thenReturn(space);
        when(registry.isActive(id)).thenReturn(true);
        if (id == 1) when(registry.first()).thenReturn(space);
        return space;
    }

    private static Pull pull(int number) { return new Pull("owner/repo", number, "a".repeat(40)); }

    @AfterEach void stop() { finish.release(1000); if (queue != null) queue.stop(); }

    @Test @Timeout(20) void aBusySpaceDoesNotStarveTheOthers() throws Exception {
        space(1, "1"); space(2, "1");
        queue = new JobQueue(registry, mapper);
        queue.start();
        for (int n = 1; n <= 20; n++) queue.enqueue(1, "a" + n, pull(n), false, false);
        JobQueueTest.eventually(() -> started.size() == 1);
        queue.enqueue(2, "b1", pull(1), false, false);
        finish.release();
        JobQueueTest.eventually(() -> started.size() == 2);
        assertThat(started.get(1)).isEqualTo("2:1");
        finish.release();
        JobQueueTest.eventually(() -> started.size() == 3);
        assertThat(started.get(2)).startsWith("1:");
    }

    @Test @Timeout(20) void aSingleSpaceMayUseEveryWorker() throws Exception {
        space(1, "3");
        queue = new JobQueue(registry, mapper);
        queue.start();
        for (int n = 1; n <= 3; n++) queue.enqueue(1, "a" + n, pull(n), false, false);
        JobQueueTest.eventually(() -> started.size() == 3);
    }

    @Test @Timeout(20) void theSamePullRequestAndDeliveryIdAreIndependentAcrossSpaces() throws Exception {
        space(1, "2"); space(2, "2");
        queue = new JobQueue(registry, mapper);
        queue.start();
        queue.enqueue(1, "same", pull(7), false, false);
        queue.enqueue(2, "same", pull(7), false, false);
        JobQueueTest.eventually(() -> started.size() == 2);
        assertThat(started).containsExactlyInAnyOrder("1:7", "2:7");
        queue.enqueue(1, "close", pull(7), true, false);
        assertThat(active(1)).isFalse();
        assertThat(active(2)).isTrue();
    }

    @Test @Timeout(20) void stoppingASpaceCancelsItsRunningAndWaitingWorkOnly() throws Exception {
        space(1, "2"); space(2, "2");
        queue = new JobQueue(registry, mapper);
        queue.start();
        queue.enqueue(1, "a", pull(1), false, false);
        queue.enqueue(2, "b", pull(1), false, false);
        JobQueueTest.eventually(() -> started.size() == 2);
        queue.enqueue(2, "c", pull(2), false, false);
        doAnswer(inv -> { when(registry.isActive(2)).thenReturn(false); return null; }).when(registry).setActive(2, false);
        queue.stopSpace(2);
        assertThat(active(2)).isFalse();
        assertThat(active(1)).isTrue();
        queue.enqueue(2, "late", pull(3), false, false);
        finish.release(10);
        Thread.sleep(600);
        assertThat(started).hasSize(2);
    }

    @Test @Timeout(20) void aBrokenSpaceNeitherBlocksOthersNorHidesFromHealth() throws Exception {
        space(1, "2");
        Space broken = space(2, "2");
        queue = new JobQueue(registry, mapper);
        queue.start();
        queue.enqueue(2, "b0", pull(1), true, false);
        AtomicBoolean down = new AtomicBoolean(true);
        doAnswer(inv -> { if (down.get()) throw new IllegalStateException("写入失败"); return null; }).when(broken.db()).saveQueueState(any());
        assertThatThrownBy(() -> queue.enqueue(2, "b1", pull(2), false, false)).isInstanceOf(java.io.IOException.class);
        assertThat(queue.healthy()).isFalse();
        queue.enqueue(1, "a1", pull(1), false, false);
        JobQueueTest.eventually(() -> started.contains("1:1"));
        down.set(false);
        JobQueueTest.eventually(queue::healthy);
        queue.enqueue(2, "b1", pull(2), false, false);
        JobQueueTest.eventually(() -> started.contains("2:2"));
    }

    @Test @Timeout(20) void restartResumesWaitingWorkAndUndeliveredNotificationsOfOtherSpaces() throws Exception {
        space(1, "2");
        Space other = space(2, "2");
        QueueState saved = new QueueState();
        saved.accept("d", pull(5), false, 1);
        when(other.db().loadQueueState()).thenReturn(Optional.of(mapper.writeValueAsString(saved)));
        when(registry.othersWithWork()).thenReturn(List.of(2));
        queue = new JobQueue(registry, mapper);
        queue.start();
        JobQueueTest.eventually(() -> started.contains("2:5"));
        verify(other.reviews()).recoverDeliveries();
        verify(other.prStates()).scheduleStartupSync();
    }

    private boolean active(int space) {
        var calls = mockingDetails(registry.get(space).reviews()).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("review")).toList();
        return ((BooleanSupplier) calls.get(calls.size() - 1).getArgument(1)).getAsBoolean();
    }
}
