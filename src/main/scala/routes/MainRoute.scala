package se.lu.nateko.cp.meta.routes

import akka.actor.ActorSystem
import akka.event.LoggingBus
import akka.http.scaladsl.marshalling.{ToEntityMarshaller, ToResponseMarshaller}
import akka.http.scaladsl.model.*
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{ExceptionHandler, Route}
import akka.stream.Materializer
import io.sentry.{ScopeCallback, Sentry}
import se.lu.nateko.cp.meta.api.{SparqlRequest, SparqlServer}
import se.lu.nateko.cp.meta.core.data.{EnvriConfig, EnvriConfigs}
import se.lu.nateko.cp.meta.metaflow.MetaFlow
import se.lu.nateko.cp.meta.services.Rdf4jSparqlRunner
import se.lu.nateko.cp.meta.services.external.ExternalProviders
import se.lu.nateko.cp.meta.services.upload.DoiService
import se.lu.nateko.cp.meta.services.upload.PageContentMarshalling.errorMarshaller
import se.lu.nateko.cp.meta.{CpmetaConfig, MetaDb}

import scala.concurrent.ExecutionContext

object MainRoute {

	def exceptionHandler(using envriConfigs: EnvriConfigs) = ExceptionHandler{
		case ex => optionalHeaderValueByName("X-Request-ID"){ reqId =>
			// the callback scope applies to this event only, so the id cannot leak to other events
			val tagRequestId: ScopeCallback = scope => reqId.foreach(scope.nn.setTag("request_id", _))
			Sentry.captureException(ex, tagRequestId)
			val extractEnvri = AuthenticationRouting.extractEnvriDirective
			extractEnvri { implicit envri =>
				given EnvriConfig = envriConfigs(envri)
				given ToEntityMarshaller[Throwable] = errorMarshaller
				complete(StatusCodes.InternalServerError -> ex)
			}
		}
	}

	def apply(db: MetaDb, metaFlow: MetaFlow, sparql: SparqlServer, config: CpmetaConfig)(using sys: ActorSystem, ctxt: ExecutionContext): Route =

		given LoggingBus = sys.eventStream
		given ToResponseMarshaller[SparqlRequest] = sparql.marshaller
		given EnvriConfigs = config.core.envriConfigs

		val sparqler = new Rdf4jSparqlRunner(db.magicRepo)
		val sparqlRoute = SparqlRoute(config.sparql)

		val staticRoute = StaticRoute(sparqler, config.onto)
		val authRouting = new AuthenticationRouting(config.auth)
		val authRoute = authRouting.route
		val uploadRoute = UploadApiRoute(db.uploadService, authRouting, metaFlow.uploadServices, config.core)
		val doiService = new DoiService(config.citations.doi, db.uriSerializer, db.derivedMetadata)
		val doiRoute = DoiRoute(doiService, authRouting, db.derivedMetadata, config.core)
		val linkedDataRoute = LinkedDataRoute(config.instanceServers, db.uriSerializer, db.instanceServers, db.vocab)

		val metaEntryRouting = new MetadataEntryRouting(authRouting)
		val metaEntryRoute = metaEntryRouting.entryRoute(db.instOntos, config.onto.instOntoServers)

		val labelingRoute = LabelingApiRoute(db.labelingService, authRouting, config.sparql.adminUsers)

		val filesRoute = FilesRoute(db.fileService)

		val dtoDlRoute = DtoDownloadRoute(db.uriSerializer)
		val sitemapRoute = SitemapRoute(sparqler, ExternalProviders(config.dataUploadService.externalProviders))

		val adminRoute = new AdminRouting(
			db.magicRepo, db.instanceServers, authRouting, db.makeReadonlyDumpIndexAndCaches, config.sparql
		).route

		handleExceptions(exceptionHandler){
			sparqlRoute ~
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
