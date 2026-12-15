package se.lu.nateko.cp.meta.routes

import akka.NotUsed
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.model.{AttributeKey, HttpEntity, HttpMethods, HttpRequest, HttpResponse, Uri}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{Directive0, Directive1, Route}
import akka.stream.scaladsl.Flow
import akka.util.ByteString
import org.slf4j.{Logger, LoggerFactory}
import se.lu.nateko.cp.meta.utils.RequestIdLogging

import java.util.concurrent.ThreadLocalRandom
import scala.concurrent.ExecutionContext
import scala.language.unsafeNulls
import scala.util.Try

/** Assigns request ids to POST /upload and GET/POST /sparql requests, returns them in the
  * X-Request-ID response header and logs the completion of such requests with the id
  * in the logging MDC (under [[RequestIdMdcKey]]).
  * The inner route gets the id as a request attribute (see [[requestId]]), and a request context
  * logger (`extractLog`) whose events carry the id in their MDC. */
private[meta] object RequestLogging{
	val RequestIdHeader = "X-Request-ID"
	val RequestIdMdcKey = RequestIdLogging.MdcKey

	private val RequestIdAttr = AttributeKey[String]("requestId")

	/** The id of the current request, if it is one of those that get one */
	val requestId: Directive1[Option[String]] = extractRequest.map(_.attribute(RequestIdAttr))

	// Plain SLF4J rather than Akka's LoggingAdapter: the latter logs asynchronously from its
	// logger actor, so the caller's SLF4J MDC would not be seen by the appenders
	val log: Logger = LoggerFactory.getLogger(getClass.getName.stripSuffix("$"))

	private val uploadPath = Uri.Path("/upload")
	private val sparqlPath = Uri.Path("/sparql")

	def apply(inner: Route): Route = {
		// Log the HTTP response after the exception and rejection handlers have run.
		val sealedRoute = Route.seal(inner)
		extractRequest: request =>
			val path = request.uri.path
			val method = request.method
			if(method == HttpMethods.POST && path == uploadPath)
				val requestId = requestIdOf(request)
				val started = System.nanoTime()
				mapResponse{ response =>
					val status = response.status.intValue
					logInfo(requestId)(s"Metadata upload request completed with status $status in ${secondsSince(started)} s")
					response.addHeader(RawHeader(RequestIdHeader, requestId))
				}(withRequestId(requestId)(sealedRoute))
			else if(path == sparqlPath && (method == HttpMethods.GET || method == HttpMethods.POST))
				val requestId = requestIdOf(request)
				val params = queryParamsForLog(request.uri)
				val started = System.nanoTime()
				mapResponse{ response =>
					val status = response.status.intValue
					onEntityEnd(response.addHeader(RawHeader(RequestIdHeader, requestId))){ () =>
						logInfo(requestId)(s"SPARQL request completed with status $status in ${secondsSince(started)} s$params")
					}
				}(withRequestId(requestId)(sealedRoute))
			else inner
	}

	/** Hands the request id to the inner route, as a request attribute and in the MDC of its request context logger */
	private def withRequestId(requestId: String): Directive0 = extractActorSystem.flatMap: system =>
		// same logger name and source as the default request context logger (the actor system's one)
		val log = RequestIdLogging.akkaLog(system, s"${system.getClass.getName}(${system.name})", system.getClass, requestId)
		mapRequestContext: ctx =>
			ctx.withLog(log).withRequest(ctx.request.addAttribute(RequestIdAttr, requestId))

	/** Logs with the request id in the MDC. MDC is thread-local, and this may run on any thread
	  * (stream termination callbacks included), so the entry is set and removed around the call. */
	private def logInfo(requestId: String)(msg: => String): Unit =
		if log.isInfoEnabled then RequestIdLogging.withMdc(Some(requestId))(log.info(msg))

	// Incoming ids end up in logs and response headers, so only accept tame ones
	private val ValidRequestId = "[A-Za-z0-9._-]{1,64}".r

	def requestIdOf(request: HttpRequest): String = request.headers
		.collectFirst{ case h if h.is("x-request-id") && ValidRequestId.matches(h.value) => h.value }
		.getOrElse(newRequestId())

	/** Query parameters (the SPARQL query itself for GET requests) as a log line suffix, empty if there are none.
	  * Values are decoded for readability, with whitespace (line breaks included) replaced by spaces to keep queries
	  * on one log line, and other non-whitelisted characters dropped. Their length is bounded by akka.http.parsing.max-uri-length. */
	def queryParamsForLog(uri: Uri): String = uri.rawQueryString match
		case None => ""
		case Some(raw) =>
			val rendered = Try(uri.query()).toOption match
				case Some(query) => query.map((k, v) => s"${escapeForLog(k)}=\"${escapeForLog(v)}\"").mkString(", ")
				// not expected, as akka-http validates the URI when parsing the request; this runs outside the sealed route, so must not throw
				case None => escapeForLog(raw)
			s"; query parameters: $rendered"

	/** Keeps only whitelisted characters, escaping `\` and `"` so that values can be quoted unambiguously,
	  * and turning whitespace (line breaks, tabs, ...) into spaces so that tokens are not glued together */
	private def escapeForLog(s: String): String = s.flatMap{
		case c @ ('\\' | '"') => s"\\$c"
		case c if isSafeForLog(c) => c.toString
		case c if Character.isWhitespace(c) => " "
		case _ => ""
	}

	// Printable ASCII and letters/digits of any script. Everything else (controls, bidi and other
	// format characters, symbols, surrogates of supplementary characters, ...) is dropped
	private def isSafeForLog(c: Char): Boolean =
		(c >= ' ' && c <= '~') || Character.isLetterOrDigit(c)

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
