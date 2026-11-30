package se.lu.nateko.cp.meta.rdfstore.sparql.magic

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.{IRI, Resource, Value, ValueFactory}
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource
import se.lu.nateko.cp.meta.rdfstore.sparql.QueryStreaming

import StatementsEnricher.StatIter

private[rdfstore] class CpEnrichedTripleSource(base: TripleSource, enricher: StatementsEnricher) extends TripleSource{

	override def getStatements(subj: Resource, pred: IRI, obj: Value, ctxts: Resource*): StatIter =
		QueryStreaming.cancellable(enricher.enrich(base.getStatements(subj, pred, obj, ctxts*), subj, pred, obj))


	override def getValueFactory(): ValueFactory = base.getValueFactory
}
