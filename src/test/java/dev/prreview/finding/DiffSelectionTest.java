package dev.prreview.finding;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class DiffSelectionTest {
    @Test void selectsSourceThenConfigThenOtherAndAccountsForEverySkippedFile() {
        var files=List.of(f("README.md",100),f("b.java",10),f("a.java",30),f("config.yml",20),f("ATest.java",300),f(".env",1));
        var result=DiffSelection.select(files,3,80);
        assertThat(result.files()).extracting(ChangedFile::path).containsExactly("a.java","b.java","config.yml");
        assertThat(result.skipped()).containsKeys("README.md","ATest.java",".env");
    }
    private ChangedFile f(String p,int n) { return new ChangedFile(p,"modified","@@ -0,0 +1 @@\n+x",n,0); }
}
