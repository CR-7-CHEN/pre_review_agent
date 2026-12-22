package dev.prreview.review;

import java.util.*;

public class QueueState {
    public Map<String,Long> deliveries = new HashMap<>();
    public Map<String,Slot> slots = new LinkedHashMap<>();

    public static class Slot {
        public Pull pending, running;
        public Long closedAt;
        public boolean cancelled;
        public List<Long> starts = new ArrayList<>();
    }
    public void accept(String delivery, Pull pull, boolean closed, long now) {
        accept(delivery,pull,closed,false,now);
    }
    public void accept(String delivery, Pull pull, boolean closed, boolean retargeted, long now) {
        if (deliveries.putIfAbsent(delivery,now) != null) return;
        Slot slot = slots.computeIfAbsent(pull.key(), k -> new Slot());
        if (closed) {
            slot.pending = null; slot.cancelled = true; slot.closedAt = now;
        } else {
            slot.closedAt = null;
            if (retargeted && slot.running != null) slot.cancelled=true;
            if (!pull.equals(slot.running) || slot.cancelled) slot.pending = pull;
        }
    }
    public void cancelAll() {
        for (Slot slot : slots.values()) { slot.pending=null; if (slot.running!=null) slot.cancelled=true; }
    }
    public Pull claim(long now,int max,long window) {
        for (Slot slot : slots.values()) {
            if (slot.pending == null || slot.running != null) continue;
            slot.starts.removeIf(ts -> ts <= now-window);
            if (slot.starts.size() >= max) continue;
            slot.starts.add(now); slot.running=slot.pending; slot.pending=null; slot.cancelled=false;
            return slot.running;
        }
        return null;
    }
    public void unclaim(Pull pull,long startedAt) {
        Slot slot=slots.get(pull.key());
        if(slot==null || !pull.equals(slot.running)) return;
        slot.running=null; if(slot.pending==null) slot.pending=pull; slot.starts.remove(Long.valueOf(startedAt));
    }
    public void recover() {
        for (Slot slot : slots.values()) if (slot.running != null) {
            if (slot.pending == null && !slot.cancelled) slot.pending=slot.running;
            slot.running=null;
        }
    }
    public boolean active(Pull pull) {
        Slot slot=slots.get(pull.key());
        return slot != null && pull.equals(slot.running) && !slot.cancelled;
    }
    public void finish(Pull pull) { Slot slot=slots.get(pull.key()); if(slot!=null && pull.equals(slot.running))slot.running=null; }
}
