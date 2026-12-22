package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.space.Space;
import dev.prreview.space.SpaceRegistry;
import dev.prreview.storage.DatabaseStore;
import dev.prreview.storage.JsonStore;
import jakarta.annotation.PreDestroy;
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

/** 全部空间共用工作线程，每个空间各有一条队列；有空闲名额时在各空间之间轮流取任务。 */
@Component
public class JobQueue {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(JobQueue.class);
    private static final class Lane {
        final int space;
        final ReviewService reviews;
        final Archive archive;
        final DatabaseStore db;
        QueueState state;
        int running;
        volatile boolean storageFailed;
        volatile boolean ready=true;
        Lane(int space,ReviewService reviews,Archive archive,DatabaseStore db) {
            this.space=space;this.reviews=reviews;this.archive=archive;this.db=db;
        }
    }
    private final Policy policy;
    private final SpaceRegistry spaces;
    private final JsonStore store;
    private final ObjectMapper mapper;
    private final Path file;
    private final List<Lane> lanes=new CopyOnWriteArrayList<>();
    private final ExecutorService workers;
    private final ScheduledExecutorService scheduler;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private int running,nextLane;
    private volatile boolean stopping;
    private long lastPrune,nextPurge;
    private final Set<Integer> removed=ConcurrentHashMap.newKeySet();

