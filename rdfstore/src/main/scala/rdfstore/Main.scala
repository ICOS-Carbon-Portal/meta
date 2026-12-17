package se.lu.nateko.cp.meta.rdfstore

import akka.Done
import akka.actor.{ActorSystem, CoordinatedShutdown}
import akka.event.Logging
import akka.http.scaladsl.Http
import akka.http.scaladsl.marshalling.ToResponseMarshaller
import se.lu.nateko.cp.cpauth.core.ConfigLoader.appConfig
import se.lu.nateko.cp.meta.ConfigLoader
import se.lu.nateko.cp.meta.api.SparqlRequest

import scala.concurrent.duration.{Duration, DurationInt}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** Runs the RDF store as a standalone service. */
object Main:

	def main(args: Array[String]): Unit =
		val config = ConfigLoader.default
		given system: ActorSystem = ActorSystem("cpmeta-rdf-store", appConfig)
		val log = Logging.getLogger(system, this)
		given ExecutionContext = system.dispatcher

		val startup = for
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
			route = Route(
				store.repo, store.vanillaSparqlServer, config.sparql, store.derivedMetadata, store.makeReadonlyDumpIndexAndCaches
			)
			//updates from meta only respond once committed, so a timeout would report a large but successful update as failed
			binding <- Http().newServerAt(config.rdfStore.httpBindInterface, config.rdfStore.port)
				.adaptSettings(_.mapTimeouts(_.withRequestTimeout(Duration.Inf)))
				.bind(route)
		yield
			binding.addToCoordinatedShutdown(10.seconds)
			log.info(s"RDF store HTTP listener: $binding")

		startup.failed.foreach: err =>
			log.error(err, "Could not start the RDF store")
			system.terminate()
