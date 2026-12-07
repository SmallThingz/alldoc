# Used only by the future matched app-owned PDF producer package.
-keep class app.smallthingz.alldoc.engine.ManagedPdfInput {
    public static app.smallthingz.alldoc.engine.ManagedPdfInput newEmpty(android.content.Context);
    public int[] appearance(long);
    public void admit(int,long);
    public int openOriginal(long);
    public int preparePage(int,int,int,int,int,long);
    public void finishCall();
    public void close();
}
-keep class app.smallthingz.alldoc.engine.ManagedPdfInputKt {
    private static native boolean pdfCallCurrent(long);
}
