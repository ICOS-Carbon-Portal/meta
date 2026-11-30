package se.lu.nateko.cp.meta.services

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.marshallers.sprayjson.SprayJsonSupport.*
import akka.http.scaladsl.marshalling.Marshal
import akka.http.scaladsl.model.{HttpEntity, HttpMethods, HttpRequest, HttpResponse, RequestEntity, Uri}
import akka.http.scaladsl.unmarshalling.Unmarshal
import org.eclipse.rdf4j.repository.Repository
import se.lu.nateko.cp.meta.api.DerivedMetadataJsonProtocol.given
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.api.{DerivedMetadataRequest, DerivedMetadataResponse, DerivedMetadataSource}
import se.lu.nateko.cp.meta.utils.rdf4j.RemoteRepository

import java.net.URI
import scala.concurrent.{ExecutionContext, Future}

/** Meta's access to the RDF store, through the HTTP API of its SPARQL endpoint at `endpoint` */
class RdfStoreClient(val endpoint: Uri)(using system: ActorSystem) extends DerivedMetadataSource:
	private given ExecutionContext = system.dispatcher

	def url(segments: String*): Uri = endpoint.withPath(Uri.Path("/" + segments.mkString("/")))

	/** The stored statements, together with the ones derived by the RDF store. The repository to write to. */
	val magicRepo: Repository = sparqlRepo(MagicRepo, writable = true)

	/** The stored statements only. Read-only. */
	val vanillaRepo: Repository = sparqlRepo(VanillaRepo, writable = false)

	/** The public SPARQL endpoint, with per-client quotas and response caching */
	val sparqlEndpoint: Uri = url(SparqlPath)

	def resolve(resources: Seq[URI]): Future[DerivedMetadataResponse] =
		for
			entity <- Marshal(DerivedMetadataRequest(resources)).to[RequestEntity]
			resp <- send(HttpRequest(HttpMethods.POST, url(DerivedMetadataPath), entity = entity))
			response <- Unmarshal(resp).to[DerivedMetadataResponse]
		yield response

	def dropDoiCache(doi: String): Future[Unit] =
		val uri = url(DerivedMetadataPath, DoiCacheSegment).withQuery(Uri.Query("doi" -> doi))
		send(HttpRequest(HttpMethods.DELETE, uri)).map(_.discardEntityBytes())

	/** Makes the RDF store refuse writes with `message`, after dumping its SPARQL index and citation caches to disk */
	def switchToReadonlyMode(message: String): Future[String] =
		send(HttpRequest(HttpMethods.POST, url(AdminPath, ReadonlySegment), entity = HttpEntity(message)))
			.flatMap(Unmarshal(_).to[String])

	def shutDown(): Unit =
		magicRepo.shutDown()
		vanillaRepo.shutDown()

	private def sparqlRepo(name: String, writable: Boolean): Repository =
		val updateUrl = Option.when(writable)(url(RepositoriesPath, name, UpdateSegment).toString)
		RemoteRepository(url(RepositoriesPath, name, QuerySegment).toString, updateUrl)

	private def send(req: HttpRequest): Future[HttpResponse] = Http().singleRequest(req).flatMap: resp =>
		if resp.status.isSuccess then Future.successful(resp)
		else Unmarshal(resp).to[String].flatMap: msg =>
			Future.failed(Exception(s"RDF store responded to ${req.method.value} ${req.uri} with ${resp.status}: $msg"))

end RdfStoreClient
