package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.marshallers.sprayjson.SprayJsonSupport.*
import akka.http.scaladsl.marshalling.ToResponseMarshaller
import akka.http.scaladsl.model.{StatusCodes, Uri}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.slf4j.LoggerFactory
import se.lu.nateko.cp.doi.Doi
import se.lu.nateko.cp.meta.CpmetaConfig
import se.lu.nateko.cp.meta.api.DerivedMetadataJsonProtocol.given
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.api.{DerivedMetadataRequest, PidFactory, RdfLensesConfig, SparqlQuery}
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.instanceserver.StatementSource
import se.lu.nateko.cp.meta.rdfstore.citation.CitationProvider
import se.lu.nateko.cp.meta.rdfstore.sparql.magic.index.IndexData
import se.lu.nateko.cp.meta.rdfstore.sparql.magic.{CpNotifyingSail, GeoIndexProvider, IndexHandler, StorageSail}
import se.lu.nateko.cp.meta.rdfstore.sparql.{Rdf4jSparqlServer, RepositoryRoute, SparqlRoute}
import se.lu.nateko.cp.meta.services.citation.CitationClient.{CitationCache, DoiCache, readCitCache, readDoiCache}
import se.lu.nateko.cp.meta.services.citation.CitationClientImpl
import se.lu.nateko.cp.meta.services.external.{ExternalObjFetcher, ExternalProviders}

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future, blocking}

/**
 * A running RDF store, serving its SPARQL endpoint over HTTP at `endpoint` (see RdfStoreApi for the paths).
 * Starting the store, and stopping it, is all there is to its API; everything else goes through the endpoint.
 */
final class RdfStore private (val endpoint: Uri, stopStore: () => Unit):
	def stop(): Unit = stopStore()

object RdfStore:
	private val log = LoggerFactory.getLogger(getClass())

	/**
	 * Opens (or freshly initializes) the triple store, restores or builds the SPARQL magic index,
	 * and starts serving the SPARQL endpoint on `config.rdfStorage.endpoint`.
	 * A freshly initialized store has no magic index; it is to be restarted after the initial data has been written.
	 */
	def start(config: CpmetaConfig)(using system: ActorSystem): Future[RdfStore] =
		given ExecutionContext = system.dispatcher
		given EnvriConfigs = config.core.envriConfigs
		val conf = config.rdfStorage

		val recreateIndex: Boolean = conf.recreateAtStartup || conf.recreateCpIndexAtStartup
		if recreateIndex then IndexHandler.dropStorage()
		val indexDataFut: Future[Option[IndexData]] =
			if recreateIndex || conf.disableCpIndex then Future.successful(None)
			else
				log.info("Trying to restore SPARQL magic index...")
				IndexHandler.restore()
					.map: idx =>
						log.info(s"SPARQL magic index restored successfully (${idx.objs.length} objects)")
						IndexHandler.dropStorage()
						Some(idx)
					.recover:
						case err =>
							log.warn(s"Failed to restore SPARQL index (${err.getMessage})")
							None

		for
			(citCache, doiCache) <- readCitCache().zip(readDoiCache())
			(repo, sail, citer) <- Future(blocking(openRepo(config, citCache, doiCache)))
			idxOpt <- indexDataFut
			_ = sail.initSparqlMagicIndex(idxOpt)
			sparqlServer = new Rdf4jSparqlServer(repo, config.sparql)
			route = makeRoute(repo, citer.repo, DerivedMetadataService(citer), sail, sparqlServer, config)
			binding <- Http().newServerAt(conf.endpoint.httpBindInterface, conf.endpoint.port).bind(route)
		yield
			log.info(s"RDF store serves its SPARQL endpoint at ${binding.localAddress}")
			val host = conf.endpoint.httpBindInterface match
				case "0.0.0.0" => "127.0.0.1"
				case iface => iface
			val endpoint = Uri.from(scheme = "http", host = host, port = binding.localAddress.getPort)
			new RdfStore(endpoint, () =>
				try Await.result(binding.unbind(), 10.seconds)
				finally
					sparqlServer.shutdown()
					repo.shutDown()
			)
	end start

	private def openRepo(
		config: CpmetaConfig, citCache: CitationCache, doiCache: DoiCache
	)(using system: ActorSystem, envriConfs: EnvriConfigs): (SailRepository, CpNotifyingSail, CitationProvider) =
		given ExecutionContext = system.dispatcher
		val (isFreshInit, baseSail) = StorageSail.apply(config.rdfStorage)
		val upload = config.dataUploadService
		val citClient = CitationClientImpl(config.citations, citCache, doiCache)
		val citer = new CitationProvider(
			new SailRepository(baseSail),
			citClient,
			config.core,
			RdfLensesConfig.getLenses(config.instanceServers, upload),
			new PidFactory(upload.handle.baseUrl, upload.handle.prefix),
			new ExternalObjFetcher(ExternalProviders(upload.externalProviders))
		)
		val knownDois =
			citer.server.access:
				StatementSource.getStatements(null, citer.metaVocab.hasDoi, null)
					.map(_.getObject.stringValue)
					.toList.distinct.flatMap:
						Doi.parse(_).toOption

		citClient.warmUp(knownDois)

		val idxFactories = if isFreshInit || config.rdfStorage.disableCpIndex then None else
			val indexHandler = IndexHandler(system.scheduler)
			val geoProvider = new GeoIndexProvider(using ExecutionContext.global)
			Some(indexHandler -> geoProvider)

		val sail = CpNotifyingSail(baseSail, idxFactories, citer, DerivedMetadataService(citer))
		val repo = new SailRepository(sail)
		repo.init()
		(repo, sail, citer)
	end openRepo

	private def makeRoute(
		magicRepo: SailRepository,
		vanillaRepo: org.eclipse.rdf4j.repository.Repository,
		derived: DerivedMetadataService,
		sail: CpNotifyingSail,
		sparqlServer: Rdf4jSparqlServer,
		config: CpmetaConfig
	)(using system: ActorSystem): Route =
		given ExecutionContext = system.dispatcher
		given ToResponseMarshaller[SparqlQuery] = sparqlServer.marshaller
		val blockingExe = system.dispatchers.lookup(Rdf4jSparqlServer.QueryDispatcher)

		SparqlRoute(config.sparql) ~
		pathPrefix(RepositoriesPath):
			pathPrefix(MagicRepo)(RepositoryRoute(magicRepo, allowUpdates = true)) ~
			pathPrefix(VanillaRepo)(RepositoryRoute(vanillaRepo, allowUpdates = false))
		~
		pathPrefix(DerivedMetadataPath):
			pathEnd:
				post:
					entity(as[DerivedMetadataRequest]): req =>
						complete(Future(derived.resolve(req.resources))(using blockingExe))
			~
			path(DoiCacheSegment):
				delete:
					parameter("doi"): doi =>
						if derived.dropDoiCache(doi) then complete(StatusCodes.OK)
						else complete(StatusCodes.BadRequest -> s"Invalid DOI: $doi")
		~
		path(AdminPath / ReadonlySegment):
			(post & withoutRequestTimeout):
				entity(as[String]): msg =>
					onSuccess(sail.makeReadonlyDumpIndexAndCaches(msg)): outcome =>
						complete(outcome)
	end makeRoute

end RdfStore
