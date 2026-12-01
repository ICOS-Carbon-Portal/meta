package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.marshalling.ToResponseMarshaller
import akka.http.scaladsl.model.StatusCodes
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{Directive0, Route}
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.slf4j.LoggerFactory
import se.lu.nateko.cp.doi.Doi
import se.lu.nateko.cp.meta.CpmetaConfig
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.api.{PidFactory, RdfLensesConfig, SparqlQuery}
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.instanceserver.StatementSource
import se.lu.nateko.cp.meta.rdfstore.citation.CitationProvider
import se.lu.nateko.cp.meta.rdfstore.sparql.magic.index.IndexData
import se.lu.nateko.cp.meta.rdfstore.sparql.magic.{CpNotifyingSail, GeoIndexProvider, IndexHandler, StorageSail}
import se.lu.nateko.cp.meta.rdfstore.sparql.{Rdf4jSparqlServer, RepositoryRoute, SparqlRoute}
import se.lu.nateko.cp.meta.services.citation.CitationClient.{CitationCache, DoiCache, readCitCache, readDoiCache}
import se.lu.nateko.cp.meta.services.citation.CitationClientImpl
import se.lu.nateko.cp.meta.services.external.{ExternalObjFetcher, ExternalProviders}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import scala.concurrent.{ExecutionContext, Future, blocking}

/**
 * A running RDF store, whose HTTP API (see RdfStoreApi for the paths) is to be served by the embedding application.
 * Starting the store, and stopping it, is all there is to its API; everything else goes through its routes.
 *
 * `publicRoute` is the public SPARQL endpoint, with per-client quotas and response caching.
 * `privateRoute` gives unrestricted read/write access to the store, and must not be reachable by the public.
 * It only serves requests carrying the store's secret in the `SecretCookie` cookie (see RdfStoreApi), and rejects all others.
 */
final class RdfStore private (val publicRoute: Route, val privateRoute: Route, stopStore: () => Unit):
	def route: Route = publicRoute ~ privateRoute
	def stop(): Unit = stopStore()

object RdfStore:
	private val log = LoggerFactory.getLogger(getClass())

	/**
	 * Opens (or freshly initializes) the triple store, restores or builds the SPARQL magic index,
	 * and makes the routes of the store's HTTP API, with `secret` guarding the private ones.
	 * A freshly initialized store has no magic index; it is to be restarted after the initial data has been written.
	 */
	def start(config: CpmetaConfig, secret: String)(using system: ActorSystem): Future[RdfStore] =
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
		yield
			val sparqlServer = new Rdf4jSparqlServer(repo, config.sparql)
			given ToResponseMarshaller[SparqlQuery] = sparqlServer.marshaller
			new RdfStore(
				SparqlRoute(config.sparql),
				requireSecret(secret)(makePrivateRoute(repo, citer, sail)),
				() =>
					try sparqlServer.shutdown()
					finally repo.shutDown()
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

		val sail = CpNotifyingSail(baseSail.fork(), idxFactories, citer)
		val repo = new SailRepository(sail)
		repo.init()
		(repo, sail, citer)
	end openRepo

	private def requireSecret(secret: String): Directive0 =
		val expected = secret.getBytes(UTF_8)
		optionalCookie(SecretCookie).require:
			_.exists(cookie => MessageDigest.isEqual(cookie.value.getBytes(UTF_8), expected))

	private def makePrivateRoute(
		magicRepo: SailRepository,
		citer: CitationProvider,
		sail: CpNotifyingSail
	)(using system: ActorSystem): Route =
		given ExecutionContext = system.dispatcher

		pathPrefix(RepositoriesPath):
			pathPrefix(MagicRepo)(RepositoryRoute(magicRepo, allowUpdates = true)) ~
			pathPrefix(VanillaRepo)(RepositoryRoute(citer.repo, allowUpdates = false))
		~
		path(AdminPath / DoiCacheSegment):
			delete:
				parameter("doi"): doi =>
					Doi.parse(doi).toOption match
						case Some(parsed) =>
							citer.doiCiter.dropCache(parsed)
							complete(StatusCodes.OK)
						case None => complete(StatusCodes.BadRequest -> s"Invalid DOI: $doi")
		~
		path(AdminPath / ReadonlySegment):
			(post & withoutRequestTimeout):
				entity(as[String]): msg =>
					onSuccess(sail.makeReadonlyDumpIndexAndCaches(msg)): outcome =>
						complete(outcome)
	end makePrivateRoute

end RdfStore
