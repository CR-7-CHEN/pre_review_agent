package dev.prreview.admin;

import java.io.IOException;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Flow.Subscription;

public final class BoundedHttp {
    private BoundedHttp() {}
    public static final class TooLarge extends IOException {
        TooLarge() { super("HTTP response exceeds limit"); }
    }
    public static HttpResponse<byte[]> send(HttpClient client,HttpRequest request) throws IOException,InterruptedException {
        return send(client,request,65536);
    }
    public static HttpResponse<byte[]> send(HttpClient client,HttpRequest request,int maxBytes) throws IOException,InterruptedException {
        if(maxBytes<=0) throw new IllegalArgumentException("invalid HTTP response size limit");
        var future=client.sendAsync(request,ignored->new LimitedBody(maxBytes));
        try {
            return future.get(request.timeout().orElse(Duration.ofSeconds(30)).toMillis(),TimeUnit.MILLISECONDS);
        } catch(TimeoutException e) {
            future.cancel(true); throw new HttpTimeoutException("HTTP response deadline exceeded");
        } catch(InterruptedException e) {
            future.cancel(true); throw e;
        } catch(ExecutionException e) {
            Throwable cause=e.getCause();
            while(cause.getCause()!=null && !(cause instanceof TooLarge) && !(cause instanceof HttpTimeoutException)) cause=cause.getCause();
            if(cause instanceof IOException io) throw io;
            throw new IOException("HTTP request failed");
        }
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate=HttpResponse.BodySubscribers.ofByteArray();
        private Subscription subscription;
        private final int maxBytes;
        LimitedBody(int maxBytes) { this.maxBytes=maxBytes; }
        private int size;
        private boolean stopped;
        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(Subscription subscription) { this.subscription=subscription; delegate.onSubscribe(subscription); }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if(stopped) return;
            long next=size;
            for(var buffer:buffers) next+=buffer.remaining();
            if(next>maxBytes) {
                stopped=true; subscription.cancel(); delegate.onError(new TooLarge()); return;
            }
            size=(int)next; delegate.onNext(buffers);
        }
        @Override public void onError(Throwable failure) { if(!stopped) { stopped=true; delegate.onError(failure); } }
        @Override public void onComplete() { if(!stopped) { stopped=true; delegate.onComplete(); } }
    }
}
