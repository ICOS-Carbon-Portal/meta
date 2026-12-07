package se.lu.nateko.cp.meta.rdfstore

import akka.Done
import akka.actor.{ActorSystem, CoordinatedShutdown}
import akka.event.Logging
import akka.http.scaladsl.Http
import akka.http.scaladsl.marshalling.ToResponseMarshaller
import akka.http.scaladsl.server.Route as AkkaRoute
import se.lu.nateko.cp.meta.CpmetaConfig
import se.lu.nateko.cp.meta.api.SparqlRequest
import se.lu.nateko.cp.meta.routes.SparqlRoute

import scala.concurrent.duration.{Duration, DurationInt}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** Runs the RDF store as part of the meta service */
object RdfStoreService:

	/** Starts the RDF store, serving the internal endpoints used by meta on the configured rdfStore address,
	  * and completes with the public SPARQL route once the SPARQL magic index is initialized.
	  * The RDF store is closed on actor system shutdown.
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
			given ToResponseMarshaller[SparqlRequest] = store.sparqlServer.marshaller
			internalRoute = Route(
				store.repo, store.vanillaSparqlServer, store.derivedMetadata, store.makeReadonlyDumpIndexAndCaches
			)
			//updates from meta only respond once committed, so a timeout would report a large but successful update as failed
			binding <- Http().newServerAt(config.rdfStore.httpBindInterface, config.rdfStore.port)
				.adaptSettings(_.mapTimeouts(_.withRequestTimeout(Duration.Inf)))
				.bind(internalRoute)
		yield
			binding.addToCoordinatedShutdown(10.seconds)
			log.info(s"RDF store internal endpoints: $binding")
			SparqlRoute(config.sparql)
