package dev.prreview.admin;

import okhttp3.*;
import javax.net.ssl.SSLSession;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.net.http.HttpClient.Version;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 用 OkHttp 发送 JDK 的 HttpRequest，超时、超长和中断的表现与 {@link BoundedHttp} 一致。 */
final class GuardedHttp implements HttpSender {
    private final OkHttpClient client;
    GuardedHttp(OkHttpClient client) {
        this.client=client.newBuilder().followRedirects(false).followSslRedirects(false).build();
    }
    private record Received(HttpRequest request,int statusCode,HttpHeaders headers,byte[] body) implements HttpResponse<byte[]> {
        @Override public Optional<HttpResponse<byte[]>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public Version version() { return Version.HTTP_1_1; }
    }
    @Override public HttpResponse<byte[]> send(HttpRequest request,int maxBytes) throws IOException,InterruptedException {
        Duration timeout=request.timeout().orElse(Duration.ofSeconds(30));
        byte[] body=content(request);
        boolean bodyless=body.length==0 && Set.of("GET","HEAD","DELETE").contains(request.method());
        var builder=new Request.Builder().url(request.uri().toString()).method(request.method(),bodyless?null:RequestBody.create(body,(MediaType)null));
        request.headers().map().forEach((name,values)->values.forEach(value->builder.addHeader(name,value)));
        var call=client.newBuilder().connectTimeout(Duration.ofSeconds(10)).readTimeout(timeout).writeTimeout(timeout).build().newCall(builder.build());
        var future=new CompletableFuture<HttpResponse<byte[]>>();
        call.enqueue(new Callback() {
            @Override public void onFailure(Call failed,IOException e) { future.completeExceptionally(e); }
            @Override public void onResponse(Call done,Response response) {
                try(response) {
                    byte[] bytes=response.body().byteStream().readNBytes(maxBytes+1);
                    if(bytes.length>maxBytes) throw new BoundedHttp.TooLarge();
                    future.complete(new Received(request,response.code(),HttpHeaders.of(response.headers().toMultimap(),(a,b)->true),bytes));
                } catch(IOException|RuntimeException e) { future.completeExceptionally(e); }
            }
        });
        try { return future.get(timeout.toMillis(),TimeUnit.MILLISECONDS); }
        catch(TimeoutException e) { call.cancel(); throw new HttpTimeoutException("HTTP response deadline exceeded"); }
        catch(InterruptedException e) { call.cancel(); throw e; }
        catch(ExecutionException e) {
            if(e.getCause() instanceof SocketTimeoutException) throw new HttpTimeoutException("HTTP request timed out");
            if(e.getCause() instanceof IOException io) throw io;
            throw new IOException("HTTP request failed");
        }
    }
    private static byte[] content(HttpRequest request) throws IOException {
        var publisher=request.bodyPublisher().orElse(null);
        if(publisher==null || publisher.contentLength()==0) return new byte[0];
        var bytes=new ByteArrayOutputStream();
        var finished=new CompletableFuture<Void>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer buffer) { byte[] part=new byte[buffer.remaining()]; buffer.get(part); bytes.writeBytes(part); }
            @Override public void onError(Throwable failure) { finished.completeExceptionally(failure); }
            @Override public void onComplete() { finished.complete(null); }
        });
        try { finished.join(); } catch(CompletionException e) { throw new IOException("HTTP request body failed"); }
        return bytes.toByteArray();
    }
}
