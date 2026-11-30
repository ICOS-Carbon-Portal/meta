package se.lu.nateko.cp.meta.rdfstore.sparql

import akka.http.scaladsl.marshalling.ToResponseMarshaller
import se.lu.nateko.cp.meta.api.SparqlQuery

private[rdfstore] trait SparqlServer:
	/**
	 * Executes SPARQL SELECT, CONSTRUCT, DESCRIBE queries
	 * Serializes the query results to one of the standard formats, depending on HTTP content negotiation
	 */
	def marshaller: ToResponseMarshaller[SparqlQuery]
	def shutdown(): Unit
