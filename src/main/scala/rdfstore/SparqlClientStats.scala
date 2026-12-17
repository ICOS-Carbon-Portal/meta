package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import org.apache.http.client.HttpClient
import org.apache.http.impl.client.CloseableHttpClient
import org.apache.http.protocol.HttpContext
import org.apache.http.{HttpHost, HttpRequest}
import org.apache.http.client.methods.CloseableHttpResponse
import org.eclipse.rdf4j.http.client.SharedHttpClientSessionManager

import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicLong, LongAdder}
import javax.management.{ObjectName, StandardMBean}
import scala.jdk.CollectionConverters.*
import scala.util.Try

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

/** JMX view of the requests of one [[SparqlClientStats]] made for one purpose (see [[SparqlClientStats.purposeOfCaller]]) */
trait SparqlPurposeStatsMBean {
	def getRequestCount: Long
	def getFailedRequestCount: Long
	/** Total time until the response headers were received (body streaming not included) */
	def getTotalTimeMillis: Long
}

final class SparqlPurposeStats extends SparqlPurposeStatsMBean {
	private val requests = LongAdder()
	private val failures = LongAdder()
	private val totalNanos = LongAdder()

	def getRequestCount: Long = requests.sum
	def getFailedRequestCount: Long = failures.sum
	def getTotalTimeMillis: Long = totalNanos.sum / 1_000_000

	private[rdfstore] def add(nanos: Long, failed: Boolean): Unit = {
		requests.increment()
		if (failed) failures.increment()
		totalNanos.add(nanos)
	}

	private[rdfstore] def reset(): Unit = {
		requests.reset()
		failures.reset()
		totalNanos.reset()
	}
}

final class SparqlClientStats extends SparqlClientStatsMBean {
	private val requests = LongAdder()
	private val failures = LongAdder()
	private val active = AtomicLong()
	private val totalNanos = LongAdder()
	private val maxNanos = AtomicLong()
	private val byPurpose = ConcurrentHashMap[String, SparqlPurposeStats]()
	/** The name these stats are registered under over JMX, if they are; new purposes are registered under it too */
	@volatile private var jmxName: String | Null = null

	/** The stats of the requests per purpose, see [[SparqlClientStats.purposeOfCaller]] */
	def purposes: Map[String, SparqlPurposeStats] = byPurpose.asScala.toMap

	private def purposeStats(purpose: String): SparqlPurposeStats =
		byPurpose.computeIfAbsent(purpose, p => {
			val ps = SparqlPurposeStats()
			val name = jmxName
			if (name != null) SparqlClientStats.registerPurpose(name, p, ps)
			ps
		})

	private[rdfstore] def setJmxName(name: String): Unit = synchronized {
		jmxName = name
		byPurpose.forEach((p, ps) => SparqlClientStats.registerPurpose(name, p, ps))
	}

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
		byPurpose.values.forEach(_.reset())
	}

	def track[T](req: => T)(isFailure: T => Boolean): T = {
		val purpose = SparqlClientStats.purposeOfCaller()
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
			purposeStats(purpose).add(elapsed, failed)
			SparqlClientStats.addToThreadTally(elapsed, failed)
		}
	}
}

object SparqlClientStats {

	/** The requests counted by [[tallyOnThisThread]] */
	final case class Tally(requests: Long, failedRequests: Long, totalNanos: Long) {
		def totalMillis: Long = totalNanos / 1_000_000
	}

	private final class ThreadTally {
		var requests = 0L
		var failures = 0L
		var nanos = 0L
		def add(other: ThreadTally): Unit = {
			requests += other.requests
			failures += other.failures
			nanos += other.nanos
		}
		def toTally = Tally(requests, failures, nanos)
	}

	private val threadTally = new ThreadLocal[ThreadTally | Null]

	private def addToThreadTally(nanos: Long, failed: Boolean): Unit = {
		val tally = threadTally.get
		if (tally != null) {
			tally.requests += 1
			if (failed) tally.failures += 1
			tally.nanos += nanos
		}
	}

	/** Runs `body`, counting the requests that the current thread makes meanwhile through any instrumented client.
	  * RDF4J's SPARQLRepository sends its requests on the calling thread (only the results are parsed in the
	  * background), so this counts every request of synchronous code, also while other threads use the same
	  * repositories. Requests from other threads that `body` starts are not counted. Tallies can be nested, the outer
	  * one includes the inner one's requests.
	  */
	def tallyOnThisThread[T](body: => T): (Try[T], Tally) = {
		val outer = threadTally.get
		val tally = ThreadTally()
		threadTally.set(tally)
		val res =
			try Try(body)
			finally {
				if (outer == null) threadTally.remove()
				else {
					threadTally.set(outer)
					outer.add(tally)
				}
			}
		(res, tally.toTally)
	}

