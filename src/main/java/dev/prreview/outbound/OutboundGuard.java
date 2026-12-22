package dev.prreview.outbound;

import okhttp3.OkHttpClient;

import javax.net.SocketFactory;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.*;
import java.util.*;

/**
 * 限制由用户填写的地址能连到哪里。检查放在套接字真正连接的那一刻，看的是实际 IP，
 * 所以域名改指内网、直接写 IP、重定向都绕不过去。各类客户端共用这里的套接字工厂。
 */
public final class OutboundGuard {
    /** 首个空间由部署者管理，不受限制。 */
    public static final OutboundGuard UNRESTRICTED = new OutboundGuard(false, Set.of());

    public static final class BlockedAddress extends ConnectException {
        BlockedAddress() { super("target address is not allowed"); }
    }

    private final boolean restricted;
    private final Set<String> allowedHosts;
    private final SocketFactory sockets = new GuardedSockets();
    private final SSLSocketFactory tlsSockets = new GuardedTlsSockets((SSLSocketFactory) SSLSocketFactory.getDefault());
    private final OkHttpClient client;

    private OutboundGuard(boolean restricted, Set<String> allowedHosts) {
        this.restricted = restricted;
        this.allowedHosts = allowedHosts;
        this.client = restricted ? apply(new OkHttpClient.Builder()).build() : null;
    }

    /** @param allowedHosts 逗号分隔的主机名或 IP，名单内的主机可以是内网地址 */
    public static OutboundGuard restricted(String allowedHosts) {
        Set<String> hosts = new HashSet<>();
        for (String host : (allowedHosts == null ? "" : allowedHosts).split(",")) {
            if (!host.isBlank()) hosts.add(normalize(host));
        }
        return new OutboundGuard(true, Set.copyOf(hosts));
    }

    public boolean restricted() { return restricted; }

    /** 保存和测试时提前给出提示用；域名暂时解析不了时放行，连接时还会再查。 */
    public boolean permits(String host) {
        if (!restricted || host == null || allowedHosts.contains(normalize(host))) return true;
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) if (isInternal(address)) return false;
            return true;
        } catch (UnknownHostException e) {
            return true;
        }
    }

    public OkHttpClient client() { return client; }

    public OkHttpClient.Builder apply(OkHttpClient.Builder builder) {
        return restricted ? builder.socketFactory(sockets).proxy(Proxy.NO_PROXY) : builder;
    }

    public SocketFactory sockets() { return sockets; }

    public SSLSocketFactory tlsSockets() { return tlsSockets; }

    /** 供只接受 URL 的客户端（JGit）使用：由该地址打开的连接都经过检查。 */
    public URL guarded(URL url) throws IOException {
        if (!restricted) return url;
        if (!"https".equalsIgnoreCase(url.getProtocol())) throw new BlockedAddress();
        return new URL(null, url.toExternalForm(), new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL target) throws IOException {
                var connection = (HttpsURLConnection) new URL(target.toExternalForm()).openConnection(Proxy.NO_PROXY);
                connection.setSSLSocketFactory(tlsSockets);
                return connection;
            }
            @Override protected URLConnection openConnection(URL target, Proxy proxy) throws IOException {
                return openConnection(target);
            }
        });
    }

    private void check(SocketAddress target) throws IOException {
        if (!(target instanceof InetSocketAddress address)) throw new BlockedAddress();
        if (address.isUnresolved()) throw new UnknownHostException(address.getHostString());
        if (allowedHosts.contains(normalize(address.getHostString()))) return;
        if (isInternal(address.getAddress())) throw new BlockedAddress();
    }

    private static String normalize(String host) {
        String name = host.trim().toLowerCase(Locale.ROOT);
        if (name.startsWith("[") && name.endsWith("]")) name = name.substring(1, name.length() - 1);
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    static boolean isInternal(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
            || address.isSiteLocalAddress() || address.isMulticastAddress()) return true;
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xff, second = b[1] & 0xff;
            // 0/8 与 240/4 是保留地址，100.64/10 是运营商级 NAT（部分云的元数据地址在其中），192.0.0/24 供协议使用
            if (first == 0 || first >= 240 || first == 100 && second >= 64 && second < 128
                || first == 192 && second == 0 && b[2] == 0) return true;
        } else {
            if ((b[0] & 0xfe) == 0xfc) return true;
            byte[] embedded = embeddedIpv4(b);
            if (embedded != null) {
                try { if (isInternal(InetAddress.getByAddress(embedded))) return true; }
                catch (UnknownHostException e) { return true; }
            }
        }
        try { return NetworkInterface.getByInetAddress(address) != null; }
        catch (SocketException e) { return true; }
    }

    /** IPv4 兼容、NAT64、6to4 地址里都带着一个 IPv4 地址，按它再判断一次。 */
    private static byte[] embeddedIpv4(byte[] b) {
        boolean zeros = true;
        for (int i = 0; i < 12; i++) zeros &= b[i] == 0;
        if (zeros) return Arrays.copyOfRange(b, 12, 16);
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) return Arrays.copyOfRange(b, 12, 16);
        if (b[0] == 0x20 && b[1] == 0x02) return Arrays.copyOfRange(b, 2, 6);
        return null;
    }

    private final class GuardedSocket extends Socket {
        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
            check(endpoint);
            super.connect(endpoint, timeout);
        }
    }

    private class GuardedSockets extends SocketFactory {
        @Override public Socket createSocket() { return new GuardedSocket(); }
        @Override public Socket createSocket(String host, int port) throws IOException { return open(new InetSocketAddress(host, port), null); }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException { return open(new InetSocketAddress(host, port), null); }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return open(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
        }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return open(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
        }
    }

    private Socket open(InetSocketAddress target, InetSocketAddress local) throws IOException {
        Socket socket = new GuardedSocket();
        try {
            if (local != null) socket.bind(local);
            socket.connect(target);
            return socket;
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** 先用受检的普通套接字连接，再在上面做 TLS。 */
    private final class GuardedTlsSockets extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        GuardedTlsSockets(SSLSocketFactory delegate) { this.delegate = delegate; }
        @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }
        @Override public Socket createSocket() { return new GuardedSocket(); }
        @Override public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            return delegate.createSocket(socket, host, port, autoClose);
        }
        @Override public Socket createSocket(String host, int port) throws IOException { return layer(open(new InetSocketAddress(host, port), null), host, port); }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException {
            return layer(open(new InetSocketAddress(host, port), null), host.getHostAddress(), port);
        }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return layer(open(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort)), host, port);
        }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return layer(open(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort)), host.getHostAddress(), port);
        }
        private Socket layer(Socket socket, String host, int port) throws IOException {
            try { return delegate.createSocket(socket, host, port, true); }
            catch (IOException | RuntimeException e) { socket.close(); throw e; }
        }
    }
}
