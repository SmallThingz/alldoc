package app.smallthingz.alldoc.engine

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.CancellationSignal

/** Optional process-local completed data. Every caller still admits and validates its own source. */
internal class DiagramSvgReuse private constructor(private val application: Application) : ComponentCallbacks2 {
    private val maximumPayload = 4L * (DiagramRenderer.MAX_SOURCE_BYTES.toLong() +
        DiagramRenderer.MAX_SVG_CHARS + MAX_DIAGRAM_DESCRIPTION_CHARS)
    // No preallocation. Up to two accepted maximum payloads, capped at 1/16 of this process heap.
    private val cache = DiagramSvgCache<Configuration>(minOf(Runtime.getRuntime().maxMemory() / 16, maximumPayload))

    inner class Lookup internal constructor(private val ticket: DiagramSvgCache.Ticket<Configuration>) {
        private fun current(): Boolean {
            if (!cache.isCurrent(ticket)) return false
            if (Configuration(application.resources.configuration) != ticket.key.configuration) {
                cache.clearIfCurrent(ticket)
                return false
            }
            return cache.isCurrent(ticket)
        }

        fun cached(): ReusableDiagramSvg? = optional { if (current()) cache.lookup(ticket) else null }

        fun publisher(svg: DiagramSvgPayload, width: Float, height: Float, description: DiagramTextDescription,
            producerJobId: Int?, fontUsage: DiagramFontUsage? = null,
            textGeometry: DiagramTextGeometry? = null): ((CancellationSignal) -> Unit)? = optional {
            val value = ReusableDiagramSvg(svg, width, height, description, producerJobId, fontUsage, textGeometry)
            if (!cache.eligible(ticket.key, value)) null else { signal: CancellationSignal ->
                if (!signal.isCanceled) optional {
                    if (current()) cache.publish(ticket, value, cancelled = signal.isCanceled)
                }
                Unit
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = cache.clear()
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) = cache.clear()
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() = cache.clear()

    companion object {
        private var shared: DiagramSvgReuse? = null
        private var registrationFailed = false

        @Synchronized fun probe(context: Context, source: String, engine: String,
            renderer: Any): Lookup? = optional {
            val application = context.applicationContext as? Application ?: return@optional null
            if (registrationFailed) return@optional null
            val owner = shared ?: DiagramSvgReuse(application).also { created ->
                try { application.registerComponentCallbacks(created) }
                catch (failure: Exception) { registrationFailed = true; throw failure }
                catch (failure: OutOfMemoryError) { registrationFailed = true; throw failure }
                shared = created
            }
            if (owner.application !== application) return@optional null
            val configuration = Configuration(application.resources.configuration)
            owner.Lookup(owner.cache.probe(DiagramSvgCache.Key(source, engine, configuration, renderer)))
        }

        private inline fun <T> optional(block: () -> T): T? =
            try { block() } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
    }
}
