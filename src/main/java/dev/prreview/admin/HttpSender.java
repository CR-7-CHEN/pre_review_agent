package dev.prreview.admin;

import dev.prreview.outbound.OutboundGuard;
import java.io.IOException;
import java.net.http.*;

/** 发送一次请求，响应正文超过上限时抛出 {@link BoundedHttp.TooLarge}。 */
@FunctionalInterface
public interface HttpSender {
    HttpResponse<byte[]> send(HttpRequest request,int maxBytes) throws IOException,InterruptedException;

    static HttpSender of(HttpClient client) { return (request,maxBytes)->BoundedHttp.send(client,request,maxBytes); }
    /** JDK 客户端不能替换套接字，受限的空间改用 OkHttp 发送。 */
    static HttpSender of(OutboundGuard guard,HttpClient unrestricted) {
        return guard.restricted()?new GuardedHttp(guard.client()):of(unrestricted);
    }
}
