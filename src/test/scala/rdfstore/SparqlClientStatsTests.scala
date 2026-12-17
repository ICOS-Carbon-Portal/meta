package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import org.apache.http.client.methods.CloseableHttpResponse
import org.apache.http.entity.{ContentType, StringEntity}
import org.apache.http.impl.client.CloseableHttpClient
import org.apache.http.message.BasicHttpResponse
import org.apache.http.protocol.HttpContext
import org.apache.http.{HttpHost, HttpRequest, HttpVersion}
import org.eclipse.rdf4j.repository.sparql.SPARQLRepository
import org.scalatest.funspec.AnyFunSpec

import java.io.IOException
import java.lang.management.ManagementFactory
import javax.management.ObjectName
import scala.util.Try

class SparqlClientStatsTests extends AnyFunSpec {
	import SparqlClientStatsTests.*

	/** Runs a SPARQL query through SPARQLRepository, with HTTP answered in-process by `fake` */
	private def runQuery(fake: CloseableHttpClient, stats: SparqlClientStats): Unit = {
		val mgr = SparqlClientStats.InstrumentedSessionManager(stats)
		mgr.setHttpClient(fake)
		val repo = SPARQLRepository("http://rdfstore.invalid/sparql")
		repo.setHttpClientSessionManager(mgr)
		try {
			val conn = repo.getConnection
			try {
				val res = conn.prepareTupleQuery("select ?x where {?x ?p ?o}").evaluate()
				try {
					while (res.hasNext) res.next()
				} finally {
					res.close()
				}
			} finally {
				conn.close()
			}
		} finally {
			repo.shutDown()
			mgr.shutDown()
		}
	}

	describe("SparqlClientStats") {

		it("counts successful requests made through SPARQLRepository") {
			val stats = SparqlClientStats()
			runQuery(FakeHttpClient(Right(200)), stats)
			assert(stats.getRequestCount === 1)
			assert(stats.getFailedRequestCount === 0)
			assert(stats.getActiveRequests === 0)
		}

		it("counts requests with error status as failed") {
			val stats = SparqlClientStats()
			Try(runQuery(FakeHttpClient(Right(500)), stats))
			assert(stats.getRequestCount === 1)
			assert(stats.getFailedRequestCount === 1)
			assert(stats.getActiveRequests === 0)
		}

		it("counts requests that throw as failed") {
			val stats = SparqlClientStats()
			Try(runQuery(FakeHttpClient(Left(IOException("connection refused"))), stats))
			assert(stats.getRequestCount >= 1)
			assert(stats.getFailedRequestCount === stats.getRequestCount)
			assert(stats.getActiveRequests === 0)
		}

		it("is exposed over JMX") {
			val stats = SparqlClientStats()
			SparqlClientStats.register("test", stats)
			try {
				runQuery(FakeHttpClient(Right(200)), stats)
				val on = ObjectName("se.lu.nateko.cp.meta:type=RdfStoreSparqlClient,name=test")
				val count = ManagementFactory.getPlatformMBeanServer.getAttribute(on, "RequestCount")
				assert(count === 1L)
			} finally {
				SparqlClientStats.unregister("test")
			}
		}
	}

