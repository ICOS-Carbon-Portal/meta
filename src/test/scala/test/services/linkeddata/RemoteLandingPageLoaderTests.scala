package se.lu.nateko.cp.meta.test.services.linkeddata

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.Uri
import eu.icoscp.envri.Envri
import org.apache.commons.io.FileUtils
import org.eclipse.rdf4j.repository.Repository
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.MetaDb
import se.lu.nateko.cp.meta.api.HandleNetClient
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.rdfstore.RdfStore
import se.lu.nateko.cp.meta.services.{CpVocab, CpmetaVocab, RdfStoreClient}
import se.lu.nateko.cp.meta.services.citation.CitationMaker
import se.lu.nateko.cp.meta.services.external.{ExternalObjFetcher, ExternalProviders}
import se.lu.nateko.cp.meta.services.linkeddata.LandingPageLoader
import se.lu.nateko.cp.meta.test.TestConfig
import se.lu.nateko.cp.meta.test.services.citation.CitationClientDummy

import java.nio.file.Files
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import scala.util.Using

class RemoteLandingPageLoaderTests extends AnyFunSpec:
	it("builds the same metadata with the existing reader over a remote RDF4J backend"):
		given system: ActorSystem = ActorSystem("RemoteLandingPageLoaderTests")
		val dir = Files.createTempDirectory("remote-landing-pages")
		val conf = TestConfig.metaConfig
		val config = conf.copy(rdfStorage = conf.rdfStorage.copy(
			path = dir.toString, lmdb = None, recreateAtStartup = false,
			disableCpIndex = true, recreateCpIndexAtStartup = false
		))
		given Envri = Envri.ICOS
		given EnvriConfigs = config.core.envriConfigs
		val fixture = Fixture.createRepo()
		try
			val store = Await.result(RdfStore.start(config, "test-secret"), 30.seconds)
			val binding = Await.result(Http().newServerAt("127.0.0.1", 0).bind(store.route), 10.seconds)
			try
				val client = RdfStoreClient(Uri.from(scheme = "http", host = "127.0.0.1", port = binding.localAddress.getPort), "test-secret")
				try
					Using.resources(fixture.getConnection(), client.magicRepo.getConnection()) { (source, target) =>
						Using.resource(source.getStatements(null, null, null))(target.add(_))
					}
					def loader(repo: Repository): LandingPageLoader =
						val vocab = CpVocab(repo.getValueFactory)
						val metaVocab = CpmetaVocab(repo.getValueFactory)
						val external = ExternalObjFetcher(ExternalProviders(Map.empty))
						LandingPageLoader(repo, vocab, metaVocab,
							MetaDb.getLenses(config.instanceServers, config.dataUploadService),
							HandleNetClient.PidFactory(config.dataUploadService.handle),
							CitationMaker(CitationClientDummy, vocab, metaVocab, config.core, external))

					val local = loader(fixture)
					val remote = loader(client.vanillaRepo)
					val objects = Seq(Fixture.timeSeriesHash, Fixture.documentHash)
					objects.foreach { hash =>
						val expected = local.staticObject(hash)
						val actual = remote.staticObject(hash)
						assert(expected.result.isDefined)
						assert(actual.result === expected.result)
						assert(actual.errors === expected.errors)
					}
					val expected = local.staticCollection(Fixture.testCollectionHash)
					val actual = remote.staticCollection(Fixture.testCollectionHash)
					assert(expected.result.isDefined)
					assert(actual.result === expected.result)
					assert(actual.errors === expected.errors)
				finally client.shutDown()
			finally
				Await.result(binding.unbind(), 10.seconds)
				store.stop()
		finally
			fixture.shutDown()
			Await.ready(system.terminate(), 10.seconds)
			FileUtils.deleteDirectory(dir.toFile)
