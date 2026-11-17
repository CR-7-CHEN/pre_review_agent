package dev.prreview.review;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

class RepoCheckoutTest {
    @TempDir Path dir;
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
}
