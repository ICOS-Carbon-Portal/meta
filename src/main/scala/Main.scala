package se.lu.nateko.cp.meta

import akka.actor.ActorSystem
import akka.event.Logging
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.StatusCodes
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import akka.stream.Materializer
import io.sentry.Sentry
import se.lu.nateko.cp.cpauth.core.ConfigLoader.appConfig
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.metaflow.MetaFlow
import se.lu.nateko.cp.meta.rdfstore.{RdfStoreConfig, RdfStoreService, RemoteRdfStore}
import se.lu.nateko.cp.meta.routes.MainRoute

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.Success

object Main extends App with CpmetaJsonProtocol{

	given system: ActorSystem = ActorSystem("cpmeta", config = appConfig)
	private val log = Logging.getLogger(system, this)
	private given ExecutionContext = system.dispatcher

	val config: CpmetaConfig = ConfigLoader.default
	initSentry(config)
	given EnvriConfigs = config.core.envriConfigs
	val metaFactory = new MetaDbFactory

	//the RDF store is served by this service, and meta reaches it over HTTP like any other client
	val store = new RemoteRdfStore(RdfStoreConfig(config.httpBindInterface, config.port))
	val metaRoute = Promise[Route]()

	//meta initialization needs the RDF store routes, so they are served before the meta routes are ready
	val startup = for(
		rdfStoreRoute <- RdfStoreService.start(config);
		binding <- Http()
			.newServerAt(config.httpBindInterface, config.port)
			.bind(rdfStoreRoute ~ whenReady(metaRoute.future));
		db <- metaFactory(store, config);
		metaflow <- Future.fromTry(MetaFlow.initiate(db, config));
		_ = metaRoute.success(MainRoute(db, metaflow, config))
	) yield {
		sys.addShutdownHook {
			metaflow.cancel()
			try {
				Await.result(binding.unbind(), 10.seconds)
			} finally {
				db.close()
				store.close()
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
}

private def whenReady(route: Future[Route]): Route = ctx =>
	route.value match {
		case Some(Success(route)) => route(ctx)
		case _ => ctx.complete(StatusCodes.ServiceUnavailable -> "The metadata service is starting up")
	}

private def initSentry(config: CpmetaConfig): Unit =
	config.sentry match {
		case Some(conf) => Sentry.init(conf.dsn)
		case None => ()
	}