	describe("SparqlClientStats purposes") {

		def counts(stats: SparqlClientStats): Map[String, Long] =
			stats.purposes.view.mapValues(_.getRequestCount).toMap

		it("counts requests without a known caller as other") {
			val stats = SparqlClientStats()
			Try(runQuery(FakeHttpClient(Right(500)), stats))
			assert(counts(stats) === Map("other" -> 1L))
			assert(stats.purposes("other").getFailedRequestCount === 1)
		}

		it("takes the purpose from the classes of the calling code") {
			val stats = SparqlClientStats()
			se.lu.nateko.cp.meta.services.linkeddata.PurposeTestCaller(runQuery(FakeHttpClient(Right(200)), stats))
			se.lu.nateko.cp.meta.metaflow.PurposeTestCaller(runQuery(FakeHttpClient(Right(200)), stats))
			assert(counts(stats) === Map("landingPage" -> 1L, "metaflow" -> 1L))
		}

		it("prefers the earlier rule, wherever it is on the stack") {
			val stats = SparqlClientStats()
			se.lu.nateko.cp.meta.metaflow.PurposeTestCaller(
				se.lu.nateko.cp.meta.services.linkeddata.PurposeTestCaller(runQuery(FakeHttpClient(Right(200)), stats))
			)
			assert(counts(stats) === Map("metaflow" -> 1L))
		}

		it("does not count code in services.upload shared with the landing pages as upload") {
			val stats = SparqlClientStats()
			se.lu.nateko.cp.meta.services.upload.PurposeTestCaller(runQuery(FakeHttpClient(Right(200)), stats))
			se.lu.nateko.cp.meta.services.upload.PurposeTestCaller(
				se.lu.nateko.cp.meta.services.linkeddata.PurposeTestCaller(runQuery(FakeHttpClient(Right(200)), stats))
			)
			assert(counts(stats) === Map("other" -> 1L, "landingPage" -> 1L))
		}

		it("is exposed over JMX, also for purposes that appear after registration") {
			val stats = SparqlClientStats()
			SparqlClientStats.register("test", stats)
			try {
				se.lu.nateko.cp.meta.metaflow.PurposeTestCaller(runQuery(FakeHttpClient(Right(200)), stats))
				val on = ObjectName("se.lu.nateko.cp.meta:type=RdfStoreSparqlPurpose,client=test,purpose=metaflow")
				val count = ManagementFactory.getPlatformMBeanServer.getAttribute(on, "RequestCount")
				assert(count === 1L)
			} finally {
				SparqlClientStats.unregister("test")
			}
			val left = ManagementFactory.getPlatformMBeanServer
				.queryNames(ObjectName("se.lu.nateko.cp.meta:type=RdfStoreSparqlPurpose,client=test,*"), null)
			assert(left.isEmpty)
		}
	}

	describe("SparqlClientStats.tallyOnThisThread") {

		it("counts the requests of the current thread, including those of nested tallies") {
			val stats = SparqlClientStats()
			val (innerRes, outer) = SparqlClientStats.tallyOnThisThread {
				runQuery(FakeHttpClient(Right(200)), stats)
				SparqlClientStats.tallyOnThisThread(runQuery(FakeHttpClient(Right(500)), stats))._2
			}
			val inner = innerRes.get
			assert(inner.requests === 1)
			assert(inner.failedRequests === 1)
			assert(outer.requests === 2)
			assert(outer.failedRequests === 1)
			assert(stats.getRequestCount === 2)
		}

		it("does not count the requests of other threads") {
			val stats = SparqlClientStats()
			val (_, tally) = SparqlClientStats.tallyOnThisThread {
				val query: Runnable = () => runQuery(FakeHttpClient(Right(200)), stats)
				val other = new Thread(query)
				other.start()
				other.join()
			}
			assert(stats.getRequestCount === 1)
			assert(tally.requests === 0)
		}

		it("returns the error of the body, with the requests made until then") {
			val stats = SparqlClientStats()
			val (res, tally) = SparqlClientStats.tallyOnThisThread(
				runQuery(FakeHttpClient(Left(IOException("connection refused"))), stats)
			)
			assert(res.isFailure)
			assert(tally.requests >= 1)
			assert(tally.failedRequests === tally.requests)
		}

		it("stops counting when the body is done") {
			val stats = SparqlClientStats()
			SparqlClientStats.tallyOnThisThread(runQuery(FakeHttpClient(Right(200)), stats))
			val (_, outer) = SparqlClientStats.tallyOnThisThread {
				SparqlClientStats.tallyOnThisThread(())
				runQuery(FakeHttpClient(Right(200)), stats)
			}
			assert(outer.requests === 1)
		}
	}
}

object SparqlClientStatsTests {

	private val emptyResult = """{"head":{"vars":["x"]},"results":{"bindings":[]}}"""
	private val resultType = ContentType.create("application/sparql-results+json", "UTF-8")

	/** Answers every request with an empty SPARQL result and the given status, or throws the given error */
	class FakeHttpClient(outcome: Either[IOException, Int]) extends CloseableHttpClient {

		override protected def doExecute(target: HttpHost, request: HttpRequest, context: HttpContext): CloseableHttpResponse =
			outcome match {
				case Left(err) => throw err
				case Right(status) =>
					val resp = new BasicHttpResponse(HttpVersion.HTTP_1_1, status, "") with CloseableHttpResponse {
						override def close(): Unit = ()
					}
					resp.setEntity(StringEntity(emptyResult, resultType))
					resp.setHeader("Content-Type", resultType.toString)
					resp
			}

		override def close(): Unit = ()

		@deprecated("required by the deprecated HttpClient API", "")
		override def getParams = throw UnsupportedOperationException()

		@deprecated("required by the deprecated HttpClient API", "")
		override def getConnectionManager = throw UnsupportedOperationException()
	}
}
