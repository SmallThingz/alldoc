@file:JvmName("NativeDiagramRenderSessionKt")

package app.smallthingz.alldoc.engine

// Keep the existing JVM facade for stock callers while the editor compiles the
// real diagram session independently of the full document-session hierarchy.
internal val DocumentSession.nativeDiagramSession: NativeDiagramRenderSession?
    get() = (this as? NativeDiagramSessionOwner)?.nativeDiagramSession
