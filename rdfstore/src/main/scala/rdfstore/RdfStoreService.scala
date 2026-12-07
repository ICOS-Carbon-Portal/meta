package se.lu.nateko.cp.meta.rdfstore

import akka.Done
import akka.actor.{ActorSystem, CoordinatedShutdown}
import akka.event.Logging
import akka.http.scaladsl.marshalling.ToResponseMarshaller
import akka.http.scaladsl.server.Directives.withoutRequestTimeout
import akka.http.scaladsl.server.Route as AkkaRoute
import se.lu.nateko.cp.meta.CpmetaConfig
import se.lu.nateko.cp.meta.api.SparqlRequest

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** Runs the RDF store as part of the meta service, which reaches it over HTTP through the returned routes */
object RdfStoreService:

	/** Starts the RDF store, to be closed on actor system shutdown, and completes with its HTTP routes once the
	  * SPARQL magic index is initialized
	  */
	def start(config: CpmetaConfig)(using system: ActorSystem): Future[AkkaRoute] =
		val log = Logging.getLogger(system, this)
		given ExecutionContext = system.dispatcher

		for
			store <- RdfStore.start(config)
			_ = CoordinatedShutdown(system).addTask(CoordinatedShutdown.PhaseServiceStop, "close-rdf-store"): () =>
				Future.fromTry(Try:
					store.close()
					log.info("RDF store has been shut down")
					Done
				)
			_ = if store.isFreshInit then store.makeReadonly("This was a fresh RDF store initialization, running in " +
				"readonly mode; restart the server for proper operation")
			_ <- store.initSparqlMagicIndex()
		yield
			given ToResponseMarshaller[SparqlRequest] = store.sparqlServer.marshaller
			//updates from meta only respond once committed, so a timeout would report a large but successful update as failed
			withoutRequestTimeout:
				Route(
					store.repo, store.vanillaSparqlServer, config.sparql, store.derivedMetadata, store.makeReadonlyDumpIndexAndCaches
				)
