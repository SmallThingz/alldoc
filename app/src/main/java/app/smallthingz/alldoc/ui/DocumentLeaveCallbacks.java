package app.smallthingz.alldoc.ui;

/** One native-owned proof/reply pair; neither attachment nor a callback is approval. */
public final class DocumentLeaveCallbacks implements java.util.function.BooleanSupplier,
        java.util.function.Consumer<Boolean> {
    private long state;
    public DocumentLeaveCallbacks() {}
    private native boolean current();
    private native void complete(boolean accepted);
    @Override public boolean getAsBoolean() { return current(); }
    @Override public void accept(Boolean accepted) { complete(Boolean.TRUE.equals(accepted)); }
}
