package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import org.apache.http.client.HttpClient
import org.apache.http.impl.client.CloseableHttpClient
import org.apache.http.protocol.HttpContext
import org.apache.http.{HttpHost, HttpRequest}
import org.apache.http.client.methods.CloseableHttpResponse
import org.eclipse.rdf4j.http.client.SharedHttpClientSessionManager

import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.{AtomicLong, LongAdder}
import javax.management.{ObjectName, StandardMBean}

/** JMX view of the HTTP requests made through RDF4J to a SPARQL endpoint of the RDF store */
trait SparqlClientStatsMBean {
	def getRequestCount: Long
	def getFailedRequestCount: Long
	def getActiveRequests: Long
	/** Total time until the response headers were received (body streaming not included) */
	def getTotalTimeMillis: Long
	def getMaxTimeMillis: Long
	def getAverageTimeMillis: Double
	def reset(): Unit
}

final class SparqlClientStats extends SparqlClientStatsMBean {
	private val requests = LongAdder()
	private val failures = LongAdder()
	private val active = AtomicLong()
	private val totalNanos = LongAdder()
	private val maxNanos = AtomicLong()

	def getRequestCount: Long = requests.sum
	def getFailedRequestCount: Long = failures.sum
	def getActiveRequests: Long = active.get
	def getTotalTimeMillis: Long = totalNanos.sum / 1_000_000
	def getMaxTimeMillis: Long = maxNanos.get / 1_000_000

	def getAverageTimeMillis: Double = {
		val n = requests.sum
		if (n == 0) 0 else totalNanos.sum.toDouble / n / 1_000_000
	}

	def reset(): Unit = {
		requests.reset()
		failures.reset()
		totalNanos.reset()
		maxNanos.set(0)
	}

	def track[T](req: => T)(isFailure: T => Boolean): T = {
		active.incrementAndGet()
		val start = System.nanoTime()
		var failed = true
		try {
			val res = req
			failed = isFailure(res)
			res
		} finally {
			val elapsed = System.nanoTime() - start
			active.decrementAndGet()
			requests.increment()
			if (failed) failures.increment()
			totalNanos.add(elapsed)
			maxNanos.accumulateAndGet(elapsed, (a, b) => math.max(a, b))
		}
	}
}

object SparqlClientStats {

	private def objectName(name: String) =
		ObjectName(s"se.lu.nateko.cp.meta:type=RdfStoreSparqlClient,name=$name")

	/** Registers the stats with the platform MBean server, replacing a previous registration of the same name */
	def register(name: String, stats: SparqlClientStats): Unit = {
		val server = ManagementFactory.getPlatformMBeanServer
		val on = objectName(name)
		if (server.isRegistered(on)) server.unregisterMBean(on)
		server.registerMBean(StandardMBean(stats, classOf[SparqlClientStatsMBean]), on)
	}

	def unregister(name: String): Unit = {
		val server = ManagementFactory.getPlatformMBeanServer
		val on = objectName(name)
		if (server.isRegistered(on)) server.unregisterMBean(on)
	}

	/** Session manager for SPARQLRepository that keeps RDF4J's default HTTP client (and its lifecycle), but
	  * records every request made with it in `stats`
	  */
	final class InstrumentedSessionManager(stats: SparqlClientStats) extends SharedHttpClientSessionManager {
		@volatile private var instrumented: HttpClient | Null = null

		override def getHttpClient: HttpClient = {
			val res = instrumented
			if (res != null) res
			else synchronized {
				if (instrumented == null) {
					instrumented = super.getHttpClient match {
						case inner: CloseableHttpClient => InstrumentedHttpClient(inner, stats)
						case other => other
					}
				}
				instrumented
			}
		}
	}

	/** Delegates to `inner`; closing is left to the owner of `inner` */
	private final class InstrumentedHttpClient(inner: CloseableHttpClient, stats: SparqlClientStats)
	extends CloseableHttpClient {

		override protected def doExecute(target: HttpHost, request: HttpRequest, context: HttpContext): CloseableHttpResponse =
			stats.track(inner.execute(target, request, context))(_.getStatusLine.getStatusCode >= 400)

		override def close(): Unit = ()

		@deprecated("delegated deprecated API", "")
		override def getParams = inner.getParams

		@deprecated("delegated deprecated API", "")
		override def getConnectionManager = inner.getConnectionManager
	}
}
