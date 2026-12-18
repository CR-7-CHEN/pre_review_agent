package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.storage.DatabaseStore;
import dev.prreview.storage.JsonStore;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Component
public class JobQueue {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(JobQueue.class);
    private final Policy policy;
    private final ReviewService reviews;
    private final Archive archive;
    private final JsonStore store;
    private final ObjectMapper mapper;
    private final DatabaseStore db;
    private final Path file;
    private QueueState state;
    private final ExecutorService workers;
    private final ScheduledExecutorService scheduler;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private int running;
    private volatile boolean stopping, storageFailed;
    private long lastPrune;

    @Autowired
    public JobQueue(Policy policy,ReviewService reviews,Archive archive,ObjectMapper mapper,ObjectProvider<DatabaseStore> dbProvider)throws IOException {
        this(policy,reviews,archive,mapper,dbProvider.getIfAvailable());
    }
    public JobQueue(Policy policy,ReviewService reviews,Archive archive,ObjectMapper mapper)throws IOException {
        this(policy,reviews,archive,mapper,(DatabaseStore)null);
    }
    public JobQueue(Policy policy,ReviewService reviews,Archive archive,ObjectMapper mapper,DatabaseStore db)throws IOException {
        this.policy=policy;this.reviews=reviews;this.archive=archive;this.mapper=mapper;this.db=db;store=new JsonStore(mapper);
        Files.createDirectories(policy.data);file=policy.data.resolve("queue.json");
        lockChannel=FileChannel.open(policy.data.resolve("instance.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        lock=lockChannel.tryLock();
        if(lock==null){lockChannel.close();throw new IllegalStateException("同一数据卷只允许一个服务实例");}
        RepoCheckout.cleanStale(policy.data);
        reviews.recoverDeliveries();
        state=loadState();state.recover();persist();
        workers=Executors.newFixedThreadPool(policy.concurrency,r->{Thread t=new Thread(r,"review-worker");t.setDaemon(true);return t;});
        scheduler=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"review-queue");t.setDaemon(true);return t;});
    }
    private QueueState loadState()throws IOException {
        if(db!=null) {
            var json=db.loadQueueState();
            return json.isPresent()?mapper.readValue(json.get(),QueueState.class):new QueueState();
        }
        return store.read(file,QueueState.class).orElseGet(QueueState::new);
    }
    @EventListener(ApplicationReadyEvent.class)
    public void start(){scheduler.scheduleWithFixedDelay(this::tick,0,200,TimeUnit.MILLISECONDS);}
    public void enqueue(String delivery,Pull pull,boolean closed)throws IOException {
        enqueue(delivery,pull,closed,false);
    }
    public synchronized void enqueue(String delivery,Pull pull,boolean closed,boolean retargeted)throws IOException {
        if(stopping)throw new IOException("队列暂不可用");
        byte[] previous=mapper.writeValueAsBytes(state);
        state.accept(delivery,pull,closed,retargeted,System.currentTimeMillis());
        try{persist();}catch(IOException e){state=mapper.readValue(previous,QueueState.class);storageFailed();throw e;}
        archive.setPrState(pull,closed);
    }
    public boolean healthy(){return !stopping&&!storageFailed;}
    private synchronized boolean active(Pull pull){return state.active(pull);}
    private void tick() {
        try {
            synchronized(this) {
                if(stopping)return;
                if(storageFailed) {
                    try{persist();}catch(IOException e){return;}
                    LOG.info("队列状态已重新写入数据卷，恢复接收任务");
                }
                long now=System.currentTimeMillis();
                if(now-lastPrune>3600000){lastPrune=now;prune(now);}
                while(running<policy.concurrency) {
                    Pull job=state.claim(now,policy.perWindow,policy.windowSeconds*1000L);
                    if(job==null)break;
                    try{persist();}catch(IOException e){state.unclaim(job,now);storageFailed();return;}
                    running++;
                    workers.submit(()->run(job));
                }
            }
        }catch(RuntimeException e){
            LOG.error("队列调度异常，将在下次调度时重试");
        }
    }
    private void prune(long now) {
        state.deliveries.entrySet().removeIf(e->e.getValue()<now-Duration.ofDays(policy.deliveriesDays).toMillis());
        var expired=state.slots.entrySet().stream().filter(e->e.getValue().running==null&&e.getValue().closedAt!=null&&
            e.getValue().closedAt<now-Duration.ofDays(policy.closedDays).toMillis()).map(Map.Entry::getKey).toList();
        for(String key:expired) {
            try{reviews.expire(Pull.fromKey(key,"0".repeat(40)));state.slots.remove(key);}
            catch(Exception e){LOG.error("已关闭 PR 的会话清理失败，将在下次清理时重试");}
        }
        try{archive.prune(policy.recordsDays);}catch(IOException e){LOG.error("过期评审记录清理失败，将在下次清理时重试");}
        try{persist();}catch(IOException e){storageFailed();}
    }
    private void run(Pull job) {
        try{reviews.review(job,()->active(job));}
        catch(Exception e){LOG.error("任务状态保存失败，请检查数据卷");}
        finally {
            synchronized(this){running--;state.finish(job);try{persist();}catch(IOException e){storageFailed();}}
        }
    }
    private void storageFailed() {
        if(!storageFailed)LOG.error("队列状态写入数据卷失败，暂停接收任务并持续重试，请检查数据卷");
        storageFailed=true;
    }
    private void persist()throws IOException{
        if(db!=null) {
            try { db.saveQueueState(mapper.writeValueAsString(state)); }
            catch(RuntimeException e) { throw new IOException("队列状态写入数据库失败", e); }
        } else {
            store.write(file,state);
        }
        storageFailed=false;
    }
    @PreDestroy public void stop() {
        stopping=true;scheduler.shutdownNow();workers.shutdown();
        try{if(!workers.awaitTermination(25,TimeUnit.SECONDS)){workers.shutdownNow();workers.awaitTermination(5,TimeUnit.SECONDS);}}
        catch(InterruptedException e){workers.shutdownNow();Thread.currentThread().interrupt();}
        try{lock.release();lockChannel.close();}catch(IOException ignored){}
    }
}
