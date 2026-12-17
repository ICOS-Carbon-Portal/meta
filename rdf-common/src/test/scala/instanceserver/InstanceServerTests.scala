package se.lu.nateko.cp.meta.instanceserver

import scala.language.unsafeNulls

import org.eclipse.rdf4j.common.iteration.CloseableIteration
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.query.QueryEvaluationException
import org.eclipse.rdf4j.query.impl.BackgroundGraphResult
import org.eclipse.rdf4j.repository.RepositoryException
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.rio.rdfxml.RDFXMLParser
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.utils.rdf4j.Rdf4jIterationIterator

import java.io.{ByteArrayInputStream, IOException, InputStream, SequenceInputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CountDownLatch, TimeUnit}

class InstanceServerTests extends AnyFunSpec{

	val factory = SimpleValueFactory.getInstance()
	val ctxt = factory.createIRI("http://www.icos-cp.eu/ontology/")
	val ctxt2 = factory.createIRI("http://www.icos-cp.eu/ontology2/")

	def makeUri(suff: String) = factory.createIRI(ctxt.stringValue, suff)

	describe("Rdf4jIterationIterator"){
		it("closes the result and rethrows when checking for another result fails"){
			val failure = new QueryEvaluationException("simulated failure")
			val rows = Iterator.single(1)
			var resultClosed = false
			var cleanupCalled = false
			val result = new CloseableIteration[Int]{
				override def hasNext(): Boolean = if(rows.hasNext) true else throw failure
				override def next(): Int = rows.next()
				override def close(): Unit = resultClosed = true
			}
			val iterator = new Rdf4jIterationIterator(result, () => cleanupCalled = true)

			assert(iterator.hasNext)
			assert(iterator.next() == 1)
			assert(intercept[QueryEvaluationException](iterator.hasNext) eq failure)
			assert(resultClosed)
			assert(cleanupCalled)
		}

		it("reports a graph stream failure after returning a statement"){
			val firstStatementRead = new CountDownLatch(1)
			val prefix = """<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:ex="urn:example:">
				|  <rdf:Description rdf:about="urn:subject"><ex:label>first</ex:label></rdf:Description>
				|""".stripMargin
			val brokenStream = new InputStream{
				override def read(): Int =
					if !firstStatementRead.await(10, TimeUnit.SECONDS) then
						throw new IOException("Timed out waiting for the first statement")
					throw new IOException("Truncated graph stream")
			}
			val body = new SequenceInputStream(new ByteArrayInputStream(prefix.getBytes(UTF_8)), brokenStream)
			val graph = new BackgroundGraphResult(new RDFXMLParser, body, UTF_8, "urn:base:")
			val results = new Rdf4jIterationIterator(graph)
			new Thread(graph, "RDF4J test parser").start()
			try
				assert(results.hasNext)
				assert(results.next().getObject.stringValue == "first")
				firstStatementRead.countDown()
				intercept[QueryEvaluationException](results.hasNext)
			finally
				firstStatementRead.countDown()
				results.close()
		}
	}

	describe("Rdf4jInstanceServer"){
		describe("makeNewInstance"){

			val repo = new SailRepository(new MemoryStore)
			repo.init()
			val server = new Rdf4jInstanceServer(repo, ctxt)

			it("makes a correct URI if prefix ends with '/'"){
				val uri = server.makeNewInstance(ctxt)
				assert(!uri.stringValue.contains("/ontology//"))
			}

			it("makes a correct URI if prefix does not end with '/'"){
				val prefix = makeUri("MyClassName")
				val uri = server.makeNewInstance(prefix)
				assert(uri.stringValue.contains("/MyClassName/"))
			}
		}

		describe("Reading with global context"){
			val repo = new SailRepository(new MemoryStore)
			repo.init()
			val server1 = new Rdf4jInstanceServer(repo, ctxt)
			val server2 = new Rdf4jInstanceServer(repo, ctxt2)

			server1.addInstance(makeUri("inst1"), makeUri("class1"))
			server2.addInstance(makeUri("inst2"), makeUri("class2"))

			it("Reads all the triples written with different contexts"){
				val server = new Rdf4jInstanceServer(repo)
				val statements = server.getStatements(None, None, None).toIndexedSeq
				assert(statements.size === 2)
			}

			it("Finds an exact triple"){
				val server = new Rdf4jInstanceServer(repo, Nil, ctxt)
				val statements = server.getStatements(Some(makeUri("inst1")), Some(RDF.TYPE), Some(makeUri("class1"))).toIndexedSeq
				assert(statements.size === 1)
			}
		}

		describe("Failed lookups"){
			val repo = new SailRepository(new MemoryStore){
				override def getConnection() = throw RepositoryException("simulated failure")
			}
			repo.init()
			val server = new Rdf4jInstanceServer(repo, Nil, ctxt)

			it("reports the statement pattern, the read contexts and IRIs not representable in SPARQL"){
				val badIri = factory.createIRI(" http://example.org/leading-space")
				val err = intercept[RepositoryException]:
					server.hasStatement(Some(makeUri("inst1")), Some(RDF.TYPE), Some(badIri))
				assert(err.getMessage.contains(s"(<${makeUri("inst1").stringValue}> <${RDF.TYPE.stringValue}> < http://example.org/leading-space>)"))
				assert(err.getMessage.contains("not representable in SPARQL"))
				assert(err.getMessage.contains("simulated failure"))
			}
		}
	}

}
