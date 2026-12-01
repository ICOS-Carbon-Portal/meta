package se.lu.nateko.cp.meta.rdfstore.test

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.headers.{Accept, Cookie}
import akka.http.scaladsl.model.{HttpMethods, HttpRequest, MediaRange, MediaType, StatusCodes, Uri}
import akka.http.scaladsl.unmarshalling.Unmarshal
import org.apache.commons.io.FileUtils
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.instanceserver.{Rdf4jInstanceServer, RdfUpdate}
import se.lu.nateko.cp.meta.rdfstore.RdfStore
import se.lu.nateko.cp.meta.test.RdfTestConfig
import se.lu.nateko.cp.meta.test.services.linkeddata.Fixture
import se.lu.nateko.cp.meta.services.CpmetaVocab
import se.lu.nateko.cp.meta.core.data.References
import se.lu.nateko.cp.meta.core.data.JsonSupport.given
import spray.json.*
import scala.util.Using
import se.lu.nateko.cp.meta.utils.rdf4j.RemoteRepository
import se.lu.nateko.cp.meta.LmdbConfig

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
			recreateCpIndexAtStartup = false
		))
	}

	private val secret = "test-secret"
	private val secretHeaders = Map("Cookie" -> s"$SecretCookie=$secret")
	private val store = await(RdfStore.start(config, secret))
	private val binding = await(Http().newServerAt("127.0.0.1", 0).bind(store.route))

	override def afterAll(): Unit =
		await(binding.unbind())
		store.stop()
		FileUtils.deleteDirectory(storageDir.toFile)
		system.terminate()

	private def await[T](fut: Future[T]): T = Await.result(fut, 30.seconds)
	private def url(segments: String*): String = Uri.from(scheme = "http", host = "127.0.0.1", port = binding.localAddress.getPort).withPath(Uri.Path("/" + segments.mkString("/"))).toString

	private val graph = "http://meta.icos-cp.eu/resources/test/"
	private val thing = "http://meta.icos-cp.eu/resources/test/thing"

	describe("repository endpoints") {
		it("let meta write to the magic repository and read from the vanilla one") {
			val magic = RemoteRepository(url(RepositoriesPath, MagicRepo, QuerySegment), Some(url(RepositoriesPath, MagicRepo, UpdateSegment)), secretHeaders)
			val vanilla = RemoteRepository(url(RepositoriesPath, VanillaRepo, QuerySegment), None, secretHeaders)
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

	describe("derived statements through RDF4J") {
		it("exposes citations and licences through SPARQL and keeps vanilla reads unenriched") {
			val magic = RemoteRepository(url(RepositoriesPath, MagicRepo, QuerySegment), Some(url(RepositoriesPath, MagicRepo, UpdateSegment)), secretHeaders)
			val vanilla = RemoteRepository(url(RepositoriesPath, VanillaRepo, QuerySegment), None, secretHeaders)
			val fixture = Fixture.createRepo()
			try
				Using.resources(fixture.getConnection(), magic.getConnection()) { (source, target) =>
					Using.resource(source.getStatements(null, null, null)) { statements =>
						target.add(statements)
					}
				}
				val vocab = CpmetaVocab(magic.getValueFactory)
				val resources = Seq(Fixture.timeSeriesObject, Fixture.documentObject, Fixture.testCollection)
				Using.resources(magic.getConnection(), vanilla.getConnection()) { (enriched, stored) =>
					resources.foreach { uri =>
						val subject = magic.getValueFactory.createIRI(uri.toString)
						val refs = Using.resource(enriched.getStatements(subject, vocab.hasBiblioInfo, null)) { statements =>
							assert(statements.hasNext, s"No references for $uri")
							statements.next().getObject.stringValue.parseJson.convertTo[References]
						}
						assert(refs.title.isDefined)
						assert(!stored.hasStatement(subject, vocab.hasBiblioInfo, null, false))
					}
					val subject = magic.getValueFactory.createIRI(Fixture.timeSeriesObject.toString)
					assert(enriched.hasStatement(subject, vocab.hasCitationString, null, false))
					assert(enriched.hasStatement(subject, vocab.dcterms.license, null, false))
				}
			finally
				fixture.shutDown()
				magic.shutDown()
				vanilla.shutDown()
		}
	}

	describe("citation cache administration") {
		it("accepts a valid DOI and rejects an invalid one") {
			Seq("10.18160/TEST-DOI" -> StatusCodes.OK, "invalid" -> StatusCodes.BadRequest).foreach { (doi, expected) =>
				val uri = Uri(url(AdminPath, DoiCacheSegment)).withQuery(Uri.Query("doi" -> doi))
				val resp = await(Http().singleRequest(HttpRequest(HttpMethods.DELETE, uri, Seq(Cookie(SecretCookie -> secret)))))
				resp.discardEntityBytes()
				assert(resp.status === expected)
			}
		}
	}

	describe("private endpoints") {
		it("reject requests without the right secret") {
			val uri = Uri(url(AdminPath, DoiCacheSegment)).withQuery(Uri.Query("doi" -> "10.18160/TEST-DOI"))
			Seq(Nil, Seq(Cookie(SecretCookie -> "wrong"))).foreach { headers =>
				val resp = await(Http().singleRequest(HttpRequest(HttpMethods.DELETE, uri, headers)))
				resp.discardEntityBytes()
				assert(resp.status === StatusCodes.NotFound)
			}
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

}
