package se.lu.nateko.cp.meta.routes

import akka.http.scaladsl.model.{ContentType, HttpEntity, HttpMethods, HttpResponse, Uri}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics
import io.prometheus.metrics.model.registry.PrometheusRegistry

import java.io.ByteArrayOutputStream
import scala.language.unsafeNulls

private[meta] class MetricsRouting{
	import RequestLogging.{onEntityEnd, secondsSince}

	private val registry = new PrometheusRegistry

	// Heap, GC, threads, class loading, plus process CPU, memory and open file descriptors
	JvmMetrics.builder().register(registry)

	// Request counts by status are the histograms' _count series, so there are no separate counters
	private val uploadDuration = Histogram.builder()
		.name("cpmeta_metadata_upload_request_duration_seconds")
		.help("Time in seconds from receipt of POST /upload to its response, by HTTP status code.")
		.labelNames("status")
		.classicOnly()
		.register(registry)

	private val sparqlDuration = Histogram.builder()
		.name("cpmeta_sparql_request_duration_seconds")
		.help("Time in seconds from receipt of a GET or POST /sparql request until its response body has been fully sent or aborted, by HTTP status code.")
		.labelNames("status")
		.classicUpperBounds(0.01, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60, 120)
		.classicOnly()
		.register(registry)

	private val uploadPath = Uri.Path("/upload")
	private val sparqlPath = Uri.Path("/sparql")
	private val writer = PrometheusTextFormatWriter.create()
	private val contentType = ContentType.parse(writer.getContentType()).toOption.get

	def observe(inner: Route): Route = {
		// Record the HTTP response after the exception and rejection handlers have run.
		val sealedRoute = Route.seal(inner)
		extractRequest: request =>
			val path = request.uri.path
			val method = request.method
			if(method == HttpMethods.POST && path == uploadPath){
				val started = System.nanoTime()
				mapResponse{ response =>
					uploadDuration.labelValues(response.status.intValue.toString).observe(secondsSince(started))
					response
				}(sealedRoute)
			} else if(path == sparqlPath && (method == HttpMethods.GET || method == HttpMethods.POST)){
				val started = System.nanoTime()
				mapResponse{ response =>
					val status = response.status.intValue.toString
					// not invoked if the body stream is never materialized, so such requests are neither timed nor counted
					onEntityEnd(response)(() => sparqlDuration.labelValues(status).observe(secondsSince(started)))
				}(sealedRoute)
			} else inner
	}

	def route: Route = (path("metrics") & get & AuthenticationRouting.ensureLocalRequest){
		val output = new ByteArrayOutputStream
		writer.write(output, registry.scrape())
		complete(HttpResponse(entity = HttpEntity(contentType, output.toByteArray)))
	}
}
