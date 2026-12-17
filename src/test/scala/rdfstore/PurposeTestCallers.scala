// Callers in packages that SparqlClientStats.purposeOfCaller knows, for SparqlClientStatsTests

package se.lu.nateko.cp.meta.metaflow {
	object PurposeTestCaller {
		def apply[T](body: => T): T = body
	}
}

package se.lu.nateko.cp.meta.services.linkeddata {
	object PurposeTestCaller {
		def apply[T](body: => T): T = body
	}
}

// like PageContentMarshalling: in services.upload, but not one of the upload rules
package se.lu.nateko.cp.meta.services.upload {
	object PurposeTestCaller {
		def apply[T](body: => T): T = body
	}
}
