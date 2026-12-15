package se.lu.nateko.cp.meta.api

import akka.http.scaladsl.marshalling.ToResponseMarshaller
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.query.BindingSet

/** @param requestId id of the HTTP request the query comes with, for logging */
case class SparqlQuery(query: String, clientId: Option[String] = None, requestId: Option[String] = None)

trait SparqlServer:
	/**
	 * Executes SPARQL SELECT, CONSTRUCT, DESCRIBE queries
	 * Serializes the query results to one of the standard formats, depending on HTTP content negotiation
	 */
	def marshaller: ToResponseMarshaller[SparqlQuery]
	def shutdown(): Unit


trait SparqlRunner:
	def evaluateGraphQuery(q: SparqlQuery): CloseableIterator[Statement]
	def evaluateTupleQuery(q: SparqlQuery): CloseableIterator[BindingSet]
