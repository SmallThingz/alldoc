package app.smallthingz.alldoc.ui;

import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** Private lifetime-bound JNI endpoint, never a Back action or editor approval. */
public final class DocumentBackCallbacks implements BooleanSupplier, LongPredicate {
    private long state;
    public DocumentBackCallbacks() {}
    private native boolean current();
    private native boolean publish(long ticket);
    @Override public boolean getAsBoolean() { return current(); }
    @Override public boolean test(long ticket) { return publish(ticket); }
}
