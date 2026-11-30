package se.lu.nateko.cp.meta.test.routes

import akka.http.scaladsl.Http
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.model.{StatusCodes, Uri}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.routes.SparqlProxyRoute

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

class SparqlProxyRouteTests extends AnyFunSpec with ScalatestRouteTest {

	// stands in for the public SPARQL endpoint of the RDF store
	private val backend = Await.result(
		Http().newServerAt("127.0.0.1", 0).bind(
			path("sparql"):
				extractRequest: req =>
					val clientIp = req.headers.find(_.is("x-forwarded-for")).fold("none")(_.value)
					entity(as[String]): body =>
						complete(StatusCodes.Accepted -> s"${req.method.value} ${req.uri.rawQueryString.getOrElse("")} $clientIp $body")
		),
		10.seconds
	)

	override def afterAll(): Unit =
		Await.result(backend.unbind(), 10.seconds)
		super.afterAll()

	private val route = SparqlProxyRoute(Uri(s"http://127.0.0.1:${backend.localAddress.getPort}/sparql"))

	describe("SPARQL proxy") {
		it("passes GET requests through, with the raw query string and the client IP") {
			Get("/sparql?query=select%20*%20%7B%3Fs%20%3Fp%20%3Fo%7D") ~> RawHeader("X-Forwarded-For", "1.2.3.4") ~> route ~> check {
				assert(status === StatusCodes.Accepted)
				assert(responseAs[String] === "GET query=select%20*%20%7B%3Fs%20%3Fp%20%3Fo%7D 1.2.3.4 ")
			}
		}

		it("passes POST requests through, with the payload") {
			Post("/sparql", "select * {?s ?p ?o}") ~> route ~> check {
				assert(responseAs[String] === "POST  none select * {?s ?p ?o}")
			}
		}

		it("only serves /sparql") {
			Get("/sparqlclient") ~> route ~> check {
				assert(!handled)
			}
		}
	}
}
