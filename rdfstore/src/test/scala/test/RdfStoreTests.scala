package se.lu.nateko.cp.meta.rdfstore.test

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.headers.Accept
import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpMethods, HttpRequest, MediaRange, MediaType, StatusCodes, Uri}
import akka.http.scaladsl.unmarshalling.Unmarshal
import org.apache.commons.io.FileUtils
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.instanceserver.{Rdf4jInstanceServer, RdfUpdate}
import se.lu.nateko.cp.meta.rdfstore.RdfStore
import se.lu.nateko.cp.meta.test.RdfTestConfig
import se.lu.nateko.cp.meta.utils.rdf4j.RemoteRepository
import se.lu.nateko.cp.meta.{LmdbConfig, RdfStoreEndpointConfig}

import java.nio.file.Files
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}

/** The RDF store as meta sees it: started, then used over HTTP only */
class RdfStoreTests extends AnyFunSpec with BeforeAndAfterAll {

	private given system: ActorSystem = ActorSystem("RdfStoreTests")
	import system.dispatcher

	private val storageDir = Files.createTempDirectory("rdfstoretests")
	private val config = {
		val conf = RdfTestConfig.metaConfig
		conf.copy(rdfStorage = conf.rdfStorage.copy(
			lmdb = Some(LmdbConfig(tripleDbSize = 1L << 28, valueDbSize = 1L << 28, valueCacheSize = 1 << 13)),
			path = storageDir.toString,
			recreateAtStartup = false,
			disableCpIndex = true,
			recreateCpIndexAtStartup = false,
			endpoint = RdfStoreEndpointConfig("127.0.0.1", 0)
		))
	}

	private val store = await(RdfStore.start(config))

	override def afterAll(): Unit =
		store.stop()
		FileUtils.deleteDirectory(storageDir.toFile)
		system.terminate()

	private def await[T](fut: Future[T]): T = Await.result(fut, 30.seconds)
	private def url(segments: String*): String = store.endpoint.withPath(Uri.Path("/" + segments.mkString("/"))).toString

	private val graph = "http://meta.icos-cp.eu/resources/test/"
	private val thing = "http://meta.icos-cp.eu/resources/test/thing"

	describe("repository endpoints") {
		it("let meta write to the magic repository and read from the vanilla one") {
			val magic = RemoteRepository(url(RepositoriesPath, MagicRepo, QuerySegment), Some(url(RepositoriesPath, MagicRepo, UpdateSegment)))
			val vanilla = RemoteRepository(url(RepositoriesPath, VanillaRepo, QuerySegment), None)
			try
				val f = magic.getValueFactory
				val writer = Rdf4jInstanceServer(magic, graph)
				writer.applyAll(Seq(RdfUpdate(f.createStatement(f.createIRI(thing), RDFS.LABEL, f.createLiteral("Thing")), true)))().get
				val labels = Rdf4jInstanceServer(vanilla, graph).getStatements(Some(f.createIRI(thing)), Some(RDFS.LABEL), None).toIndexedSeq
				assert(labels.map(_.getObject.stringValue) === Seq("Thing"))
			finally
				magic.shutDown()
				vanilla.shutDown()
		}
	}

	describe("public SPARQL endpoint") {
		it("runs SELECT queries") {
			val query = s"select ?label where {<$thing> <${RDFS.LABEL}> ?label}"
			val json = MediaType.applicationWithFixedCharset("sparql-results+json", akka.http.scaladsl.model.HttpCharsets.`UTF-8`)
			val req = HttpRequest(uri = Uri(url(SparqlPath)).withQuery(Uri.Query("query" -> query)))
				.withHeaders(Accept(MediaRange(json)))
			val resp = await(Http().singleRequest(req))
			assert(resp.status === StatusCodes.OK)
			assert(await(Unmarshal(resp).to[String]).contains("\"Thing\""))
		}
	}

	describe("derived metadata endpoint") {
		it("reports resources that are not citable items as not found") {
			val payload = s"""{"resources": ["$thing"]}"""
			val req = HttpRequest(HttpMethods.POST, url(DerivedMetadataPath), entity = HttpEntity(ContentTypes.`application/json`, payload))
			val resp = await(Http().singleRequest(req))
			assert(resp.status === StatusCodes.OK)
			assert(await(Unmarshal(resp).to[String]).contains("notFound"))
		}
	}
}
