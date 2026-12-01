package se.lu.nateko.cp.meta.rdfstore.sparql.magic.fusion

import scala.language.unsafeNulls

import org.eclipse.rdf4j.query.algebra.TupleExpr
import se.lu.nateko.cp.meta.rdfstore.sparql.index.DataObjectFetch.DobjUri

import scala.jdk.CollectionConverters.CollectionHasAsScala

import PatternFinder.*
import QueryTreeOps.earlierEvaluatedNodesInSameQuery

object EarlyDobjInitSearch{

	val search: TopNodeSearch[Unit] = takeNode
		.ifIs[DataObjectFetchNode]
		.recursive
		.thenSearch{dofn =>
			val earlyVarNames = earlierEvaluatedNodesInSameQuery(dofn).collect{
				case expr: TupleExpr => expr.getBindingNames.asScala
			}.flatten
			if(earlyVarNames.contains(dofn.varNames(DobjUri))) Some(())
			else None
		}

	def hasEarlyDobjInit(query: TupleExpr): Boolean = search(query).isDefined

}
