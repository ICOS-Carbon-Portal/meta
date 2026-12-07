package se.lu.nateko.cp.meta.rdfstore

import org.scalatest.funspec.AnyFunSpec

class RdfStoreConfigTests extends AnyFunSpec:

	describe("RdfStoreConfig"):
		it("derives the rdfStore endpoints from the rdfStore host and port"):
			val rdfStore = RdfStoreConfig("10.0.0.7", 19095)
			assert(rdfStore.sparqlEndpoint.toString === "http://10.0.0.7:19095/internal/sparql")
			assert(rdfStore.vanillaSparqlEndpoint.toString === "http://10.0.0.7:19095/internal/vanilla/sparql")
			assert(rdfStore.adminEndpoint.toString === "http://10.0.0.7:19095/admin/read-only")
			assert(rdfStore.derivedMetadataEndpoint.toString === "http://10.0.0.7:19095/internal/derived/v1/resolve")
			assert(rdfStore.dropDoiCacheEndpoint("10.18160/ABCD-1234").toString ===
				"http://10.0.0.7:19095/internal/derived/v1/drop-cache/10.18160/ABCD-1234")
