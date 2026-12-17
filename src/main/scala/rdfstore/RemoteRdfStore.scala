package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpMethods, HttpRequest, HttpResponse}
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.{IRI, ValueFactory}
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.sparql.SPARQLRepository
import se.lu.nateko.cp.meta.rdfstore.DerivedMetadataJsonProtocol.given
import spray.json.*

import java.net.URI
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}

/** The standalone RDF store, reached over HTTP */
final class RemoteRdfStore(config: RdfStoreConfig)(using system: ActorSystem) extends AutoCloseable:
	import RemoteRdfStore.*
	private given ExecutionContext = system.dispatcher

	/** The repository with the SPARQL magic index and derived metadata */
	val repo: Repository = sparqlRepository(config.sparqlEndpoint, SparqlStatsName)

	/** The repository with only the stored statements; read-only */
	val vanillaRepo: Repository = sparqlRepository(config.vanillaSparqlEndpoint, VanillaSparqlStatsName)

	/** Like `vanillaRepo`, for the metaflows (station metadata from the thematic centres). Their state reading makes
	  * bursts of up to millions of requests, which this keeps on a client of their own: counted in separate stats,
	  * and on their own connection pool, so that they do not hold up the other requests to the store.
	  */
	val metaflowRepo: Repository = sparqlRepository(config.vanillaSparqlEndpoint, MetaflowSparqlStatsName)

	val derivedMetadata: DerivedMetadataSource = new DerivedMetadataSource:

		def resolve(resources: Seq[URI]): Future[DerivedMetadataResponse] =
			val payload = DerivedMetadataRequest(resources).toJson.compactPrint
			post(config.derivedMetadataEndpoint, HttpEntity(ContentTypes.`application/json`, payload))
				.map(_.parseJson.convertTo[DerivedMetadataResponse])

		def dropDoiCache(doi: String): Future[Unit] =
			post(config.dropDoiCacheEndpoint(doi), HttpEntity.Empty).map(_ => ())

	/** Switches the RDF store to read-only mode, dumping the SPARQL magic index and citation caches to disk */
	def makeReadonlyDumpIndexAndCaches(message: String): Future[String] =
		post(config.adminEndpoint, HttpEntity(ContentTypes.`text/plain(UTF-8)`, message))

	private def post(endpoint: URI, entity: HttpEntity.Strict): Future[String] =
		Http().singleRequest(HttpRequest(HttpMethods.POST, endpoint.toString, entity = entity)).flatMap(bodyIfOk(endpoint))

	override def close(): Unit =
		try
			repo.shutDown()
			vanillaRepo.shutDown()
			metaflowRepo.shutDown()
		finally
			SparqlClientStats.unregister(SparqlStatsName)
			SparqlClientStats.unregister(VanillaSparqlStatsName)
			SparqlClientStats.unregister(MetaflowSparqlStatsName)

end RemoteRdfStore

object RemoteRdfStore:

	/** Makes IRIs from namespace and local name the way the LMDB and native stores do, by joining them, so that
	  * getLocalName (and hence UriId) of e.g. vocab.getStation is the same as with the store in the same process
	  */
	object StoreLikeValueFactory extends SimpleValueFactory:
		override def createIRI(namespace: String, localName: String): IRI = createIRI(namespace + localName)

	private val SparqlStatsName = "sparql"
	private val VanillaSparqlStatsName = "vanillaSparql"
	private val MetaflowSparqlStatsName = "metaflow"

	private def sparqlRepository(endpoint: URI, statsName: String): Repository =
		val stats = SparqlClientStats()
		val sessionManager = SparqlClientStats.InstrumentedSessionManager(stats)
		val repo = new SPARQLRepository(endpoint.toString, endpoint.toString):
			override def getValueFactory: ValueFactory = StoreLikeValueFactory
			// externally set session managers are not shut down by SPARQLRepository itself
			override protected def shutDownInternal(): Unit =
				try super.shutDownInternal() finally sessionManager.shutDown()
		repo.setHttpClientSessionManager(sessionManager)
		repo.enableQuadMode(true)
		SparqlClientStats.register(statsName, stats)
		repo.init()
		repo

	private def bodyIfOk(endpoint: URI)(response: HttpResponse)(using system: ActorSystem): Future[String] =
		import system.dispatcher
		response.entity.toStrict(30.seconds).flatMap: entity =>
			val body = entity.data.utf8String
			if response.status.isSuccess then Future.successful(body)
			else Future.failed(RuntimeException(s"RDF store request to $endpoint failed with ${response.status}: $body"))

end RemoteRdfStore
