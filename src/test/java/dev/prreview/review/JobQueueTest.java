package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class JobQueueTest {
    @TempDir Path dir;
    Policy policy;
    @BeforeEach void setup(){
        policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString())
            .withProperty("GITHUB_TOKEN","fixture").withProperty("GITHUB_WEBHOOK_SECRET","fixture")
            .withProperty("REVIEW_CONCURRENCY","2"));
    }
    @Test void duplicateDeliveriesAndConcurrentUpdatesOnlyRunNewestAfterCurrent()throws Exception {
        ReviewService reviews=mock(ReviewService.class);var mapper=new ObjectMapper();
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);var second=new CountDownLatch(1);
        List<Pull> seen=new CopyOnWriteArrayList<>();AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger();
        doAnswer(inv->{
            Pull p=inv.getArgument(0);peak.accumulateAndGet(active.incrementAndGet(),Math::max);seen.add(p);
            if(seen.size()==1){started.countDown();assertThat(release.await(4,TimeUnit.SECONDS)).isTrue();}
            else second.countDown();
            active.decrementAndGet();return null;
        }).when(reviews).review(any(),any());
        JobQueue queue=new JobQueue(policy,reviews,new Archive(policy,mapper),mapper);
        try {
            queue.start();
            Pull a=new Pull("owner/repo",3,"a".repeat(40)),b=new Pull("owner/repo",3,"b".repeat(40)),c=new Pull("owner/repo",3,"c".repeat(40));
            queue.enqueue("1",a,false);assertThat(started.await(4,TimeUnit.SECONDS)).isTrue();
            queue.enqueue("2",b,false);queue.enqueue("3",c,false);queue.enqueue("1",a,false);
            release.countDown();assertThat(second.await(4,TimeUnit.SECONDS)).isTrue();
            assertThat(seen).containsExactly(a,c);assertThat(peak.get()).isEqualTo(1);
        } finally {release.countDown();queue.stop();}
    }
    static void eventually(java.util.function.BooleanSupplier condition)throws InterruptedException {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        while(!condition.getAsBoolean()){if(System.nanoTime()>end)fail("条件在 4 秒内未满足");Thread.sleep(20);}
    }
    @Test void cleanupFailureDoesNotStopQueue()throws Exception {
        var mapper=new ObjectMapper();var reviews=mock(ReviewService.class);var done=new CountDownLatch(1);
        QueueState state=new QueueState();
        state.accept("old",new Pull("owner/repo",1,"a".repeat(40)),true,1);
        new JsonStore(mapper).write(dir.resolve("queue.json"),state);
        doThrow(new IllegalStateException("会话状态清理失败")).when(reviews).expire(any());
        doAnswer(inv->{done.countDown();return null;}).when(reviews).review(any(),any());
        JobQueue queue=new JobQueue(policy,reviews,new Archive(policy,mapper),mapper);
        try {
            queue.start();
            verify(reviews,timeout(4000)).expire(any());
            queue.enqueue("new",new Pull("owner/repo",2,"b".repeat(40)),false);
            assertThat(done.await(4,TimeUnit.SECONDS)).isTrue();
            assertThat(queue.healthy()).isTrue();
        } finally {queue.stop();}
    }
    @Test void storageFailureIsReportedByHealthAndRecoversWhenDiskIsBack()throws Exception {
        var mapper=new ObjectMapper();var reviews=mock(ReviewService.class);
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);var second=new CountDownLatch(1);
        AtomicInteger runs=new AtomicInteger();
        doAnswer(inv->{
            if(runs.incrementAndGet()==1){started.countDown();assertThat(release.await(4,TimeUnit.SECONDS)).isTrue();}
            else second.countDown();
            return null;
        }).when(reviews).review(any(),any());
        var archive=new Archive(policy,mapper);
        JobQueue queue=new JobQueue(policy,reviews,archive,mapper);
        var health=new RecordController(archive,queue);
        Path file=dir.resolve("queue.json");
        Pull next=new Pull("owner/repo",4,"b".repeat(40));
        try {
            queue.start();
            queue.enqueue("1",new Pull("owner/repo",3,"a".repeat(40)),false);
            assertThat(started.await(4,TimeUnit.SECONDS)).isTrue();
            Files.delete(file);Files.createDirectories(file.resolve("block"));
            release.countDown();
            eventually(()->!queue.healthy());
            assertThat(health.health().getStatusCode().value()).isEqualTo(503);
            assertThatThrownBy(()->queue.enqueue("2",next,false)).isInstanceOf(java.io.IOException.class);
            Files.delete(file.resolve("block"));Files.delete(file);
            eventually(queue::healthy);
            assertThat(health.health().getStatusCode().value()).isEqualTo(200);
            queue.enqueue("2",next,false);
            assertThat(second.await(4,TimeUnit.SECONDS)).isTrue();
        } finally {release.countDown();queue.stop();}
    }
    @Test void restartRecoversRunningWorkAndCleansOnlyManagedCheckoutPaths()throws Exception {
        var mapper=new ObjectMapper();var reviews=mock(ReviewService.class);var done=new CountDownLatch(1);
        Pull p=new Pull("owner/repo",3,"a".repeat(40));QueueState state=new QueueState();
        state.accept("fixture",p,false,1);state.claim(1,10,1000);
        new JsonStore(mapper).write(dir.resolve("queue.json"),state);
        Path stale=Files.createDirectories(dir.resolve("checkouts/review-stale"));Files.writeString(stale.resolve("code.txt"),"fixture-code");
        Path outside=Files.createDirectories(dir.resolve("other-app"));Files.writeString(outside.resolve("keep.txt"),"keep");
        doAnswer(inv->{done.countDown();return null;}).when(reviews).review(any(),any());
        JobQueue queue=new JobQueue(policy,reviews,new Archive(policy,mapper),mapper);
        try {queue.start();assertThat(done.await(4,TimeUnit.SECONDS)).isTrue();assertThat(stale).doesNotExist();assertThat(outside.resolve("keep.txt")).hasContent("keep");}
        finally {queue.stop();}
    }
}
