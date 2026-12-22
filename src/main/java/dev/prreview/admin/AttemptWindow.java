package dev.prreview.admin;

import java.time.*;
import java.util.*;

/**
 * 按键统计一段时间内的次数。先占名额再做事，做成后可以退还，这样并发提交也不会超过上限。
 */
public final class AttemptWindow {
    private static final int SWEEP_SIZE=1000;
    private static final class Entry {
        final ArrayDeque<Instant> attempts=new ArrayDeque<>();
        Instant lockedUntil=Instant.MIN;
    }
    private final int limit;
    private final Duration window,lock;
    private final Clock clock;
    private final Map<String,Entry> entries=new HashMap<>();
    private int sweepAt=SWEEP_SIZE;

    public AttemptWindow(int limit,Duration window,Clock clock) { this(limit,window,Duration.ZERO,clock); }
    /** @param lock 用满次数后继续拒绝的时长 */
    public AttemptWindow(int limit,Duration window,Duration lock,Clock clock) {
        this.limit=limit;this.window=window;this.lock=lock;this.clock=clock;
    }
    public synchronized boolean tryAcquire(String key) {
        Instant now=clock.instant();
        if(entries.size()>=sweepAt) {
            entries.values().removeIf(entry->idle(entry,now));
            sweepAt=Math.max(SWEEP_SIZE,entries.size()*2);
        }
        Entry entry=entries.computeIfAbsent(key,ignored->new Entry());
        if(idle(entry,now)) entry.lockedUntil=Instant.MIN;
        if(now.isBefore(entry.lockedUntil) || entry.attempts.size()>=limit) return false;
        entry.attempts.addLast(now);
        return true;
    }
    /** 确认这次是失败；用满次数时开始锁定。 */
    public synchronized void failed(String key) {
        Entry entry=entries.get(key);
        if(entry!=null && entry.attempts.size()>=limit) { entry.lockedUntil=clock.instant().plus(lock); entry.attempts.clear(); }
    }
    public synchronized void release(String key) {
        Entry entry=entries.get(key);
        if(entry!=null) entry.attempts.pollLast();
    }
    public synchronized void reset(String key) { entries.remove(key); }
    public synchronized void clear() { entries.clear(); }
    private boolean idle(Entry entry,Instant now) {
        while(!entry.attempts.isEmpty() && !entry.attempts.peekFirst().isAfter(now.minus(window))) entry.attempts.removeFirst();
        return entry.attempts.isEmpty() && !now.isBefore(entry.lockedUntil);
    }
}
