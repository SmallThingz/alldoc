-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

-keep class app.smallthingz.alldoc.core.NativeDocuments { native <methods>; }
-keep interface app.smallthingz.alldoc.core.NativeDocuments$Cancellation { *; }
-keepclassmembers class * implements app.smallthingz.alldoc.core.NativeDocuments$Cancellation { boolean isCancelled(); }
-keep interface app.smallthingz.alldoc.core.NativeFuzzy$Cancellation { boolean isCancelled(); }
-keepclassmembers class * implements app.smallthingz.alldoc.core.NativeFuzzy$Cancellation { boolean isCancelled(); }
