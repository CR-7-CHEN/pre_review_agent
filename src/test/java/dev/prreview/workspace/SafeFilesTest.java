package dev.prreview.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

class SafeFilesTest {
    @TempDir Path root;

    @Test void rejectsTraversalAbsolutePathsAndSensitiveFiles() throws Exception {
        Files.writeString(root.resolve(".env"),"do-not-read");
        var reader=new SafeFiles(root,80,2);
        for(String p:new String[]{"../secret", "a/../.env", "/etc/passwd", "C:\\secret", ".env", "nested/id_rsa.pub", "app.key"}) {
            assertThatThrownBy(() -> reader.readFile(p,1,10)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> reader.grep("secret","../*")).isInstanceOf(IllegalArgumentException.class);
        assertThat(reader.grep("do-not-read","**").text()).doesNotContain("do-not-read");
    }

    @Test void truncatesReadsAndGrepWithoutScanningBinaryOrGeneratedFiles() throws Exception {
        Files.writeString(root.resolve("a.txt"),"match first\nmatch second\nmatch third\n"+"x".repeat(100));
        Files.write(root.resolve("b.bin"),new byte[]{0,1,2,3});
        Files.createDirectories(root.resolve("node_modules"));
        Files.writeString(root.resolve("node_modules/a.js"),"match forbidden");
        var reader=new SafeFiles(root,40,2);
        assertThat(reader.readFile("a.txt",1,100).truncated()).isTrue();
        assertThat(reader.readFile("a.txt",1,100).text()).hasSizeLessThanOrEqualTo(40);
        assertThat(reader.grep("match","**").truncated()).isTrue();
        assertThat(reader.grep("match","**").text()).doesNotContain("forbidden");
        assertThatThrownBy(() -> reader.readFile("b.bin",1,10)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsSymlinkEscapeWhenSupported() throws Exception {
        Path outside=Files.createTempFile("pr-review-outside-",".txt");
        try {
            Files.writeString(outside,"outside");
            try { Files.createSymbolicLink(root.resolve("link"),outside); }
            catch (java.io.IOException | UnsupportedOperationException e) { org.junit.jupiter.api.Assumptions.abort("Host cannot create symlinks: "+e.getClass().getSimpleName()); }
            assertThatThrownBy(() -> new SafeFiles(root,80,2).readFile("link",1,10)).isInstanceOf(IllegalArgumentException.class);
        } finally { Files.deleteIfExists(outside); }
    }
}
