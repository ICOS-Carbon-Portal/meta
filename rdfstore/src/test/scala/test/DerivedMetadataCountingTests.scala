package se.lu.nateko.cp.meta.rdfstore.test

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.model.Uri
import eu.icoscp.envri.Envri
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.{PidFactory, RdfLensesConfig}
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.rdfstore.DerivedMetadataService
import se.lu.nateko.cp.meta.rdfstore.citation.CitationProvider
import se.lu.nateko.cp.meta.services.external.{ExternalObjFetcher, ExternalProviders}
import se.lu.nateko.cp.meta.test.RdfTestConfig
import se.lu.nateko.cp.meta.test.services.citation.CitationClientDummy
import se.lu.nateko.cp.meta.test.services.linkeddata.{CountingRepository, Fixture, QueryCounts}

import java.net.URI

/**
 * Landing pages make their citations themselves, in the same read as the rest of the page. The RDF store derives
 * the same metadata for the SPARQL magic predicates, in a read of its own, counted here.
 */
class DerivedMetadataCountingTests extends AnyFunSpec with BeforeAndAfterAll {

	private given system: ActorSystem = ActorSystem("DerivedMetadataCountingTests")
	override def afterAll(): Unit = system.terminate()

	private val repo = Fixture.createRepo()
	private val config = RdfTestConfig.metaConfig
	private given Envri = Envri.ICOS
	private given EnvriConfigs = config.core.envriConfigs
	private val lenses = RdfLensesConfig.getLenses(config.instanceServers, config.dataUploadService)
	private val externalObjs = ExternalObjFetcher(ExternalProviders(Map.empty))

	describe("metadata derived by the RDF store") {
		it("derives the metadata of a time series data object in one read of its own") {
			assert(derivationCounts(Fixture.timeSeriesObject) === QueryCounts(connections = 1, statements = 59, existence = 0, sparql = 0))
		}

		it("derives the metadata of a versioned data object in one read of its own") {
			assert(derivationCounts(Fixture.versionedObject) === QueryCounts(connections = 1, statements = 67, existence = 0, sparql = 0))
		}

		it("derives the metadata of a document object in one read of its own") {
			assert(derivationCounts(Fixture.documentObject) === QueryCounts(connections = 1, statements = 11, existence = 0, sparql = 0))
		}

		it("derives the metadata of a collection in one read of its own") {
			assert(derivationCounts(Fixture.testCollection) === QueryCounts(connections = 1, statements = 7, existence = 0, sparql = 0))
		}
	}

	/** What the RDF store spends deriving the metadata of the resource, read through a fresh counting view of the fixture */
	private def derivationCounts(uri: Uri): QueryCounts = {
		val countingRepo = CountingRepository(repo)
		val citations = new CitationProvider(
			countingRepo, CitationClientDummy, config.core, lenses,
			PidFactory(config.dataUploadService.handle.baseUrl, config.dataUploadService.handle.prefix), externalObjs
		)
		DerivedMetadataService(citations).resolve(Seq(new URI(uri.toString)))
		countingRepo.counts
	}
}
