package se.lu.nateko.cp.meta.rdfstore.sparql.magic.fusion

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.{IRI, Value}
import org.eclipse.rdf4j.query.algebra.*

/**
  * Data object fetch pattern
  */
private[rdfstore] sealed trait DofPattern{
	final def join(other: DofPattern): DofPattern = if(this eq DofPattern.Empty) other else other match{
		case DofPattern.Empty => this
		case pdp: ProjectionDofPattern => this &: pdp
		case _ => joinInner(other)
	}
	protected def joinInner(other: DofPattern): DofPattern
}

private[rdfstore] object DofPattern{
	val Empty = PlainDofPattern(None, Map.empty, Map.empty, Nil)
}

private[rdfstore] final case class UniqueKeywordsPattern(bindingName: String, expression: Extension, pattern: DofPattern) extends DofPattern {
	override protected def joinInner(other: DofPattern): DofPattern = {
		throw new Exception("Unique keywords query cannot be joined")
	}
}

private[rdfstore] sealed trait QVar{
	def name: String
}
private[rdfstore] case class NamedVar(name: String) extends QVar
private[rdfstore] case class AnonVar(name: String) extends QVar

private[rdfstore] object QVar{
	def apply(v: Var): QVar = if(v.isAnonymous) AnonVar(v.getName) else NamedVar(v.getName)
}

private[rdfstore] final case class PlainDofPattern(
	dobjVar: Option[NamedVar],
	propPaths: Map[QVar, Seq[StatementPattern2]],
	varValues: Map[QVar, ValueInfoPattern],
	filters: Seq[ValueExpr]
) extends DofPattern{

	protected def joinInner(another: DofPattern): DofPattern = another match{

		case other: PlainDofPattern => (dobjVar, other.dobjVar) match{

			case (Some(dobj1), Some(dobj2)) if(dobj1 != dobj2) =>
				DofPattern.Empty

			case _ =>
				val newDobjVar = dobjVar.orElse(other.dobjVar)

				val newPropPaths = (Iterable.from(propPaths) ++ other.propPaths)
					.groupMapReduce(_._1)(_._2)(_ ++ _)

				val newVarValues = (Iterable.from(varValues) ++ other.varValues)
					.groupMapReduce(_._1)(_._2)(_ merge _)

				PlainDofPattern(
					newDobjVar,
					newPropPaths,
					newVarValues,
					filters ++ other.filters
				)
		}

		case lj: LeftJoinDofPattern => new LeftJoinDofPattern(join(lj.left), lj.optionals)

		case u: DofPatternUnion => new DofPatternUnion(u.subs.map(join _), u.union)

		case unexpected => throw new MatchError(unexpected)
	}

}

private[rdfstore] final case class ProjectionDofPattern(
	inner: DofPattern,
	orderBy: Option[OrderPattern],
	groupBy: Option[StatGroupByPattern],
	offset: Option[OffsetPattern],
	outer: Option[DofPattern]
) extends DofPattern {
	protected def joinInner(other: DofPattern): DofPattern = copy(
		outer = Some(outer.fold(other)(_ join other))
	)

	def &:(left: DofPattern): DofPattern = copy(
		outer = Some(outer.fold(left)(left.join))
	)
}

private[rdfstore] final class LeftJoinDofPattern(val left: DofPattern, val optionals: Seq[DofPattern]) extends DofPattern{
	protected def joinInner(other: DofPattern): DofPattern = new LeftJoinDofPattern(left.join(other), optionals)
	def joinOptional(other: DofPattern) = new LeftJoinDofPattern(left, optionals :+ other)
}

private[rdfstore] final class DofPatternUnion(val subs: Seq[DofPattern], val union: Union) extends DofPattern{
	protected def joinInner(other: DofPattern): DofPattern = other match{
		case lj: LeftJoinDofPattern =>
			new LeftJoinDofPattern(join(lj.left), lj.optionals)
		case _ =>
			new DofPatternUnion(subs.map(_.join(other)), union)
	}
}

private[rdfstore] final case class StatementPattern2(pred: IRI, sp: StatementPattern){
	assert(sp.getPredicateVar.getValue == pred, "StatementPattern's predicate value must be a specified IRI")
	def sourceVar = QVar(sp.getSubjectVar)
	def targetVar = QVar(sp.getObjectVar)
}

private[rdfstore] final case class ValueInfoPattern(vals: Option[Set[Value]], providers: Seq[TupleExpr]){
	def merge(other: ValueInfoPattern): ValueInfoPattern = {
		val newVals = (vals, other.vals) match{
			case (Some(vs1), Some(vs2)) => Some(vs1.intersect(vs2))
			case _ => vals.orElse(other.vals)
		}
		ValueInfoPattern(newVals, providers ++ other.providers)
	}
}

private[rdfstore] final case class OrderPattern(expr: Order, sortVar: NamedVar, descending: Boolean)

private[rdfstore] final class OffsetPattern(val slice: Slice){
	def offset = if(slice.hasOffset) slice.getOffset.toInt else 0
}

private[rdfstore] final class StatGroupByPattern(val countVar: String, val dobjVar: String, val groupVars: Set[String], val expr: Extension)