	private val MetaPackage = "se.lu.nateko.cp.meta."

	/** Purposes of the requests, by the classes (prefixes of their names, within meta's package) whose code makes
	  * them, directly or through other code. An earlier rule wins over a later one anywhere on the stack, e.g. a
	  * metaflow run started by an upload is "metaflow", and the landing page code used by DoiService is "doi".
	  */
	private val PurposeRules: IndexedSeq[(String, String)] = IndexedSeq(
		"metaflow." -> "metaflow",
		"services.upload.DoiService" -> "doi",
		"routes.DoiRoute" -> "doi",
		// not all of services.upload: it has code shared with the landing pages and metaflows (StaticObjectReader,
		// PageContentMarshalling), and the services.upload package of rdf-common has nothing but shared code
		"services.upload.UploadService" -> "upload",
		"services.upload.MetadataUpdater" -> "upload",
		"services.upload.DataObjectInstanceServers" -> "upload",
		"services.upload.validation." -> "upload",
		"services.upload.completion." -> "upload",
		"routes.UploadApiRoute" -> "upload",
		"services.labeling." -> "labeling",
		"routes.LabelingApiRoute" -> "labeling",
		"routes.MetadataEntryRouting" -> "metadataEntry",
		"onto." -> "metadataEntry",
		"routes.SitemapRoute" -> "sitemap",
		"routes.StaticRoute" -> "static",
		"routes.AdminRouting" -> "admin",
		"ingestion." -> "ingestion",
		"services.linkeddata." -> "landingPage",
		"services.metaexport." -> "landingPage",
		"views." -> "landingPage",
		"routes.LinkedDataRoute" -> "landingPage",
		"routes.DtoDownloadRoute" -> "landingPage",
	).map((prefix, purpose) => (MetaPackage + prefix, purpose))

	val OtherPurpose = "other"

	private val stackWalker = StackWalker.getInstance()

	/** The purpose of a request made by the current thread, from the classes of the code on its stack (see
	  * [[PurposeRules]]), or "other". RDF4J's SPARQLRepository sends the requests on the calling thread, and code
	  * running in a Future still has the class whose code created it (a lambda's) on the stack.
	  */
	def purposeOfCaller(): String = {
		val best: Int = stackWalker.walk[Int] { frames =>
			var best = PurposeRules.length
			val it = frames.iterator
			while (best > 0 && it.hasNext) {
				val cls = it.next().getClassName
				if (cls.startsWith(MetaPackage)) {
					val i = PurposeRules.indexWhere((prefix, _) => cls.startsWith(prefix))
					if (i >= 0 && i < best) best = i
				}
			}
			best
		}
		if (best < PurposeRules.length) PurposeRules(best)._2 else OtherPurpose
	}

	private def objectName(name: String) =
		ObjectName(s"se.lu.nateko.cp.meta:type=RdfStoreSparqlClient,name=$name")

	private def purposeObjectName(name: String, purpose: String) =
		ObjectName(s"se.lu.nateko.cp.meta:type=RdfStoreSparqlPurpose,client=$name,purpose=$purpose")

	private def registerBean[T](on: ObjectName, bean: T, iface: Class[T]): Unit = {
		val server = ManagementFactory.getPlatformMBeanServer
		if (server.isRegistered(on)) server.unregisterMBean(on)
		server.registerMBean(StandardMBean(bean, iface), on)
	}

	private def registerPurpose(name: String, purpose: String, stats: SparqlPurposeStats): Unit =
		registerBean(purposeObjectName(name, purpose), stats, classOf[SparqlPurposeStatsMBean])

	/** Registers the stats with the platform MBean server, replacing a previous registration of the same name. The
	  * stats per purpose are registered as well, each one as soon as there is a request for it.
	  */
	def register(name: String, stats: SparqlClientStats): Unit = {
		registerBean(objectName(name), stats, classOf[SparqlClientStatsMBean])
		stats.setJmxName(name)
	}

	def unregister(name: String): Unit = {
		val server = ManagementFactory.getPlatformMBeanServer
		val on = objectName(name)
		if (server.isRegistered(on)) server.unregisterMBean(on)
		val purposes = ObjectName(s"se.lu.nateko.cp.meta:type=RdfStoreSparqlPurpose,client=$name,*")
		server.queryNames(purposes, null).forEach(server.unregisterMBean)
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
