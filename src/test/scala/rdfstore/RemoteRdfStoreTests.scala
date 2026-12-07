package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import eu.icoscp.envri.Envri
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.UriId
import se.lu.nateko.cp.meta.core.data.{EnvriConfig, EnvriConfigs}
import se.lu.nateko.cp.meta.services.CpVocab

import java.net.URI

class RemoteRdfStoreTests extends AnyFunSpec:

	given EnvriConfigs = Map(
		Envri.ICOS -> EnvriConfig(null, null, null, null, new URI("http://meta.icos-cp.eu/"), null)
	)

	describe("StoreLikeValueFactory"):

		it("lets UriId recover the id from IRIs made by CpVocab, as with the LMDB store"):
			// a plain SimpleValueFactory would yield "stations/OS_11SS" here
			val vocab = CpVocab(RemoteRdfStore.StoreLikeValueFactory)
			val station = vocab.getStation(UriId("OS_11SS"))(using Envri.ICOS)
			assert(UriId(station) === UriId("OS_11SS"))
