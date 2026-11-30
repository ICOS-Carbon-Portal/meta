package se.lu.nateko.cp.meta.rdfstore.test.sparql

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.server.Directives.*
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.RdfStoreApi.*
import se.lu.nateko.cp.meta.instanceserver.{Rdf4jInstanceServer, RdfUpdate}
import se.lu.nateko.cp.meta.rdfstore.sparql.RepositoryRoute
import se.lu.nateko.cp.meta.utils.rdf4j.{RemoteRepository, transact}

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import scala.util.Using

/** Meta's access to the RDF store: rdf4j's SPARQLRepository against the repository endpoints, over HTTP */
class RepositoryRouteTests extends AnyFunSpec with BeforeAndAfterAll {

	private given system: ActorSystem = ActorSystem("RepositoryRouteTests")

	private val store = SailRepository(MemoryStore())
	private val binding = Await.result(
		Http().newServerAt("127.0.0.1", 0).bind(
			pathPrefix(RepositoriesPath):
				pathPrefix(MagicRepo)(RepositoryRoute(store, allowUpdates = true)) ~
				pathPrefix(VanillaRepo)(RepositoryRoute(store, allowUpdates = false))
		),
		10.seconds
	)
	private def url(segments: String*) =
		s"http://127.0.0.1:${binding.localAddress.getPort}/" + segments.mkString("/")

	private val remote: Repository =
		RemoteRepository(url(RepositoriesPath, MagicRepo, QuerySegment), Some(url(RepositoriesPath, MagicRepo, UpdateSegment)))
	// as if writable, to see that the store refuses the writes
	private val readonlyRemote: Repository =
		RemoteRepository(url(RepositoriesPath, VanillaRepo, QuerySegment), Some(url(RepositoriesPath, VanillaRepo, UpdateSegment)))

	override def afterAll(): Unit =
		remote.shutDown()
		readonlyRemote.shutDown()
		Await.result(binding.unbind(), 10.seconds)
		store.shutDown()
		system.terminate()

	private val f = remote.getValueFactory
	private val ctxt1 = f.createIRI("http://example.org/graph1/")
	private val ctxt2 = f.createIRI("http://example.org/graph2/")
	private val subj = f.createIRI("http://example.org/thing")
	private val label = f.createLiteral("A \"quoted\" label\nwith a newline")
	private val other = f.createLiteral(42)

	private val server1 = Rdf4jInstanceServer(remote, ctxt1)
	private val server2 = Rdf4jInstanceServer(remote, ctxt2)

	private def storedCount(): Long = Using.resource(store.getConnection())(_.size())

	describe("writing through the update endpoint") {

		it("adds statements in the write context, in one transaction") {
			server1.applyAll(Seq(
				RdfUpdate(f.createStatement(subj, RDFS.LABEL, label), true),
				RdfUpdate(f.createStatement(subj, RDFS.COMMENT, other), true)
			))().get
			server2.applyAll(Seq(RdfUpdate(f.createStatement(subj, RDFS.LABEL, other), true)))().get
			Using.resource(store.getConnection()): conn =>
				assert(conn.size(ctxt1) === 2)
				assert(conn.size(ctxt2) === 1)
				assert(conn.hasStatement(subj, RDFS.LABEL, label, false, ctxt1))
		}

		it("removes statements given by pattern") {
			remote.transact(_.remove(subj, RDFS.COMMENT, null, ctxt1)).get
			assert(storedCount() === 2)
		}

		it("is refused for the read-only repository, with the store's error message") {
			val res = readonlyRemote.transact(_.add(subj, RDFS.SEEALSO, subj, ctxt1))
			assert(res.failed.get.getMessage.contains("read-only"))
			assert(storedCount() === 2)
		}
	}

	describe("reading through the query endpoint") {

		it("reads statements from the read contexts only") {
			assert(server1.getStatements(Some(subj), None, None).toIndexedSeq.map(_.getObject) === Seq(label))
			assert(server2.getStatements(Some(subj), Some(RDFS.LABEL), None).toIndexedSeq.map(_.getObject) === Seq(other))
		}

		it("reads statements from all contexts when there are no read contexts") {
			val all = Rdf4jInstanceServer(readonlyRemote).getStatements(Some(subj), Some(RDFS.LABEL), None).toIndexedSeq
			assert(all.map(_.getObject).toSet === Set(label, other))
		}

		it("checks the existence of statements (with ASK queries)") {
			assert(server1.hasStatement(Some(subj), Some(RDFS.LABEL), Some(label)))
			assert(!server2.hasStatement(Some(subj), Some(RDFS.LABEL), Some(label)))
		}

		it("runs SELECT queries") {
			val labels = Using.resource(remote.getConnection()): conn =>
				Using.resource(conn.prepareTupleQuery(s"SELECT ?l WHERE {<$subj> <${RDFS.LABEL}> ?l}").evaluate()): res =>
					res.stream().map(_.getValue("l")).toList
			assert(labels.size === 2)
		}

		it("reports malformed queries") {
			val res = scala.util.Try(Using.resource(remote.getConnection())(_.prepareTupleQuery("SELECT nonsense").evaluate().hasNext))
			assert(res.isFailure)
		}
	}
}
