package se.lu.nateko.cp.meta.services

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.headers.Cookie
import akka.http.scaladsl.model.{HttpEntity, HttpMethods, HttpRequest, HttpResponse, Uri}
import akka.http.scaladsl.unmarshalling.Unmarshal
import org.eclipse.rdf4j.repository.Repository
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.utils.rdf4j.RemoteRepository

import scala.concurrent.{ExecutionContext, Future}

/** Meta's access to the RDF store, through the HTTP API of its SPARQL endpoint at `endpoint`, authenticated by `secret` */
class RdfStoreClient(val endpoint: Uri, secret: String)(using system: ActorSystem):
	private given ExecutionContext = system.dispatcher
	private val secretCookie = Cookie(SecretCookie -> secret)

	def url(segments: String*): Uri = endpoint.withPath(Uri.Path("/" + segments.mkString("/")))

	/** The stored statements, together with the ones derived by the RDF store. The repository to write to. */
	val magicRepo: Repository = sparqlRepo(MagicRepo, writable = true)

	/** The stored statements only. Read-only. */
	val vanillaRepo: Repository = sparqlRepo(VanillaRepo, writable = false)

	def dropDoiCache(doi: String): Future[Unit] =
		val uri = url(AdminPath, DoiCacheSegment).withQuery(Uri.Query("doi" -> doi))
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
		RemoteRepository(url(RepositoriesPath, name, QuerySegment).toString, updateUrl, Map(secretCookie.name -> secretCookie.value))

	private def send(req: HttpRequest): Future[HttpResponse] = Http().singleRequest(req.addHeader(secretCookie)).flatMap: resp =>
		if resp.status.isSuccess then Future.successful(resp)
		else Unmarshal(resp).to[String].flatMap: msg =>
			Future.failed(Exception(s"RDF store responded to ${req.method.value} ${req.uri} with ${resp.status}: $msg"))

end RdfStoreClient
