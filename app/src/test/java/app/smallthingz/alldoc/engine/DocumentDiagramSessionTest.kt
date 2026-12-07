package app.smallthingz.alldoc.engine

import app.smallthingz.alldoc.ui.PreviewFontDependency
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

/** Real extension/stock caller; no renderer, Android view or native process is started. */
class DocumentDiagramSessionTest {
    @Test fun ordinarySessionDoesNotAcquireDiagramOwnership() {
        val session = session()
        assertNull(session.nativeDiagramSession)
        assertSame(PreviewFontDependency.NONE, PreviewFontDependency.from(session))
    }

    @Test fun actualOwnerGetterIsConsultedExactlyOncePerRequest() {
        var requests = 0
        val session = session { requests++; null }
        assertNull(session.nativeDiagramSession)
        assertEquals(1, requests)
        assertSame(PreviewFontDependency.NONE, PreviewFontDependency.from(session))
        assertEquals(2, requests)
    }

    @Test fun anOwnerFailureIsNotRecastAsANonDiagram() {
        val failure = IllegalStateException("retired owner")
        val session = session { throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { session.nativeDiagramSession })
        assertSame(failure, assertThrows(IllegalStateException::class.java) { PreviewFontDependency.from(session) })
    }

    @Test fun existingJvmGetterRemainsOnTheOriginalFacade() {
        val facade = Class.forName("app.smallthingz.alldoc.engine.NativeDiagramRenderSessionKt")
        val getter = facade.getDeclaredMethod("getNativeDiagramSession", DocumentSession::class.java)
        assertTrue(Modifier.isStatic(getter.modifiers))
        assertEquals(NativeDiagramRenderSession::class.java, getter.returnType)
        assertNull(getter.invoke(null, session()))
    }

    private fun session(owner: (() -> NativeDiagramRenderSession?)? = null): DocumentSession {
        val interfaces = if (owner == null) arrayOf(DocumentSession::class.java)
            else arrayOf(DocumentSession::class.java, NativeDiagramSessionOwner::class.java)
        return Proxy.newProxyInstance(DocumentSession::class.java.classLoader, interfaces) { _, method, _ ->
            if (method.name == "getNativeDiagramSession" && owner != null) owner()
            else throw AssertionError("Unexpected document operation: ${method.name}")
        } as DocumentSession
    }
}
