package se.lu.nateko.cp.meta.routes

import akka.NotUsed
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.model.{HttpEntity, HttpMethods, HttpRequest, HttpResponse, Uri}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import akka.stream.scaladsl.Flow
import akka.util.ByteString

import java.util.concurrent.ThreadLocalRandom
import scala.concurrent.ExecutionContext
import scala.language.unsafeNulls
import scala.util.Try

/** Assigns request ids to POST /upload and GET/POST /sparql requests, returns them in the
  * X-Request-ID response header and logs the completion of such requests under their id. */
private[meta] object RequestLogging{
	val RequestIdHeader = "X-Request-ID"

	private val uploadPath = Uri.Path("/upload")
	private val sparqlPath = Uri.Path("/sparql")

	def apply(inner: Route): Route = {
		// Log the HTTP response after the exception and rejection handlers have run.
		val sealedRoute = Route.seal(inner)
		extractRequest: request =>
			val path = request.uri.path
			val method = request.method
			if(method == HttpMethods.POST && path == uploadPath) extractLog: log =>
				val requestId = requestIdOf(request)
				val started = System.nanoTime()
				mapResponse{ response =>
					val status = response.status.intValue.toString
					log.info(s"Metadata upload request $requestId completed with status $status in ${secondsSince(started)} s")
					response.addHeader(RawHeader(RequestIdHeader, requestId))
				}(sealedRoute)
			else if(path == sparqlPath && (method == HttpMethods.GET || method == HttpMethods.POST)) extractLog: log =>
				val requestId = requestIdOf(request)
				val params = queryParamsForLog(request.uri)
				val started = System.nanoTime()
				mapResponse{ response =>
					val status = response.status.intValue.toString
					onEntityEnd(response.addHeader(RawHeader(RequestIdHeader, requestId))){ () =>
						log.info(s"SPARQL request $requestId completed with status $status in ${secondsSince(started)} s$params")
					}
				}(sealedRoute)
			else inner
	}

	// Incoming ids end up in logs and response headers, so only accept tame ones
	private val ValidRequestId = "[A-Za-z0-9._-]{1,64}".r

	def requestIdOf(request: HttpRequest): String = request.headers
		.collectFirst{ case h if h.is("x-request-id") && ValidRequestId.matches(h.value) => h.value }
		.getOrElse(newRequestId())

	/** Query parameters (the SPARQL query itself for GET requests) as a log line suffix, empty if there are none.
	  * Values are decoded for readability, with control characters escaped to keep multi-line queries on one log line.
	  * Their length is bounded by akka.http.parsing.max-uri-length. */
	def queryParamsForLog(uri: Uri): String = uri.rawQueryString match
		case None => ""
		case Some(raw) =>
			val rendered = Try(uri.query()).toOption match
				case Some(query) => query.map((k, v) => s"${escapeForLog(k)}=\"${escapeForLog(v)}\"").mkString(", ")
				// not expected, as akka-http validates the URI when parsing the request; this runs outside the sealed route, so must not throw
				case None => escapeForLog(raw)
			s"; query parameters: $rendered"

	private def escapeForLog(s: String): String = {
		val sb = new java.lang.StringBuilder(s.length)
		s.foreach{
			case '\\' => sb.append("\\\\")
			case '"' => sb.append("\\\"")
			case '\n' => sb.append("\\n")
			case '\r' => sb.append("\\r")
			case '\t' => sb.append("\\t")
			case c if Character.isISOControl(c) => sb.append(f"\\u${c.toInt}%04x")
			case c => sb.append(c)
		}
		sb.toString
	}

	private val IdChars = 12
	private val IdSpace = BigInt(36).pow(IdChars).toLong // 36^12 ≈ 4.7e18, fits in a Long

	// Short and lowercase alphanumeric; ids only need to be unique within log retention (~62 random bits).
	// ThreadLocalRandom avoids the SecureRandom cost and contention of UUID.randomUUID
	def newRequestId(): String = {
		val digits = java.lang.Long.toString(ThreadLocalRandom.current().nextLong(IdSpace), 36)
		"meta-" + "0".repeat(IdChars - digits.length) + digits
	}

	def secondsSince(nanoTime: Long): Double = (System.nanoTime() - nanoTime) / 1e9

	/** Runs `callback` once the response body has been fully streamed, failed or been cancelled.
	  * SPARQL results are streamed, so the time to the response headers says little about the query cost.
	  * Note: if the body stream is never materialized (client gone before the response was sent),
	  * the callback is not invoked. */
	def onEntityEnd(response: HttpResponse)(callback: () => Unit): HttpResponse = {
		val watcher = Flow[ByteString].watchTermination(){ (_, done) =>
			done.onComplete(_ => callback())(ExecutionContext.parasitic)
			NotUsed
		}
		response.entity match{
			case _: HttpEntity.Strict =>
				callback()
				response
			case entity: HttpEntity.Default =>
				// keep Content-Length rather than turning the entity into a chunked one
				response.withEntity(entity.transformDataBytes(entity.contentLength, watcher))
			case entity =>
				response.withEntity(entity.transformDataBytes(watcher))
		}
	}
}
