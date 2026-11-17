package dev.prreview.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.SettingsService;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class SmtpTransportTest {
    @TempDir static Path directory;
    static SSLContext trusted;
    @BeforeAll static void certificate() throws Exception {
        String executable=System.getProperty("os.name").toLowerCase().contains("win")?"keytool.exe":"keytool";
        Path keytool=Path.of(System.getProperty("java.home"),"bin",executable);
        if(!Files.isRegularFile(keytool))keytool=Path.of(System.getProperty("java.home")).getParent().resolve("bin").resolve(executable);
        Path store=directory.resolve("smtp-test.p12");String pass=UUID.randomUUID().toString();
        Process process=new ProcessBuilder(keytool.toString(),"-genkeypair","-alias","local-smtp","-keyalg","RSA",
            "-keysize","2048","-validity","1","-dname","CN=localhost","-ext","SAN=dns:localhost",
            "-storetype","PKCS12","-keystore",store.toString(),"-storepass",pass,"-keypass",pass,"-noprompt")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(30,TimeUnit.SECONDS));assertEquals(0,process.exitValue());
        KeyStore keys=KeyStore.getInstance("PKCS12");try(var input=Files.newInputStream(store)){keys.load(input,pass.toCharArray());}
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(keys,pass.toCharArray());
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(keys);
        trusted=SSLContext.getInstance("TLS");trusted.init(km.getKeyManagers(),tm.getTrustManagers(),null);
    }
    NotificationService service(boolean trust) {
        return new NotificationService(new ObjectMapper(),mock(SettingsService.class),config->{
            JavaMailSenderImpl mail=NotificationService.mailSender(config);
            mail.getJavaMailProperties().put("mail.smtp.localhost","localhost");
            if(trust)mail.getJavaMailProperties().put("mail.smtp.ssl.socketFactory",trusted.getSocketFactory());
            mail.getJavaMailProperties().put("mail.smtp.socketFactory.fallback","false");
            return mail;
        });
    }
    @Test void sendsRealAuthenticatedMailOverImplicitTls() throws Exception { delivers(SmtpSettings.Security.TLS); }
    @Test void sendsRealAuthenticatedMailAfterStarttls() throws Exception { delivers(SmtpSettings.Security.STARTTLS); }
    void delivers(SmtpSettings.Security mode) throws Exception {
        try(var server=new SmtpServer(mode,true)) {
            String password=UUID.randomUUID().toString();
            var config=new SmtpSettings("localhost",server.port(),"sender@example.com","reviewer",password,mode);
            try { service(true).send(new NotificationSettings(NotificationSettings.Method.EMAIL,"","","receiver@example.com",config),"评审完成","完整修改建议\n第二条建议"); }
            catch(NotificationException e) {throw new AssertionError(server.stage+": "+server.failure,e);}
            server.await();
            assertTrue(List.of("\0reviewer\0"+password,"reviewer\0reviewer\0"+password).contains(server.authentication));
            assertEquals("MAIL FROM:<sender@example.com>",server.from);
            assertEquals("RCPT TO:<receiver@example.com>",server.to);
            var message=new MimeMessage(Session.getInstance(new Properties()),new ByteArrayInputStream(server.message.getBytes(StandardCharsets.ISO_8859_1)));
            assertEquals("评审完成 (1/1)",message.getSubject());
            assertTrue(message.getContent().toString().contains("完整修改建议"));
            assertTrue(message.getContent().toString().contains("第二条建议"));
            assertTrue(server.encrypted);
        }
    }
    @Test void refusesPlaintextWhenServerDoesNotOfferStarttls() throws Exception {
        try(var server=new SmtpServer(SmtpSettings.Security.STARTTLS,false)) {
            var config=new SmtpSettings("localhost",server.port(),"sender@example.com","reviewer",UUID.randomUUID().toString(),SmtpSettings.Security.STARTTLS);
            assertThrows(NotificationException.class,()->service(true).send(new NotificationSettings(NotificationSettings.Method.EMAIL,"","","receiver@example.com",config),"subject","body"));
            server.await();assertNull(server.authentication);assertNull(server.message);
        }
    }
    @Test void refusesUntrustedCertificateAndNeverSendsCredentials() throws Exception {
        try(var server=new SmtpServer(SmtpSettings.Security.TLS,true)) {
            var config=new SmtpSettings("localhost",server.port(),"sender@example.com","reviewer",UUID.randomUUID().toString(),SmtpSettings.Security.TLS);
            assertThrows(NotificationException.class,()->service(false).send(new NotificationSettings(NotificationSettings.Method.EMAIL,"","","receiver@example.com",config),"subject","body"));
            server.await();assertNull(server.authentication);assertNull(server.message);
        }
    }
    @Test void refusesTrustedCertificateForWrongHostname() throws Exception {
        try(var server=new SmtpServer(SmtpSettings.Security.TLS,true)) {
            var config=new SmtpSettings("127.0.0.1",server.port(),"sender@example.com","reviewer",UUID.randomUUID().toString(),SmtpSettings.Security.TLS);
            assertThrows(NotificationException.class,()->service(true).send(new NotificationSettings(NotificationSettings.Method.EMAIL,"","","receiver@example.com",config),"subject","body"));
            server.await();assertNull(server.authentication);assertNull(server.message);
        }
    }

    static final class SmtpServer implements AutoCloseable {
        final ServerSocket listener;
        final ExecutorService executor=Executors.newSingleThreadExecutor();
        final Future<?> task;
        final SmtpSettings.Security mode;
        final boolean offerStarttls;
        volatile Socket active;
        volatile boolean encrypted;
        volatile String authentication,from,to,message;
        volatile Throwable failure;
        volatile String stage="waiting for connection";
        SmtpServer(SmtpSettings.Security mode,boolean offerStarttls) throws IOException {
            this.mode=mode;this.offerStarttls=offerStarttls;
            listener=mode==SmtpSettings.Security.TLS?trusted.getServerSocketFactory().createServerSocket():new ServerSocket();
            listener.bind(new InetSocketAddress("127.0.0.1",0));listener.setSoTimeout(5000);
            task=executor.submit(()->{
                try{serve();}catch(SSLException|EOFException|SocketException expected){failure=expected;}
                catch(Exception e){failure=e;throw new RuntimeException(e);}
                finally{try{if(active!=null)active.close();listener.close();}catch(IOException ignored){}}
            });
        }
        int port(){return listener.getLocalPort();}
        void await() throws Exception {task.get(8,TimeUnit.SECONDS);}
        void serve() throws Exception {
            active=listener.accept();active.setSoTimeout(5000);
            stage="handshake";
            if(mode==SmtpSettings.Security.TLS){((SSLSocket)active).startHandshake();encrypted=true;}
            stage="greeting";
            BufferedReader in=reader();BufferedWriter out=writer();send(out,"220 localhost test SMTP");
            String command;
            while((command=in.readLine())!=null){
                stage=command.split(" ",2)[0];
                if(command.startsWith("EHLO")) {
                    send(out,"250-localhost");
                    if(!encrypted&&offerStarttls)send(out,"250-STARTTLS");
                    send(out,"250 AUTH PLAIN");
                } else if(command.equals("STARTTLS")){
                    send(out,"220 begin TLS");
                    active=trusted.getSocketFactory().createSocket(active,"localhost",port(),true);
                    ((SSLSocket)active).setUseClientMode(false);((SSLSocket)active).startHandshake();encrypted=true;
                    in=reader();out=writer();
                } else if(command.startsWith("AUTH PLAIN")){
                    String data=command.substring("AUTH PLAIN".length()).trim();
                    if(data.isEmpty()){send(out,"334 ");data=in.readLine();}
                    authentication=new String(Base64.getDecoder().decode(data),StandardCharsets.UTF_8);send(out,"235 accepted");
                } else if(command.startsWith("MAIL FROM:")){from=command;send(out,"250 sender accepted");}
                else if(command.startsWith("RCPT TO:")){to=command;send(out,"250 recipient accepted");}
                else if(command.equals("DATA")){
                    send(out,"354 end with dot");StringBuilder data=new StringBuilder();String line;
                    while((line=in.readLine())!=null&&!line.equals("."))data.append(line.startsWith("..")?line.substring(1):line).append("\r\n");
                    message=data.toString();send(out,"250 queued");
                } else if(command.equals("QUIT")){send(out,"221 closing");return;}
                else if(command.equals("RSET")||command.equals("NOOP"))send(out,"250 ok");
                else send(out,"502 unsupported");
            }
        }
        BufferedReader reader() throws IOException {return new BufferedReader(new InputStreamReader(active.getInputStream(),StandardCharsets.ISO_8859_1));}
        BufferedWriter writer() throws IOException {return new BufferedWriter(new OutputStreamWriter(active.getOutputStream(),StandardCharsets.ISO_8859_1));}
        static void send(BufferedWriter writer,String line) throws IOException {writer.write(line);writer.write("\r\n");writer.flush();}
        @Override public void close() throws IOException {if(active!=null)active.close();listener.close();executor.shutdownNow();}
    }
}
