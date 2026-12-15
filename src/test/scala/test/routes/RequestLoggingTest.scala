package se.lu.nateko.cp.meta.test.routes

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, Uri}
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import akka.http.scaladsl.testkit.ScalatestRouteTest
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.routes.RequestLogging

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

class RequestLoggingTest extends AnyFunSpec with ScalatestRouteTest{

	describe("request ids"){
		val route = Route.seal(RequestLogging(
			path("other"){ complete("other") } ~
			(path("upload") & post){ complete("Registered") } ~
			path("sparql"){
				val body = Source.single(ByteString("result")).initialDelay(50.millis)
				(get | post)(complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, body)))
			}
		))
		def responseRequestId = header("X-Request-ID").map(_.value)
		def isGenerated(id: String) = "meta-[0-9a-z]{12}".r.matches(id)

		it("are generated for POST /upload and returned in a response header"){
			Post("/upload") ~> route ~> check{
				assert(responseRequestId.exists(isGenerated))
			}
		}

		it("are generated for GET and POST /sparql and returned in a response header"){
			for(req <- Seq(Get("/sparql"), Post("/sparql"))) req ~> route ~> check{
				assert(responseAs[String] == "result")
				assert(responseRequestId.exists(isGenerated))
			}
		}

		it("are taken from a well-formed incoming X-Request-ID header"){
			Post("/upload") ~> addHeader(RawHeader("X-Request-ID", "nginx-abc.123")) ~> route ~> check{
				assert(responseRequestId == Some("nginx-abc.123"))
			}
			Get("/sparql") ~> addHeader(RawHeader("X-Request-ID", "nginx-def.456")) ~> route ~> check{
				assert(responseRequestId == Some("nginx-def.456"))
			}
		}

		it("replace malformed incoming X-Request-ID headers"){
			val bad = Seq("has space", "x".repeat(65).nn, "quote\"", "")
			for(id <- bad) Post("/upload") ~> addHeader(RawHeader("X-Request-ID", id)) ~> route ~> check{
				assert(responseRequestId.exists(isGenerated))
			}
		}

		it("are not added to other requests"){
			Get("/other") ~> route ~> check{
				assert(responseRequestId.isEmpty)
			}
		}

		it("are put into the MDC of the completion log events, and only there"){
			val logger = RequestLogging.log.asInstanceOf[LogbackLogger]
			val appender = new ListAppender[ILoggingEvent]
			appender.start()
			logger.addAppender(appender)
			try
				Post("/upload") ~> addHeader(RawHeader("X-Request-ID", "upload-id")) ~> route ~> check{
					assert(status.isSuccess())
				}
				Get("/sparql") ~> addHeader(RawHeader("X-Request-ID", "sparql-id")) ~> route ~> check{
					assert(responseAs[String] == "result")
				}
				def loggedIds = appender.synchronized(appender.list.nn.asScala.toList).map(_.getMDCPropertyMap.nn.get(RequestLogging.RequestIdMdcKey))
				// SPARQL completion is logged when the response stream terminates, possibly after `check`
				val deadline = 5.seconds.fromNow
				while loggedIds.size < 2 && deadline.hasTimeLeft() do Thread.sleep(20)
				assert(loggedIds == List("upload-id", "sparql-id"))
				assert(org.slf4j.MDC.get(RequestLogging.RequestIdMdcKey) == null)
			finally
				logger.detachAppender(appender)
				appender.stop()
		}
	}

	describe("queryParamsForLog"){
		import RequestLogging.queryParamsForLog

		it("is empty without a query string"){
			assert(queryParamsForLog(Uri("/sparql")) == "")
		}

		it("decodes parameters, escapes quotes and backslashes, and turns whitespace into spaces"){
			val query = "SELECT ?s\nWHERE {\r\n\t?s ?p \"o\\\" }"
			val uri = Uri("/sparql").withQuery(Uri.Query("query" -> query, "type" -> "csv"))
			assert(queryParamsForLog(uri) ==
				"""; query parameters: query="SELECT ?s WHERE {   ?s ?p \"o\\\" }", type="csv"""")
		}

		it("tolerates percent-encoded bytes that are not valid UTF-8"){
			// malformed percent-encoding is rejected when the URI is parsed, invalid UTF-8 is not
			assert(queryParamsForLog(Uri("/sparql?query=%ff")) == "; query parameters: query=\"\"")
		}

		it("keeps letters of any script but drops all other non-ASCII characters"){
			val uri = Uri("/sparql").withQuery(Uri.Query("query" -> "Lönnstorp‮° x"))
			assert(queryParamsForLog(uri) == """; query parameters: query="Lönnstorp x"""")
		}
	}
}
