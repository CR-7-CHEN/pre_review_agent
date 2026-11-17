class NameTest {
    @Test void acceptsMissingName() { assertEquals("", new Name().display(null)); }
    @Test void trimsName() { assertEquals("A", new Name().display(" A ")); }
}
