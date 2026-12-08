import java.io.IOException;
import java.lang.reflect.*;

/** Host ABI/loader witness for the real Kotlin source. Does not fake SDK_INT,
 * ParcelFileDescriptor or Android lifecycle. Each mode needs a fresh JVM. */
public final class DescriptorFlagsHost {
    public static void main(String[] args) throws Exception {
        Class<?> decoder = Class.forName("app.smallthingz.alldoc.core.NativeDocumentLibrary");
        Object decoderInstance = decoder.getField("INSTANCE").get(null);
        Method available = decoder.getMethod("getAVAILABLE");
        if ((boolean) available.invoke(decoderInstance)) throw new AssertionError("unexpected decoder library");
        Class<?> legacy = Class.forName("app.smallthingz.alldoc.core.DescriptorFlags$Legacy");
        Field instance = legacy.getDeclaredField("INSTANCE"); instance.setAccessible(true);
        Method fcntl = legacy.getDeclaredMethod("fcntl", int.class, int.class, int.class);
        fcntl.setAccessible(true);
        Object receiver = instance.get(null);
        try {
            int flags = (int) fcntl.invoke(receiver, 1, 3, 0); // Linux F_GETFL, borrowed stdout; no mutation
            if (!args[0].equals("present") || flags < 0) throw new AssertionError("unexpected native result");
            if ((int) fcntl.invoke(receiver, -1, 3, 0) != -9) throw new AssertionError("lost EBADF");
            if ((int) fcntl.invoke(receiver, 1, 0, 0) != -22) throw new AssertionError("allowed F_DUPFD");
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (args[0].equals("present") || !(cause instanceof IOException)) throw error;
            if (args[0].equals("missing-symbol") && !(cause.getCause() instanceof UnsatisfiedLinkError)) throw error;
        }
        if ((boolean) available.invoke(decoderInstance)) throw new AssertionError("flags falsely enabled decoder");
        System.out.println("PASS DescriptorFlags host loader: " + args[0] + "; decoder remains unavailable");
    }
}
