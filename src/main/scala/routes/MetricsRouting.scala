package se.lu.nateko.cp.meta.routes

import akka.http.scaladsl.model.{ContentType, HttpEntity, HttpResponse}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics
import io.prometheus.metrics.model.registry.PrometheusRegistry

import java.io.ByteArrayOutputStream
import scala.language.unsafeNulls

private[meta] class MetricsRouting{

	private val registry = new PrometheusRegistry

	// Heap, GC, threads, class loading, plus process CPU, memory and open file descriptors
	JvmMetrics.builder().register(registry)

	private val writer = PrometheusTextFormatWriter.create()
	private val contentType = ContentType.parse(writer.getContentType()).toOption.get

	def route: Route = (path("metrics") & get & AuthenticationRouting.ensureLocalRequest){
		val output = new ByteArrayOutputStream
		writer.write(output, registry.scrape())
		complete(HttpResponse(entity = HttpEntity(contentType, output.toByteArray)))
	}
}
