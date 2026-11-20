package dev.prreview.review;

import com.sun.net.httpserver.HttpServer;
import dev.prreview.platform.Platform;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class RepoCheckoutTest {
    @TempDir Path dir;
    @Test void targetRuleReadsApplySensitivePathAndObjectPolicyBeforeDiff() throws Exception {
        Path repoDir=Files.createDirectory(dir.resolve("policy-fixture"));
        try(Git repo=Git.init().setDirectory(repoDir.toFile()).call()){
            Path rules=Files.createDirectories(repoDir.resolve(".pr-review/rules"));
            Files.writeString(repoDir.resolve(".env"),"fixture for a protected object");
            Files.copy(repoDir.resolve(".env"),rules.resolve("duplicate.md"));
            Files.writeString(rules.resolve("id_rsa_example.md"),"fixture for a protected name");
            Files.writeString(rules.resolve("team.md"),"ordinary team policy");
            repo.add().addFilepattern(".").call();
            String target=repo.commit().setMessage("rules").setAuthor("Dev","dev@example.invalid").call().name();
            try(var source=new RepoCheckout(dir.resolve("checkout"),Git.open(repoDir.toFile()))){
                assertThat(source.targetRules(target)).containsOnlyKeys("team.md");
            }
        }
    }
    @Test void bareObjectExportDoesNotExecuteHooksOrReadSensitiveFiles()throws Exception {
        Path work=Files.createDirectory(dir.resolve("review"));
        String base,head;
        try(Git repo=Git.init().setDirectory(work.toFile()).call()){
            Files.writeString(work.resolve("existing.java"),"old\n");
            repo.add().addFilepattern(".").call();
            base=repo.commit().setMessage("base").setAuthor("Test","test@example.invalid").call().name();
            Files.writeString(work.resolve("new.java"),"new-code\n");
            Files.writeString(work.resolve(".env"),"DO_NOT_READ_CONTENT=fixture\n");
            Files.writeString(work.resolve("binary.png"),"binary-placeholder");
            repo.add().addFilepattern(".").call();
            head=repo.commit().setMessage("head").setAuthor("Test","test@example.invalid").call().name();
        }
        try(RepoCheckout source=new RepoCheckout(work,Git.open(work.toFile()))){
            var diff=source.diff(base,head,1000);
            assertThat(diff).filteredOn(f->f.path().equals("new.java")).singleElement().satisfies(f->assertThat(f.patch()).contains("+new-code"));
            assertThat(diff).filteredOn(f->f.path().equals(".env")).singleElement().satisfies(f->assertThat(f.patch()).isEmpty());
            source.export(head);
            assertThat(Files.exists(source.root().resolve(".env"))).isFalse();
            assertThat(Files.exists(source.root().resolve("binary.png"))).isFalse();
            assertThat(Files.readString(source.root().resolve("new.java"))).isEqualTo("new-code\n");
            assertThat(source.ancestor(base,head)).isTrue();
            assertThat(source.ancestor("f".repeat(40),head)).isFalse();
            assertThat(source.mergeBase(base,head)).isEqualTo(base);
        }
        assertThat(work).doesNotExist();
    }
    @Test void sensitiveBlobCannotBeExposedByRenameAndTextIsNotMisclassifiedAsBinary()throws Exception {
        Path work=Files.createDirectory(dir.resolve("rename"));
        String base,head;
        try(Git repo=Git.init().setDirectory(work.toFile()).call()){
            Files.writeString(work.resolve(".env"),"UNIT_FIXTURE=private-placeholder\n");
            repo.add().addFilepattern(".").call();
            base=repo.commit().setMessage("base").setAuthor("Test","test@example.invalid").call().name();
            Files.move(work.resolve(".env"),work.resolve("public.txt"));
            Files.writeString(work.resolve("counter.java"),"++counter;\nBinary files differ\n");
            repo.add().addFilepattern(".").call();repo.rm().addFilepattern(".env").call();
            head=repo.commit().setMessage("rename").setAuthor("Test","test@example.invalid").call().name();
        }
        try(RepoCheckout source=new RepoCheckout(work,Git.open(work.toFile()))){
            var diff=source.diff(base,head,1000);
            assertThat(diff).filteredOn(f->f.path().equals("public.txt")).singleElement().satisfies(f->assertThat(f.patch()).isEmpty());
            assertThat(diff).filteredOn(f->f.path().equals("counter.java")).singleElement().satisfies(f->{
                assertThat(f.patch()).contains("Binary files differ");assertThat(f.additions()).isEqualTo(2);
            });
            source.export(head);
            assertThat(Files.exists(source.root().resolve("public.txt"))).isFalse();
        }
    }
    @Test void gitlabCheckoutFetchesTargetBranchRefInsteadOfRawShaRefspecs()throws Exception {
        Path originWork=Files.createDirectory(dir.resolve("gitlab-origin"));
        String mergeBase,targetHead,mrHead;
        try(Git origin=Git.init().setInitialBranch("release/v2").setDirectory(originWork.toFile()).call()){
            Files.writeString(originWork.resolve("App.java"),"class App {}\n");
            origin.add().addFilepattern(".").call();
            mergeBase=origin.commit().setMessage("common").setAuthor("Dev","dev@example.invalid").call().name();

            origin.checkout().setCreateBranch(true).setName("feat/mr").call();
            Files.writeString(originWork.resolve("App.java"),"class App {\n  void run() {}\n}\n");
            origin.add().addFilepattern(".").call();
            mrHead=origin.commit().setMessage("mr-change").setAuthor("Dev","dev@example.invalid").call().name();

            origin.checkout().setName("release/v2").call();
            Path rulesDir=Files.createDirectories(originWork.resolve(".pr-review/rules"));
            Files.writeString(rulesDir.resolve("team.md"),"# 规则\n\n默认严重度：P1\n\n判为问题：x\n\n不判为问题：y\n");
            origin.add().addFilepattern(".").call();
            targetHead=origin.commit().setMessage("target-rules").setAuthor("Dev","dev@example.invalid").call().name();

            var refUpdate=origin.getRepository().updateRef("refs/merge-requests/5/head");
            refUpdate.setNewObjectId(ObjectId.fromString(mrHead));
            refUpdate.forceUpdate();
        }
        Pull mr=new Pull(Platform.GITLAB,"org/team/app",5,mrHead);
        var specs=RepoCheckout.fetchRefSpecs(mr,targetHead,"release/v2");
        assertThat(specs).extracting(Object::toString)
            .containsExactly("+refs/merge-requests/5/head:refs/review/head","+refs/heads/release/v2:refs/review/base");

        Path dataDir=Files.createDirectory(dir.resolve("data"));
        Policy policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dataDir.toString()));
        try(RepoCheckout checkout=RepoCheckout.openRemote(policy,mr,targetHead,"release/v2","",originWork.toUri().toString())){
            assertThat(checkout.targetRules(targetHead)).containsKey("team.md");
            var diff=checkout.diff(mergeBase,mrHead,4000);
            assertThat(diff).extracting(f->f.path()).containsExactly("App.java");
        }
    }

    @Test void scopedCredentialsBindStrictlyToConfiguredHttpsOrigin() throws Exception {
        URI configured=URI.create("https://gitlab.corp.invalid:8443/org/app.git");
        var provider=RepoCheckout.scopedCredentials(configured,"oauth2","glpat-fixture-secret",true);

        var okUser=new CredentialItem.Username();
        var okPass=new CredentialItem.Password();
        assertThat(provider.get(new URIish("https://gitlab.corp.invalid:8443/org/app.git"),okUser,okPass)).isTrue();
        assertThat(okUser.getValue()).isEqualTo("oauth2");
        assertThat(new String(okPass.getValue())).isEqualTo("glpat-fixture-secret");

        for(String bad:new String[]{
            "http://gitlab.corp.invalid:8443/org/app.git",
            "https://other-host.invalid:8443/org/app.git",
            "https://gitlab.corp.invalid:9443/org/app.git",
            "https://gitlab.corp.invalid/org/app.git"
        }) {
            var u=new CredentialItem.Username();
            var p=new CredentialItem.Password();
            assertThat(provider.get(new URIish(bad),u,p)).as(bad).isFalse();
            assertThat(u.getValue()).isNull();
            assertThat(p.getValue()).isNull();
        }

        Path dataDir=Files.createDirectory(dir.resolve("https-only"));
        Policy policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dataDir.toString()));
        Pull httpMr=new Pull(Platform.GITLAB,"org/app",1,"a".repeat(40),"http://gitlab.corp.invalid");
        assertThatThrownBy(()->new RepoCheckout(policy,httpMr,"b".repeat(40),"main","glpat-fixture","http://gitlab.corp.invalid"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("HTTPS");
    }

    @Test void checkoutDisablesRedirectSoTokenIsNeverSentToAnotherHost() throws Exception {
        AtomicInteger otherHostHits=new AtomicInteger();
        HttpServer otherHost=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        otherHost.createContext("/",ex->{
            otherHostHits.incrementAndGet();
            ex.getResponseHeaders().add("WWW-Authenticate","Basic realm=\"evil\"");
            ex.sendResponseHeaders(401,-1);
            ex.close();
        });
        HttpServer origin=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        otherHost.start();
        try {
            int otherPort=otherHost.getAddress().getPort();
            origin.createContext("/",ex->{
                ex.getResponseHeaders().add("Location","http://127.0.0.1:"+otherPort+"/org/app.git/info/refs?service=git-upload-pack");
                ex.sendResponseHeaders(302,-1);
                ex.close();
            });
            origin.start();
            try {
                Path dataDir=Files.createDirectory(dir.resolve("redirect-data"));
                Policy policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dataDir.toString()));
                String originUrl="http://127.0.0.1:"+origin.getAddress().getPort();
                Pull mr=new Pull(Platform.GITLAB,"org/app",7,"a".repeat(40),originUrl);
                assertThatThrownBy(()->RepoCheckout.openRemote(policy,mr,"b".repeat(40),"main","glpat-must-not-leak",originUrl+"/org/app.git"))
                    .isInstanceOf(Exception.class);
                assertThat(otherHostHits.get()).isZero();
            } finally { origin.stop(0); }
        } finally { otherHost.stop(0); }
    }
}
