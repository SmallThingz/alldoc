# JNI entry and framework-restored, non-UI state owner. Pair with the same source revision.
-keep class app.smallthingz.alldoc.ui.DocumentEditWindow { *; }
-keep class app.smallthingz.alldoc.ui.DocumentEditWindow$Companion { *; }
-keep class app.smallthingz.alldoc.ui.DocumentEditWindow$Mount { *; }
-keep class app.smallthingz.alldoc.ui.DocumentEditWindow$Mount$LeaveTicket { *; }
-keep class app.smallthingz.alldoc.ui.DocumentEditorStore { public <init>(); *; }
# The JNI accessor names this return type; AndroidViewModelFactory reflects its Application constructor.
-keepnames class app.smallthingz.alldoc.ui.MarkdownEditModel
-keepclassmembers class app.smallthingz.alldoc.ui.MarkdownEditModel { public <init>(android.app.Application); }
-keep class app.smallthingz.alldoc.ui.DocumentEditWindow$DraftWatch { *; }
# GetMethodID uses the literal routeIfCurrent and mountQueuedBack descriptors.
# Preserve the type names, not every method of the UI route or Kotlin interfaces.
-keepnames class app.smallthingz.alldoc.ui.NativeReaderEditRoute
-keepnames interface kotlin.jvm.functions.Function0
-keepnames interface kotlin.jvm.functions.Function3

# Original observation callback field/methods are owned by the JNI guard.
-keep class app.smallthingz.alldoc.ui.DocumentDraftCallbacks { *; }
# Exact settled-leave callback; native field owns only the original proof/reply.
-keep class app.smallthingz.alldoc.ui.DocumentLeaveCallbacks { *; }

-keep class app.smallthingz.alldoc.ui.DocumentBackCallbacks { *; }

# Prepared standalone editor returned and called by the original JNI guard.
-keep class app.smallthingz.alldoc.ui.DocumentEditWindow$PreparedDrafts { *; }

# API 28–29 symbol is shared with stock liballdoc; the app supplies flags only.
-keepclasseswithmembers,includedescriptorclasses class app.smallthingz.alldoc.core.DescriptorFlags {
    private static native int fcntlNative(int, int, int);
}

# Returned by the receiving window; JNI delivers only catalog results.
-keep class app.smallthingz.alldoc.ui.LibraryFilterBinding { public boolean store(int); public void close(); }
-keep class app.smallthingz.alldoc.ui.LibraryPageRead { public long generation(); public long documentId(int); public java.lang.String label(int); public java.lang.String accessibilityName(int); public void close(); }
-keep class app.smallthingz.alldoc.ui.IndexedLibraryInput { public java.lang.String uri(); public java.lang.String displayName(); public int openReadFd(); public void accepted(); public void close(); }
-keepclasseswithmembers,includedescriptorclasses class app.smallthingz.alldoc.core.NativeFuzzy { private static native byte[] matchesNative(...); }
-keep interface app.smallthingz.alldoc.core.NativeFuzzy$Cancellation { boolean isCancelled(); }
-keepclassmembers class * implements app.smallthingz.alldoc.core.NativeFuzzy$Cancellation { boolean isCancelled(); }
-keep class app.smallthingz.alldoc.ui.WindowLibrarySearch { public int preferredHeight(int,int,boolean); public boolean place(int,int,int,int); public int takeEditingChanges(); public java.lang.String query(); public void clearAndFocus(); public void dismissEditing(boolean); public boolean clearWithoutFocus(); public void close(); }
