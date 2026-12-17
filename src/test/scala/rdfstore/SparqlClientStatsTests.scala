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
