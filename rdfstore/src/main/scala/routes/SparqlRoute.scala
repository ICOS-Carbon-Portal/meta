package se.lu.nateko.cp.meta.routes

import scala.language.unsafeNulls

import se.lu.nateko.cp.meta.rdfstore.Quota
import se.lu.nateko.cp.meta.api.SparqlRequest

import akka.NotUsed
import akka.actor.ActorSystem
import akka.http.caching.LfuCache
import akka.http.scaladsl.marshalling.ToResponseMarshaller
import akka.http.scaladsl.model.*
import akka.http.scaladsl.model.HttpEntity.Strict
import akka.http.scaladsl.model.headers.*
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.RouteResult.{Complete, Rejected}
import akka.http.scaladsl.server.directives.CachingDirectives.*
import akka.http.scaladsl.server.{Directive, Directive0, Directive1, ExceptionHandler, RejectionHandler, RequestContext, Route, RouteResult}
import akka.stream.scaladsl.{Broadcast, Flow, GraphDSL, Keep, Sink, SinkQueueWithCancel, Source}
import akka.stream.{Attributes, FlowShape, Inlet, Materializer, Outlet, SinkShape}
import akka.stream.stage.{GraphStage, GraphStageLogic, InHandler, OutHandler}
import akka.util.{ByteString, ByteStringBuilder}
import se.lu.nateko.cp.meta.SparqlServerConfig
import se.lu.nateko.cp.meta.core.crypto.Sha256Sum
import se.lu.nateko.cp.meta.utils.getStackTrace

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Random

object SparqlRoute:

	val X_Cache_Status = "X-Cache-Status"

	val entityStrictifyTimeout: FiniteDuration = 10.seconds

	private val getClientIp: Directive1[String] = optionalHeaderValueByName(`X-Forwarded-For`.name).flatMap:
		case Some(ip) if ip.trim.nonEmpty => provide(ip)
		case _ => complete(StatusCodes.BadRequest -> "Public SPARQL requests must pass through the trusted reverse proxy.")

	private val withPermissiveCorsHeader: Directive0 = optionalHeaderValueByType(Origin).tflatMap{
		case Tuple1(Some(orHeader)) =>
			val headers = orHeader.origins.map(`Access-Control-Allow-Origin`.apply)
			respondWithHeaders(headers)
		case Tuple1(None) => respondWithHeaders(`Access-Control-Allow-Origin`.*)
	}

	private val exceptionHandler = ExceptionHandler{
		case err => complete(
			StatusCodes.InternalServerError -> (err.getMessage + "\n" + getStackTrace(err))
		)
	}

	def apply(conf: SparqlServerConfig)(using marsh: ToResponseMarshaller[SparqlRequest], system: ActorSystem): Route =

		val makeResponse: String => Route = query =>
			handleExceptions(exceptionHandler):
				handleRejections(RejectionHandler.default):
					getClientIp: ip =>
						ensureNoEmptyOkResponseDueToTimeout:
							complete(SparqlRequest(query, Quota.PerClient(ip)))

		val badRequestResponse: Route =
			complete(StatusCodes.BadRequest -> (
				"Expected a SPARQL query provided as 'query' URL parameter.\n" +
				"Alternatively, the query can be HTTP POSTed as 'query' Form field or as a plain text payload\n" +
				"See the specification at https://www.w3.org/TR/sparql11-protocol/#query-operation\n" +
				"Human users may want to use the Web app at https://meta.icos-cp.eu/sparqlclient/"
			))

		val plainRoute =
			get{
				parameter("query")(makeResponse) ~
				badRequestResponse
			} ~
			post{
				toStrictEntity(entityStrictifyTimeout){
					formField("query")(makeResponse) ~
					entity(as[String])(makeResponse) ~
					badRequestResponse
				}
			}

		val spCache = SparqlCache(conf.maxCacheableQuerySize)
		val bypass = respondWithHeader(RawHeader(X_Cache_Status, "BYPASS")){plainRoute}

		def cacheStatus(key: Sha256Sum): Directive[Tuple2[String, Boolean]] = cachingProhibited
			.tmap(_ => ("BYPASS", true))
			.or:
				val msg = if(spCache.contains(key)) "HIT" else "MISS"
				tprovide((msg, false))

		path("sparql"):
				withPermissiveCorsHeader:
					options:
						respondWithHeaders(
							`Access-Control-Allow-Methods`(HttpMethods.GET, HttpMethods.POST),
							`Access-Control-Allow-Headers`(`Content-Type`.name, `Cache-Control`.name)
						)(complete(StatusCodes.OK))
					~
					extractRequestContext: ctxt =>
						//system.log.info(s"Got a SPARQL request with entity ${ctxt.request.entity}")
						spCache.makeKey(ctxt).fold(bypass): key =>
							cacheStatus(key): (cacheStatusMessage, cacheProhibited) =>
								respondWithHeader(RawHeader(X_Cache_Status, cacheStatusMessage)): _ =>
									if cacheProhibited
									then spCache.put(key, plainRoute(ctxt))
									else spCache.apply(key, () => plainRoute(ctxt))
	end apply

	private val ensureNoEmptyOkResponseDueToTimeout: Directive0 = extractRequestContext.flatMap{ctxt =>
		import ctxt.{executionContext, materializer}

		mapRouteResultWith{
			case rejected: Rejected =>
				Future.successful(rejected)
			case Complete(resp) =>
				handleSparqlFailures(resp).map(Complete.apply)
		}
	}

	def handleSparqlFailures(resp: HttpResponse)(
			using mat: Materializer, exe: ExecutionContext
	): Future[HttpResponse] =
		val peekN = 4
		val (headFut, tailQueue) = resp.entity.dataBytes.toMat(sparqlPeekSink(peekN))(Keep.right).run()

		headFut
			.map: head =>
				val data = if head.size < peekN then {
					// Sink.queue keeps its terminal signal until pulled or cancelled.
					tailQueue.cancel()
					Source(head)
				} else Source(head).concat(
					Source.unfoldResourceAsync(
						() =>
							Future.successful(tailQueue),
						_.pull(),
						q =>
							q.cancel()
							Future.successful(akka.Done)
					)
				).recover{
					case err =>
						ByteString.apply("\n" + err.getMessage + "\n" + getStackTrace(err), StandardCharsets.UTF_8)
				}
				resp.withEntity(HttpEntity(resp.entity.contentType, data))
			.recover:
				case _: CancellationException =>
					tailQueue.cancel()
					HttpResponse(StatusCodes.BadRequest, entity = "SPARQL execution timeout")
				case err: Throwable =>
					tailQueue.cancel()
					HttpResponse(StatusCodes.InternalServerError, entity = err.getMessage + "\n" + getStackTrace(err))


	private def sparqlPeekSink(n: Int): Sink[ByteString, (Future[Seq[ByteString]], SinkQueueWithCancel[ByteString])] =
		val peek = Flow[ByteString].take(n).toMat(Sink.seq)(Keep.right)
		val tail = Flow[ByteString].drop(n).toMat(Sink.queue())(Keep.right)
		Sink.fromGraph(GraphDSL.createGraph(peek, tail)(Keep.both){implicit b => (s1, s2) =>
			import GraphDSL.Implicits._
			val fork = b.add(Broadcast[ByteString](2, eagerCancel = false))
			fork.out(0) ~> s1
			fork.out(1) ~> s2
			SinkShape(fork.in)
		})

