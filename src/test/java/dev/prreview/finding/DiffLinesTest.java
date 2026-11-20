package dev.prreview.finding;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DiffLinesTest {
    @Test void mapsUnchangedLinesToTheirOldLineAndAddedLinesToNull() {
        String patch = "@@ -1,4 +1,5 @@\n class A {\n-  int x;\n+  long x;\n+  int y;\n   void f() {}\n }\n"
            + "\\ No newline at end of file\n"
            + "@@ -20,2 +21,3 @@\n a\n+b\n c\n";
        assertEquals(1, DiffLines.oldLine(patch, 1));
        assertNull(DiffLines.oldLine(patch, 2));
        assertNull(DiffLines.oldLine(patch, 3));
        assertEquals(3, DiffLines.oldLine(patch, 4));
        assertEquals(4, DiffLines.oldLine(patch, 5));
        assertEquals(20, DiffLines.oldLine(patch, 21));
        assertNull(DiffLines.oldLine(patch, 22));
        assertEquals(21, DiffLines.oldLine(patch, 23));
        assertNull(DiffLines.oldLine(patch, 99));
        assertNull(DiffLines.oldLine(null, 1));
    }

    @Test void linesBeyondTheDeclaredHunkLengthAreNotMapped() {
        String patch = "@@ -1,2 +1,2 @@\n a\n-b\n+c\nnot-a-hunk-line\n d\n";
        assertEquals(DiffLines.right(patch).keySet(), java.util.Set.of(1, 2));
        assertEquals(1, DiffLines.oldLine(patch, 1));
        assertNull(DiffLines.oldLine(patch, 2));
        assertNull(DiffLines.oldLine(patch, 3));
    }
}
