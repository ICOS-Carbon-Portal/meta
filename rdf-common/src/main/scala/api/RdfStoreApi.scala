package se.lu.nateko.cp.meta.api

/** The paths of the HTTP API of the RDF store, relative to its base URL */
object RdfStoreApi:

	/** Public SPARQL endpoint, with per-client quotas and response caching */
	val SparqlPath = "sparql"

	/**
	 * SPARQL 1.1 query and update endpoints for repository access, without quotas or caching.
	 * The magic repository serves the statements derived by the store and is the one to write to.
	 * The vanilla repository serves the stored statements only, and is read-only.
	 */
	val RepositoriesPath = "repositories"
	val MagicRepo = "magic"
	val VanillaRepo = "vanilla"
	val QuerySegment = "query"
	val UpdateSegment = "update"

	/** POST of DerivedMetadataRequest as JSON gives DerivedMetadataResponse */
	val DerivedMetadataPath = "derived-metadata"
	/** DELETE with `doi` URL parameter drops the DOI from the citation caches */
	val DoiCacheSegment = "doi-cache"

	/** POST with the message to report to writers as plain-text payload */
	val AdminPath = "admin"
	val ReadonlySegment = "readonly"

end RdfStoreApi