end SparqlRoute

private[routes] class SparqlCache(maxCacheableQuerySize: Int)(using system: ActorSystem):
	import system.dispatcher
	private val inner = LfuCache.apply[Sha256Sum, RouteResult]

	def apply(key: Sha256Sum, genValue: () => Future[RouteResult]): Future[RouteResult] =
		inner.get(key).getOrElse(genValue().map(makeCached(key)))

	def put(key: Sha256Sum, mayBeValue: Future[RouteResult]): Future[RouteResult] =
		mayBeValue.map(makeCached(key))

	def contains(key: Sha256Sum) = inner.keys.contains(key)

	def makeKey(reqCtxt: RequestContext): Option[Sha256Sum] = Some(reqCtxt).filter(shouldCache).map: reqCtxt =>
		val req = reqCtxt.request
		val accept = req.header[Accept].map(_.mediaRanges.map(_.value)).fold("")(_.sorted.mkString)
		val query = req.uri.rawQueryString.getOrElse("")
		val payload = req.entity match
			case Strict(_, data) => data
			//randomize cache key to prevent caching in other cases
			case _ => ByteString(Random.nextBytes(32))

		val digest = MessageDigest.getInstance("SHA-256")
		digest.update(accept.getBytes())
		digest.update(query.getBytes())
		payload.asByteBuffers.foreach(digest.update)
		Sha256Sum(digest.digest())

	private def shouldCache(ctxt: RequestContext): Boolean =
		val meth = ctxt.request.method
		meth == HttpMethods.GET || meth == HttpMethods.POST


	private def makeCached(key: Sha256Sum)(rr: RouteResult)(using ExecutionContext): RouteResult = rr match

		case _: Rejected => rr

		case Complete(response) =>

			def completeResult(ent: ResponseEntity): RouteResult =
				// Access-Control-Allow-Origin is specific for the web app that makes the query, so should not be cached
				Complete(response.withEntity(ent).mapHeaders(_.filterNot(_.name == `Access-Control-Allow-Origin`.name)))

			import response.status
			val shouldBeCached = status.isSuccess() && status != StatusCodes.NoContent

			if !shouldBeCached then rr else
				val cacheingEntity = response.entity match
					case se: Strict => se
					case ent =>
						val cacheingPayload = ent.dataBytes.via:
							cacheUpdatingFlow: cache =>
								val entity = HttpEntity.Strict(ent.contentType, cache)
								val rRes = completeResult(entity)
								inner.put(key, Future.successful(rRes))

						HttpEntity.CloseDelimited(ent.contentType, cacheingPayload)

				val cachedRr = completeResult(cacheingEntity)

				cacheingEntity match
					case _: Strict => inner.put(key, Future.successful(cachedRr))
					case _ =>

				cachedRr
	end makeCached

	private def cacheUpdatingFlow(callback: ByteString => Unit): Flow[ByteString, ByteString, NotUsed] =
		Flow.fromGraph(new GraphStage[FlowShape[ByteString, ByteString]]:
			private val in = Inlet[ByteString]("SparqlCache.in")
			private val out = Outlet[ByteString]("SparqlCache.out")
			override val shape = FlowShape(in, out)

			override def createLogic(attributes: Attributes): GraphStageLogic =
				new GraphStageLogic(shape) with InHandler with OutHandler:
					// None once the response has grown too large to be cached
					private var cache: Option[ByteStringBuilder] = Some(ByteString.newBuilder)

					override def onPull(): Unit = pull(in)

					override def onPush(): Unit =
						val chunk = grab(in)
						cache.foreach: bytes =>
							if bytes.length + chunk.length > maxCacheableQuerySize then cache = None
							else bytes.append(chunk)
						push(out, chunk)

					// Not called on downstream cancellation or upstream failure,
					// so only complete responses get cached
					override def onUpstreamFinish(): Unit =
						cache.foreach(bytes => callback(bytes.result()))
						completeStage()

					setHandlers(in, out, this)
		)

end SparqlCache
