package se.lu.nateko.cp.meta.routes

import akka.actor.ActorSystem
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.Uri
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route
import akka.http.scaladsl.settings.ConnectionPoolSettings
import se.lu.nateko.cp.meta.api.RdfStoreApi

/**
 * Serves the public SPARQL endpoint of the RDF store at /sparql, by passing the requests through to `target`.
 * Per-client quotas, caching and CORS headers are taken care of by the RDF store.
 */
object SparqlProxyRoute:

	// not to be passed on to the RDF store; akka-http sets the hop-by-hop ones itself
	private val droppedHeaders = Set("host", "timeout-access", "remote-address", "raw-request-uri", "connection")

	def apply(target: Uri)(using system: ActorSystem): Route =
		val poolSettings = ConnectionPoolSettings(system).withMaxConnections(32).withMaxOpenRequests(256)

		path(RdfStoreApi.SparqlPath):
			extractRequest: req =>
				val uri = req.uri.rawQueryString.fold(target)(target.withRawQueryString)
				val headers = req.headers.filterNot(h => droppedHeaders.contains(h.lowercaseName))
				complete(Http().singleRequest(req.withUri(uri).withHeaders(headers), settings = poolSettings))
