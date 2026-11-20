package dev.prreview.agent;

import io.agentscope.core.model.ChatResponse;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** 所有评审共用的模型请求并发上限：子智能体并行后请求数会随并发评审数成倍放大，超出名额的请求排队等待。 */
public final class ModelGate {
    private final Semaphore permits;

    public ModelGate(int permits) {
        if (permits < 1) throw new IllegalArgumentException("模型并发上限无效");
        this.permits = permits == Integer.MAX_VALUE ? null : new Semaphore(permits, true);
    }

    public static ModelGate unlimited() { return new ModelGate(Integer.MAX_VALUE); }

    Flux<ChatResponse> call(Supplier<Flux<ChatResponse>> request) {
        if (permits == null) return Flux.defer(request);
        return Flux.using(this::acquire, permit -> Flux.defer(request), Permit::release)
            .subscribeOn(Schedulers.boundedElastic());
    }

    private Permit acquire() throws InterruptedException {
        permits.acquire();
        return new Permit(permits);
    }

    private static final class Permit {
        private final Semaphore owner;
        private final AtomicBoolean released = new AtomicBoolean();
        Permit(Semaphore owner) { this.owner = owner; }
        void release() { if (released.compareAndSet(false, true)) owner.release(); }
    }
}
