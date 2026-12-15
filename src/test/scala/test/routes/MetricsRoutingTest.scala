package se.lu.nateko.cp.meta.test.routes

import akka.http.scaladsl.model.{RemoteAddress, StatusCodes}
import akka.http.scaladsl.model.headers.`X-Forwarded-For`
import akka.http.scaladsl.server.Route
import akka.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.routes.MetricsRouting

import java.net.InetAddress

class MetricsRoutingTest extends AnyFunSpec with ScalatestRouteTest{

	private def scrapeSamples(route: Route): Map[String, Double] =
		Get("/metrics") ~> route ~> check{
			assert(status == StatusCodes.OK)
			assert(contentType.mediaType.params("version") == "0.0.4")
			responseAs[String].linesIterator.filterNot(_.startsWith("#")).map{line =>
				val (name, value) = line.splitAt(line.lastIndexOf(' '))
				name -> value.drop(1).toDouble
			}.toMap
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
