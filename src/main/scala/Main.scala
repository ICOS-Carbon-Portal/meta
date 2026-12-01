package se.lu.nateko.cp.meta

import akka.actor.ActorSystem
import akka.event.Logging
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.Uri
import akka.http.scaladsl.server.Route
import akka.stream.Materializer
import io.sentry.Sentry
import se.lu.nateko.cp.cpauth.core.ConfigLoader.appConfig
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.metaflow.MetaFlow
import se.lu.nateko.cp.meta.rdfstore.RdfStore
import se.lu.nateko.cp.meta.routes.MainRoute
import se.lu.nateko.cp.meta.services.RdfStoreClient
import se.lu.nateko.cp.meta.services.citation.CitationClient.{readCitCache, readDoiCache}

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future, Promise}

object Main extends App with CpmetaJsonProtocol{

	given system: ActorSystem = ActorSystem("cpmeta", config = appConfig)
	private val log = Logging.getLogger(system, this)
	private given ExecutionContext = system.dispatcher

	val config: CpmetaConfig = ConfigLoader.default
	initSentry(config)
	given EnvriConfigs = config.core.envriConfigs
	val metaFactory = new MetaDbFactory

	// the RDF store is served by meta's own HTTP server, which meta itself uses as the store's endpoint
	private val metaRoute = Promise[Route]()

	val startup = for(
		store <- RdfStore.start(config);
		binding <- Http().newServerAt(config.httpBindInterface, config.port).bind(MainRoute.withRdfStore(store, metaRoute.future));
		(citCache, doiCache) <- readCitCache().zip(readDoiCache());
		db <- metaFactory(citCache, doiCache, config, RdfStoreClient(localEndpoint(binding)));
		metaflow <- Future.fromTry(MetaFlow.initiate(db, config));
		_ = metaRoute.success(MainRoute(db, metaflow, config))
	) yield {
		sys.addShutdownHook {
			metaflow.cancel()
			try {
				Await.result(binding.unbind(), 10.seconds)
			} finally {
				try db.close()
				finally store.stop()
				Sentry.close()
				println("Metadata db has been shut down")
			}

			println("meta service shutdown successful")
		}
		log.info(binding.toString)
	}

	startup.failed.foreach{err =>
		Sentry.captureException(err)
		Sentry.flush(5000)
		log.error(err, "Could not start meta service")
		system.terminate()
	}

	private def localEndpoint(binding: Http.ServerBinding): Uri =
		val host = config.httpBindInterface match
			case "0.0.0.0" => "127.0.0.1"
			case iface => iface
		Uri.from(scheme = "http", host = host, port = binding.localAddress.getPort)
}

private def initSentry(config: CpmetaConfig): Unit =
	config.sentry match {
		case Some(conf) => Sentry.init(conf.dsn)
		case None => ()
	}
