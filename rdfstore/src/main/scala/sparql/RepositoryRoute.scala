package se.lu.nateko.cp.meta.rdfstore.sparql

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.model.{ContentType, HttpCharsets, HttpEntity, HttpMethods, HttpResponse, MediaType, MediaTypes, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{Directive1, Route}
import akka.util.ByteString
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.query.impl.SimpleDataset
import org.eclipse.rdf4j.query.parser.sparql.SPARQLParser
import org.eclipse.rdf4j.query.parser.{ParsedBooleanQuery, ParsedGraphQuery, ParsedTupleQuery}
import org.eclipse.rdf4j.query.resultio.sparqljson.{SPARQLBooleanJSONWriterFactory, SPARQLResultsJSONWriterFactory}
import org.eclipse.rdf4j.query.{Dataset, MalformedQueryException, Query}
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.rio.ntriples.NTriplesWriterFactory
import se.lu.nateko.cp.meta.api.RdfStoreApi.{QuerySegment, UpdateSegment}

import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Using}

import QueryEvaluator.{GraphQueryEvaluator, TupleQueryEvaluator}

/**
 * SPARQL 1.1 protocol endpoints for repository access over HTTP (as by rdf4j's SPARQLRepository).
 * Unlike the public SPARQL endpoint, there are no quotas, timeouts or caching. The response formats are fixed:
 * SPARQL JSON results for SELECT and ASK queries, N-Triples for CONSTRUCT and DESCRIBE.
 */
private[rdfstore] object RepositoryRoute:

	private val ntriples = ContentType(MediaType.applicationWithFixedCharset("n-triples", HttpCharsets.`UTF-8`, "nt"))
	private val tupleEvaluator = TupleQueryEvaluator(SPARQLResultsJSONWriterFactory())
	private val graphEvaluator = GraphQueryEvaluator(NTriplesWriterFactory())

	def apply(repo: Repository, allowUpdates: Boolean)(using system: ActorSystem): Route =
		given ExecutionContext = system.dispatcher
		val blockingExe = system.dispatchers.lookup(Rdf4jSparqlServer.QueryDispatcher)

		(withoutRequestTimeout & withoutSizeLimit):
			path(QuerySegment):
				(get | post):
					protocolParams: params =>
						params.get("query").flatMap(_.headOption).fold(missingParam("query")): query =>
							queryRoute(repo, query, dataset(params), blockingExe)
			~
			path(UpdateSegment):
				if !allowUpdates then complete(StatusCodes.MethodNotAllowed -> "This repository is read-only")
				else post:
					protocolParams: params =>
						params.get("update").flatMap(_.headOption).fold(missingParam("update")): update =>
							val done = Future(runUpdate(repo, update))(using blockingExe)
							onComplete(done):
								case Success(_) => complete(StatusCodes.NoContent)
								case Failure(err: MalformedQueryException) => complete(StatusCodes.BadRequest -> err.getMessage)
								case Failure(err) =>
									system.log.error(err, "SPARQL update failed")
									complete(StatusCodes.InternalServerError -> err.getMessage)
	end apply

	private def queryRoute(repo: Repository, query: String, dataset: Option[Dataset], blockingExe: ExecutionContext)(
		using system: ActorSystem, exe: ExecutionContext
	): Route =
		val parsed =
			try Right(new SPARQLParser().parseQuery(query, null))
			catch case err: MalformedQueryException => Left(err.getMessage)

		def streamed[Q <: Query](evaluator: QueryEvaluator[Q], contentType: ContentType): Route =
			val bytes = evaluator.source(() => repo.getConnection(), query, Rdf4jSparqlServer.QueryDispatcher, () => (), dataset)
			complete(SparqlRoute.handleSparqlFailures(HttpResponse(entity = HttpEntity(contentType, bytes))))

		parsed match
			case Left(msg) => complete(StatusCodes.BadRequest -> msg)
			case Right(_: ParsedTupleQuery) => streamed(tupleEvaluator, Rdf4jSparqlServer.jsonSparql)
			case Right(_: ParsedGraphQuery) => streamed(graphEvaluator, ntriples)
			case Right(_: ParsedBooleanQuery) =>
				val result = Future(askQuery(repo, query, dataset))(using blockingExe)
				onComplete(result):
					case Success(bytes) => complete(HttpEntity(Rdf4jSparqlServer.jsonSparql, bytes))
					case Failure(err) => complete(StatusCodes.InternalServerError -> err.getMessage)
			case Right(_) => complete(StatusCodes.NotImplemented -> "Unsupported query")
	end queryRoute

	private def askQuery(repo: Repository, query: String, dataset: Option[Dataset]): ByteString =
		val answer = Using.resource(repo.getConnection()): conn =>
			val q = conn.prepareBooleanQuery(query)
			dataset.foreach(q.setDataset)
			q.evaluate()
		val os = ByteArrayOutputStream()
		SPARQLBooleanJSONWriterFactory().getWriter(os).handleBoolean(answer)
		ByteString(os.toByteArray)

	private def runUpdate(repo: Repository, update: String): Unit =
		Using.resource(repo.getConnection()): conn =>
			val upd = conn.prepareUpdate(update)
			conn.begin()
			try
				upd.execute()
				conn.commit()
			catch case err: Throwable =>
				if conn.isActive then conn.rollback()
				throw err

	/** The default and named graphs given as protocol parameters, overriding those of the query */
	private def dataset(params: Map[String, Seq[String]]): Option[Dataset] =
		val defaultGraphs = params.getOrElse("default-graph-uri", Nil)
		val namedGraphs = params.getOrElse("named-graph-uri", Nil)
		if defaultGraphs.isEmpty && namedGraphs.isEmpty then None else
			val ds = SimpleDataset()
			val f = SimpleValueFactory.getInstance()
			defaultGraphs.foreach(g => ds.addDefaultGraph(f.createIRI(g)))
			namedGraphs.foreach(g => ds.addNamedGraph(f.createIRI(g)))
			Some(ds)

	/** The parameters from both the URL and the payload (form-encoded, or a plain SPARQL query or update) */
	private val protocolParams: Directive1[Map[String, Seq[String]]] =
		(extractRequest & entity(as[String])).tmap: (req, body) =>
			val urlParams = req.uri.query().toSeq
			val bodyParams: Seq[(String, String)] =
				if req.method != HttpMethods.POST then Nil
				else req.entity.contentType.mediaType match
					case MediaTypes.`application/x-www-form-urlencoded` => parseForm(body)
					case mt if mt.value == "application/sparql-query" => Seq("query" -> body)
					case mt if mt.value == "application/sparql-update" => Seq("update" -> body)
					case _ => Nil
			val params: Map[String, Seq[String]] = (urlParams ++ bodyParams).groupMap(_._1)(_._2)
			params

	private def parseForm(body: String): Seq[(String, String)] =
		body.split('&').toSeq.filter(_.nonEmpty).map: pair =>
			val (name, value) = pair.span(_ != '=')
			URLDecoder.decode(name, UTF_8) -> URLDecoder.decode(value.drop(1), UTF_8)

	private def missingParam(name: String): Route =
		complete(StatusCodes.BadRequest -> s"Expected SPARQL protocol parameter '$name'")

end RepositoryRoute
