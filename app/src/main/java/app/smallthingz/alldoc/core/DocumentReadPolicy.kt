package app.smallthingz.alldoc.core

import java.util.concurrent.CancellationException
import org.jsoup.nodes.Element

/** Common bounded text rules; no file dispatch or native importer dependency. */
internal object DocumentReadPolicy {
    const val TEXT_LIMIT = 512 * 1024

    fun check(cancel: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancel()) throw CancellationException("Document read cancelled")
    }

    fun removeHiddenSubtrees(root: Element, cancel: () -> Boolean) {
        // Static text retains searchable until-found content, but not ordinary hidden subtrees.
        for (element in root.select("[hidden]")) {
            check(cancel)
            val value = element.attr("hidden")
            if (!(value.equals("until-found", ignoreCase = true) && value.all { it <= '\u007f' })) element.remove()
        }
    }
}
