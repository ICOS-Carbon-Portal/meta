package se.lu.nateko.cp.meta.test.routes

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, RemoteAddress, StatusCodes}
import akka.http.scaladsl.model.headers.`X-Forwarded-For`
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{ExceptionHandler, Route, ValidationRejection}
import akka.http.scaladsl.testkit.ScalatestRouteTest
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.routes.MetricsRouting

import java.net.InetAddress
import scala.concurrent.duration.DurationInt

class MetricsRoutingTest extends AnyFunSpec with ScalatestRouteTest{

	private def scrapeSamples(route: Route): Map[String, Double] =
		Get("/metrics") ~> route ~> check{
			assert(status == StatusCodes.OK)
			responseAs[String].linesIterator.filterNot(_.startsWith("#")).map{line =>
				val (name, value) = line.splitAt(line.lastIndexOf(' '))
				name -> value.drop(1).toDouble
			}.toMap
		}

	it("records status and time until the end of the response body for GET and POST /sparql"){
		val metrics = new MetricsRouting
		val route = Route.seal(metrics.observe(
			metrics.route ~
			path("sparql"){
				options(complete(StatusCodes.OK)) ~
				get{
					parameter("query"){
						case "slow" =>
							val body = Source.single(ByteString("slow result")).initialDelay(300.millis)
							complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, body))
						case _ => complete("fast result")
					} ~
					complete(StatusCodes.BadRequest -> "no query")
				} ~
				post(complete("posted result"))
			}
		))

		Get("/sparql?query=slow") ~> route ~> check{
			assert(responseAs[String] == "slow result")
		}
		Get("/sparql?query=fast") ~> route ~> check{
			assert(responseAs[String] == "fast result")
		}
		Get("/sparql") ~> route ~> check{
			assert(status == StatusCodes.BadRequest)
		}
		Post("/sparql") ~> route ~> check{
			assert(status == StatusCodes.OK)
		}
		Options("/sparql") ~> route ~> check{
			assert(status == StatusCodes.OK)
		}
		Get("/sparql/etc") ~> route ~> check{
			assert(status == StatusCodes.NotFound)
		}

		val samples = scrapeSamples(route)
		assert(samples("""cpmeta_sparql_request_duration_seconds_count{status="200"}""") == 3)
		assert(samples("""cpmeta_sparql_request_duration_seconds_count{status="400"}""") == 1)
		// the slow GET is the only one above 0.25 s
		assert(samples("""cpmeta_sparql_request_duration_seconds_bucket{status="200",le="0.25"}""") == 2)
		assert(samples("""cpmeta_sparql_request_duration_seconds_bucket{status="200",le="+Inf"}""") == 3)
		assert(samples("""cpmeta_sparql_request_duration_seconds_bucket{status="400",le="0.25"}""") == 1)
		assert(!samples.keys.exists(_.startsWith("cpmeta_metadata_upload_request_duration_seconds_count{")))
	}
	it("records the final status and latency only for POST /upload"){
		val metrics = new MetricsRouting
		val handleUploadFailure = handleExceptions(ExceptionHandler{
			case _: IllegalStateException => complete(StatusCodes.InternalServerError)
		})
		val route = Route.seal(metrics.observe(
			metrics.route ~
			(path("upload") & post & handleUploadFailure){
				parameter("result".?){
					case Some("invalid") => reject(ValidationRejection("Invalid metadata"))
					case Some("failed") => throw new IllegalStateException("Registration failed")
					case _ => complete("Registered")
				}
			}
		))

		Post("/upload") ~> route ~> check{
			assert(status == StatusCodes.OK)
			assert(responseAs[String] == "Registered")
		}
		Post("/upload?result=invalid") ~> route ~> check{
			assert(status == StatusCodes.BadRequest)
		}
		Post("/upload?result=failed") ~> route ~> check{
			assert(status == StatusCodes.InternalServerError)
		}
		Get("/upload") ~> route ~> check{
			assert(status == StatusCodes.MethodNotAllowed)
		}
		Post("/upload/etc") ~> route ~> check{
			assert(status == StatusCodes.NotFound)
		}

		Get("/metrics") ~> route ~> check{
			assert(status == StatusCodes.OK)
			assert(contentType.mediaType.params("version") == "0.0.4")
			val samples = responseAs[String].linesIterator.filterNot(_.startsWith("#")).map{line =>
				val (name, value) = line.splitAt(line.lastIndexOf(' '))
				name -> value.drop(1).toDouble
			}.toMap
			for(status <- Seq("200", "400", "500")){
				assert(samples(s"""cpmeta_metadata_upload_request_duration_seconds_count{status="$status"}""") == 1)
				assert(samples(s"""cpmeta_metadata_upload_request_duration_seconds_bucket{status="$status",le="+Inf"}""") == 1)
			}
			assert(!samples.keys.exists(_.startsWith("cpmeta_metadata_upload_request_duration_seconds_count{status=\"405\"")))
		}
	}

	it("exposes JVM and process metrics"){
		val samples = scrapeSamples(new MetricsRouting().route)
		assert(samples("""jvm_memory_used_bytes{area="heap"}""") > 0)
		assert(samples("jvm_threads_current") > 0)
		assert(samples.keys.exists(_.startsWith("jvm_gc_collection_seconds_count{")))
		assert(samples("process_cpu_seconds_total") > 0)
	}

	it("forbids scrape requests with X-Forwarded-For"){
		val metrics = new MetricsRouting
		val forwarded = `X-Forwarded-For`(RemoteAddress(InetAddress.getLoopbackAddress.nn))
		Get("/metrics") ~> addHeader(forwarded) ~> metrics.route ~> check{
			assert(status == StatusCodes.Forbidden)
		}
	}
}