    @Autowired
    public JobQueue(SpaceRegistry spaces,ObjectMapper mapper)throws IOException {
        this(spaces.first().policy(),spaces.first().reviews(),spaces.first().archive(),mapper,spaces.first().db(),spaces);
    }
    public JobQueue(Policy policy,ReviewService reviews,Archive archive,ObjectMapper mapper)throws IOException {
        this(policy,reviews,archive,mapper,null,null);
    }
    private JobQueue(Policy policy,ReviewService reviews,Archive archive,ObjectMapper mapper,DatabaseStore db,SpaceRegistry spaces)throws IOException {
        this.policy=policy;this.mapper=mapper;this.spaces=spaces;store=new JsonStore(mapper);
        Files.createDirectories(policy.data);file=policy.data.resolve("queue.json");
        lockChannel=FileChannel.open(policy.data.resolve("instance.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        lock=lockChannel.tryLock();
        if(lock==null){lockChannel.close();throw new IllegalStateException("同一数据卷只允许一个服务实例");}
        RepoCheckout.cleanStale(policy.data);
        reviews.recoverDeliveries();
        lanes.add(open(new Lane(DatabaseStore.FIRST_SPACE,reviews,archive,db)));
        workers=Executors.newFixedThreadPool(policy.concurrency,r->{Thread t=new Thread(r,"review-worker");t.setDaemon(true);return t;});
        scheduler=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"review-queue");t.setDaemon(true);return t;});
    }
    private Lane open(Lane lane)throws IOException {
        lane.state=loadState(lane);lane.state.recover();persist(lane);
        return lane;
    }
    private QueueState loadState(Lane lane)throws IOException {
        if(lane.db!=null) {
            var json=lane.db.loadQueueState();
            return json.isPresent()?mapper.readValue(json.get(),QueueState.class):new QueueState();
        }
        return store.read(file,QueueState.class).orElseGet(QueueState::new);
    }
    private Lane lane(int space)throws IOException {
        for(Lane lane:lanes)if(lane.space==space)return lane;
        if(spaces==null)throw new IOException("空间不存在");
        Space target=spaces.get(space);
        RepoCheckout.cleanStale(target.policy().data);
        Lane lane=open(new Lane(space,target.reviews(),target.archive(),target.db()));
        lanes.add(lane);
        return lane;
    }
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        scheduler.scheduleWithFixedDelay(this::tick,0,200,TimeUnit.MILLISECONDS);
        if(spaces!=null) {
            removed.addAll(spaces.deleted());
            Thread recovery=new Thread(this::recoverOtherSpaces,"space-recovery");
            recovery.setDaemon(true);recovery.start();
        }
    }
    /** 补发通知要连外部服务，所以放在后台逐个空间做；某个空间出错不影响其他空间。 */
    private void recoverOtherSpaces() {
        List<Integer> ids;
        try{ids=spaces.othersWithWork();}
        catch(RuntimeException e){LOG.error("读取待恢复的空间失败，重启后重试");return;}
        for(int id:ids) {
            if(stopping)return;
            Lane lane=null;
            try {
                synchronized(this){lane=lane(id);lane.ready=false;}
                lane.reviews.recoverDeliveries();
                spaces.get(id).prStates().scheduleStartupSync();
            } catch(Exception e) {
                LOG.error("空间 {} 的任务或通知恢复失败",id);
            } finally {
                if(lane!=null)lane.ready=true;
            }
        }
    }
    public void enqueue(String delivery,Pull pull,boolean closed)throws IOException {
        enqueue(delivery,pull,closed,false);
    }
    public void enqueue(String delivery,Pull pull,boolean closed,boolean retargeted)throws IOException {
        enqueue(DatabaseStore.FIRST_SPACE,delivery,pull,closed,retargeted);
    }
    public synchronized void enqueue(int space,String delivery,Pull pull,boolean closed,boolean retargeted)throws IOException {
        if(stopping)throw new IOException("队列暂不可用");
        if(spaces!=null&&!spaces.isActive(space))return;
        Lane lane=lane(space);
        byte[] previous=mapper.writeValueAsBytes(lane.state);
        lane.state.accept(delivery,pull,closed,retargeted,System.currentTimeMillis());
        try{persist(lane);}catch(IOException e){lane.state=mapper.readValue(previous,QueueState.class);storageFailed(lane);throw e;}
        lane.archive.setPrState(pull,closed);
    }
    /** 停用空间：先改状态挡住新的 webhook，再取消排队和正在运行的评审。 */
    public synchronized void stopSpace(int space)throws IOException {
        spaces.setActive(space,false);
        Lane lane=lane(space);
        lane.state.cancelAll();
        try{persist(lane);}catch(IOException e){storageFailed(lane);throw e;}
    }
    /** 空间已注销：取消它的任务，等正在运行的评审退出后由调度线程清除数据；清除失败会重试。 */
    public synchronized void removeSpace(int space) {
        for(Lane lane:lanes)if(lane.space==space)lane.state.cancelAll();
        removed.add(space);
    }
    private void purgeRemoved(long now) {
        if(removed.isEmpty()||now<nextPurge)return;
        for(int space:List.copyOf(removed)) {
            synchronized(this) {
                if(stopping)return;
                if(lanes.stream().anyMatch(lane->lane.space==space&&(lane.running>0||!lane.ready)))continue;
                lanes.removeIf(lane->lane.space==space);
            }
            try{spaces.purge(space);removed.remove(space);LOG.info("已注销空间 {} 的数据已清除",space);}
            catch(IOException|RuntimeException e){nextPurge=now+60000;LOG.error("已注销空间 {} 的数据清除失败，稍后重试",space);}
        }
    }
    public void resumeSpace(int space) { spaces.setActive(space,true); }
    /** @return 空间不存在时为 false */
    public boolean setSpaceActive(int space,boolean active)throws IOException {
        if(!spaces.exists(space))return false;
        if(active)resumeSpace(space);else stopSpace(space);
        return true;
    }
    public boolean healthy(){return !stopping&&lanes.stream().noneMatch(lane->lane.storageFailed);}
    private synchronized boolean active(Lane lane,Pull pull){return lane.state.active(pull);}
    private void tick() {
        try {
            synchronized(this) {
                if(stopping)return;
                for(Lane lane:lanes)if(lane.storageFailed) {
                    try{persist(lane);LOG.info("队列状态已重新写入数据卷，恢复接收任务");}
                    catch(IOException e){/* 仍然标记为失败，本轮跳过该空间 */}
                }
                long now=System.currentTimeMillis();
                if(now-lastPrune>3600000) {
                    lastPrune=now;
                    for(Lane lane:lanes) {
                        if(lane.storageFailed)continue;
                        try{prune(lane,now);}
                        catch(RuntimeException e){LOG.error("空间 {} 的过期数据清理失败，将在下次清理时重试",lane.space);}
                    }
                }
                while(running<policy.concurrency&&startNext(now));
            }
            purgeRemoved(System.currentTimeMillis());
        }catch(RuntimeException e){
            LOG.error("队列调度异常，将在下次调度时重试");
        }
    }
    private boolean startNext(long now) {
        for(int i=0;i<lanes.size();i++) {
            int index=(nextLane+i)%lanes.size();
            Lane lane=lanes.get(index);
            if(!lane.ready||lane.storageFailed)continue;
            Pull job=lane.state.claim(now,policy.perWindow,policy.windowSeconds*1000L);
            if(job==null)continue;
            try{persist(lane);}catch(IOException e){lane.state.unclaim(job,now);storageFailed(lane);continue;}
            // 不在这里取模：只有一个空间时会归零，之后新来的空间就轮不到先取
            nextLane=index+1;
            running++;lane.running++;
            workers.submit(()->run(lane,job));
            return true;
        }
        return false;
    }
    private void prune(Lane lane,long now) {
        QueueState state=lane.state;
        state.deliveries.entrySet().removeIf(e->e.getValue()<now-Duration.ofDays(policy.deliveriesDays).toMillis());
        var expired=state.slots.entrySet().stream().filter(e->e.getValue().running==null&&e.getValue().closedAt!=null&&
            e.getValue().closedAt<now-Duration.ofDays(policy.closedDays).toMillis()).map(Map.Entry::getKey).toList();
        for(String key:expired) {
            try{lane.reviews.expire(Pull.fromKey(key,"0".repeat(40)));state.slots.remove(key);}
            catch(Exception e){LOG.error("已关闭 PR 的会话清理失败，将在下次清理时重试");}
        }
        try{lane.archive.prune(policy.recordsDays);}catch(IOException e){LOG.error("过期评审记录清理失败，将在下次清理时重试");}
        try{persist(lane);}catch(IOException e){storageFailed(lane);}
    }
    private void run(Lane lane,Pull job) {
        try{lane.reviews.review(job,()->active(lane,job));}
        catch(Exception e){LOG.error("任务状态保存失败，请检查数据卷");}
        finally {
            synchronized(this){running--;lane.running--;lane.state.finish(job);try{persist(lane);}catch(IOException e){storageFailed(lane);}}
        }
    }
    private static void storageFailed(Lane lane) {
        if(!lane.storageFailed)LOG.error("队列状态写入数据卷失败，暂停接收任务并持续重试，请检查数据卷");
        lane.storageFailed=true;
    }
    private void persist(Lane lane)throws IOException{
        if(lane.db!=null) {
            try { lane.db.saveQueueState(mapper.writeValueAsString(lane.state)); }
            catch(RuntimeException e) { throw new IOException("队列状态写入数据库失败", e); }
        } else {
            store.write(file,lane.state);
        }
        lane.storageFailed=false;
    }
    @PreDestroy public void stop() {
        stopping=true;scheduler.shutdownNow();workers.shutdown();
        try{if(!workers.awaitTermination(25,TimeUnit.SECONDS)){workers.shutdownNow();workers.awaitTermination(5,TimeUnit.SECONDS);}}
        catch(InterruptedException e){workers.shutdownNow();Thread.currentThread().interrupt();}
        try{lock.release();lockChannel.close();}catch(IOException ignored){}
    }
}
