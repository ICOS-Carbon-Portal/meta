package se.lu.nateko.cp.meta.routes

import akka.actor.ActorSystem
import akka.event.LoggingBus
import akka.http.scaladsl.marshalling.ToEntityMarshaller
import akka.http.scaladsl.model.*
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{ExceptionHandler, Route}
import akka.stream.Materializer
import io.sentry.Sentry
import se.lu.nateko.cp.meta.core.data.{EnvriConfig, EnvriConfigs}
import se.lu.nateko.cp.meta.metaflow.MetaFlow
import se.lu.nateko.cp.meta.rdfstore.RdfStore
import se.lu.nateko.cp.meta.services.Rdf4jSparqlRunner
import se.lu.nateko.cp.meta.services.upload.DoiService
import se.lu.nateko.cp.meta.services.upload.PageContentMarshalling.errorMarshaller
import se.lu.nateko.cp.meta.{CpmetaConfig, MetaDb}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success

object MainRoute {

	def exceptionHandler(using envriConfigs: EnvriConfigs) = ExceptionHandler{
		case ex =>
			Sentry.captureException(ex)
			val extractEnvri = AuthenticationRouting.extractEnvriDirective
			extractEnvri { implicit envri =>
				given EnvriConfig = envriConfigs(envri)
				given ToEntityMarshaller[Throwable] = errorMarshaller
				complete(StatusCodes.InternalServerError -> ex)
			}
	}

	/**
	 * The routes of the RDF store, followed by those of meta once `metaRoute` is ready (until then, 503).
	 * The store's private routes are only served to requests that have not been proxied from the outside.
	 */
	def withRdfStore(store: RdfStore, metaRoute: Future[Route]): Route =
		store.publicRoute ~
		AuthenticationRouting.optEnsureLocalRequest(store.privateRoute) ~
		{ctxt =>
			metaRoute.value match
				case Some(Success(route)) => route(ctxt)
				case _ => ctxt.complete(StatusCodes.ServiceUnavailable -> "Metadata service is starting up, please try again later")
		}

	def apply(db: MetaDb, metaFlow: MetaFlow, config: CpmetaConfig)(using sys: ActorSystem, ctxt: ExecutionContext): Route =

		given LoggingBus = sys.eventStream
		given EnvriConfigs = config.core.envriConfigs

		val sparqler = new Rdf4jSparqlRunner(db.magicRepo)

		val staticRoute = StaticRoute(sparqler, config.onto)
		val authRouting = new AuthenticationRouting(config.auth)
		val authRoute = authRouting.route
		val uploadRoute = UploadApiRoute(db.uploadService, authRouting, metaFlow.uploadServices, config.core)
		val doiService = new DoiService(config.citations.doi, db.uriSerializer)
		val doiRoute = DoiRoute(doiService, authRouting, db.doiCiter, config.core, db.rdfStore.dropDoiCache)
		val linkedDataRoute = LinkedDataRoute(config.instanceServers, db.uriSerializer, db.instanceServers, db.vocab)

		val metaEntryRouting = new MetadataEntryRouting(authRouting)
		val metaEntryRoute = metaEntryRouting.entryRoute(db.instOntos, config.onto.instOntoServers)

		val labelingRoute = LabelingApiRoute(db.labelingService, authRouting, config.sparql.adminUsers)

		val filesRoute = FilesRoute(db.fileService)

		val dtoDlRoute = DtoDownloadRoute(db.uriSerializer)
		val sitemapRoute = SitemapRoute(sparqler, db.externalObjs.providers)

		val adminRoute = new AdminRouting(
			db.magicRepo, db.instanceServers, authRouting, db.makeReadonlyDumpIndexAndCaches, config.sparql
		).route

		handleExceptions(exceptionHandler){
			metaEntryRoute ~
			uploadRoute ~
			doiRoute ~
			labelingRoute ~
			filesRoute ~
			authRoute ~
			staticRoute ~
			sitemapRoute ~
			adminRoute ~
			dtoDlRoute ~
			path("buildInfo"){
				complete(se.lu.nateko.cp.meta.BuildInfo.toString)
			} ~
			linkedDataRoute
		}
	end apply

}
