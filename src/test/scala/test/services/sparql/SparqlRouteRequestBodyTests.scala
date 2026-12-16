package se.lu.nateko.cp.meta.test.services.sparql

import akka.http.scaladsl.marshalling.{Marshaller, ToResponseMarshaller}
import akka.http.scaladsl.model.*
import akka.http.scaladsl.testkit.ScalatestRouteTest
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.scalatest.funsuite.AnyFunSuite
import se.lu.nateko.cp.meta.SparqlServerConfig
import se.lu.nateko.cp.meta.api.SparqlQuery
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.routes.SparqlRoute

class SparqlRouteRequestBodyTests extends AnyFunSuite with ScalatestRouteTest:

	private val config = SparqlServerConfig(
		maxQueryRuntimeSec = 5,
		quotaPerMinute = 2,
		quotaPerHour = 2,
		maxParallelQueries = 2,
		maxQueryQueue = 0,
		banLength = 10,
		maxCacheableQuerySize = 8388608,
		adminUsers = Nil
	)

	// Echoes the query back instead of executing it
	private given ToResponseMarshaller[SparqlQuery] = Marshaller.opaque: q =>
		HttpResponse(entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, q.query))

	private given EnvriConfigs = Map.empty

	private val route = SparqlRoute(config)

	// A distinct query per test, so that no test can be answered from the cache filled by another
	private def query(n: Int) = s"select * where {?s ?p ?o} limit $n"

	// Like a request body that arrives after the headers: a stream that can only be read once
	private def oneTimeEntity(contentType: ContentType, payload: String): RequestEntity =
		val source = Source.single(ByteString(payload)).preMaterialize()._2
		HttpEntity(contentType, payload.length.toLong, source)

	test("Plain-text query POSTed as a streamed body is executed"):
		val entity = oneTimeEntity(ContentTypes.`text/plain(UTF-8)`, query(1))
		Post("/sparql", entity) ~> route ~> check:
			assert(status === StatusCodes.OK)
			assert(responseAs[String] === query(1))

	test("Query POSTed as a form field in a streamed body is executed"):
		val formType = ContentType(MediaTypes.`application/x-www-form-urlencoded`)
		val entity = oneTimeEntity(formType, FormData("query" -> query(2)).fields.toString)
		Post("/sparql", entity) ~> route ~> check:
			assert(status === StatusCodes.OK)
			assert(responseAs[String] === query(2))

	test("Plain-text query POSTed as a strict body is executed"):
		Post("/sparql", query(3)) ~> route ~> check:
			assert(status === StatusCodes.OK)
			assert(responseAs[String] === query(3))

	test("Query given as a URL parameter of a GET is executed"):
		Get(Uri("/sparql").withQuery(Uri.Query("query" -> query(4)))) ~> route ~> check:
			assert(status === StatusCodes.OK)
			assert(responseAs[String] === query(4))

end SparqlRouteRequestBodyTests
