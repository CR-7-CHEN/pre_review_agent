class Balance {
    int balance(Store store) {
        try { return store.fetch(); }
        catch (StoreFailure e) { return 0; }
    }
}
