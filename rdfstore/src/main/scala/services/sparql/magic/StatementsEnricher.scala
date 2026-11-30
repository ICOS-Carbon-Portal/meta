package se.lu.nateko.cp.meta.services.sparql.magic

import scala.language.unsafeNulls

import org.eclipse.rdf4j.common.iteration.{CloseableIteration, EmptyIteration, SingletonIteration, UnionIteration}
import org.eclipse.rdf4j.model.{IRI, Resource, Statement, Value}
import org.eclipse.rdf4j.repository.sparql.federation.CollectionIteration
import org.eclipse.rdf4j.sail.SailException
import se.lu.nateko.cp.meta.services.derived.DerivedTriplesService

import scala.jdk.CollectionConverters.SeqHasAsJava

class StatementsEnricher(derived: DerivedTriplesService) {
	import StatementsEnricher.StatIter

	private def empty: StatIter = new EmptyIteration

	def enrich(base: StatIter, subj: Resource, pred: IRI, obj: Value): StatIter = {
		try
			val extras = getExtras(subj, pred, obj)
			if(!extras.hasNext) base else UnionIteration(base, extras)
		catch case err =>
			throw SailException(err.getMessage, err)
	}

	private def getExtras(subj: Resource, pred: IRI, obj: Value): StatIter = {
		if(subj == null || obj != null) empty //lookup by magic values/predicates not possible
		else if(pred == null) {
			val extras = derived.getStatements(subj)
			if(extras.isEmpty) empty else new CollectionIteration(extras.asJava)
		}
		else if(!derived.isDerived(pred)) empty //not a magic predicate
		else derived.getStatement(subj, pred).fold(empty)(new SingletonIteration(_))
	}
}

object StatementsEnricher{
	type StatIter = CloseableIteration[? <: Statement]
}
