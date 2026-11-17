class DiscountTest {
    @Test void checksThreshold() {
        assertEquals(0, new Discount().percent(99));
        assertEquals(10, new Discount().percent(100));
    }
}
