package se.lu.nateko.cp.meta.rdfstore.sparql.index

import org.eclipse.rdf4j.model.IRI
import org.locationtech.jts.geom.Geometry
import se.lu.nateko.cp.meta.core.algo.HierarchicalBitmap.FilterRequest

import scala.language.implicitConversions

private[rdfstore] case class DataObjectFetch(filter: Filter, sort: Option[SortBy], offset: Int)

private[rdfstore] sealed trait Filter

private[rdfstore] final case class And(filters: Seq[Filter]) extends Filter
private[rdfstore] final case class Or(filters: Seq[Filter]) extends Filter
private[rdfstore] final case class Not(filter: Filter) extends Filter
private[rdfstore] object All extends Filter
private[rdfstore] object Nothing extends Filter
private[rdfstore] final case class Exists(prop: Property) extends Filter
private[rdfstore] final case class CategFilter[T <: AnyRef](category: CategProp{type ValueType = T}, values: Seq[T]) extends Filter
private[rdfstore] final case class GeneralCategFilter[T](category: CategProp{type ValueType = T}, condition: T => Boolean) extends Filter{
	override def toString = s"GeneralCategFilter($category)"
	def testUnsafe(v: AnyRef): Boolean = condition(v.asInstanceOf[category.ValueType])
}

private[rdfstore] final case class ContFilter[T](property: ContProp{type ValueType = T}, condition: FilterRequest[T]) extends Filter
private[rdfstore] object ContFilter{
	class FilterExtractor(val property: ContProp){
		def unapply(f: ContFilter[?]): Option[FilterRequest[property.ValueType]] = f match{
			case ContFilter(`property`, filtReq) => Some(filtReq.asInstanceOf[FilterRequest[property.ValueType]])
			case ContFilter(_, _) => None
		}
	}
}

private[rdfstore] final case class GeoFilter(property: GeoProp, geo: Geometry) extends Filter

private[rdfstore] case class SortBy(property: ContProp, descending: Boolean)

private[rdfstore] sealed trait Property extends java.io.Serializable{type ValueType}

private[rdfstore] sealed trait BoolProperty extends Property{type ValueType = Boolean}
private[rdfstore] case object DeprecationFlag extends BoolProperty
private[rdfstore] case object HasVarList extends BoolProperty

private[rdfstore] sealed trait ContProp extends Property

private[rdfstore] sealed trait LongProperty extends ContProp{type ValueType = Long}
private[rdfstore] sealed trait DateProperty extends LongProperty

private[rdfstore] case object FileName extends ContProp{type ValueType = String}
private[rdfstore] case object FileSize extends LongProperty
private[rdfstore] case object SamplingHeight extends ContProp{type ValueType = Float}
private[rdfstore] case object SubmissionStart extends DateProperty
private[rdfstore] case object SubmissionEnd extends DateProperty
private[rdfstore] case object DataStart extends DateProperty
private[rdfstore] case object DataEnd extends DateProperty

private[rdfstore] sealed trait GeoProp extends Property{type ValueType = Geometry}
private[rdfstore] case object GeoIntersects extends GeoProp

private[rdfstore] sealed trait CategProp extends Property{type ValueType <: AnyRef}

private[rdfstore] case object EnvriProp extends CategProp{ type ValueType = eu.icoscp.envri.Envri}
private[rdfstore] sealed trait StringCategProp extends CategProp{type ValueType = String}
private[rdfstore] sealed trait UriProperty extends CategProp{type ValueType = IRI}
private[rdfstore] sealed trait OptUriProperty extends CategProp{ type ValueType = Option[IRI]}

private[rdfstore] case object DobjUri extends UriProperty
private[rdfstore] case object Spec extends UriProperty
private[rdfstore] case object Station extends OptUriProperty
private[rdfstore] case object Site extends OptUriProperty
private[rdfstore] case object Submitter extends UriProperty
private[rdfstore] case object VariableName extends StringCategProp
private[rdfstore] case object Keyword extends StringCategProp

private[rdfstore] object Property{
	import scala.deriving.Mirror.SumOf
	import scala.compiletime.{erasedValue, summonInline}
	type ConcreteProp = Property & Singleton
	/** TODO ATTENTION Fragile code. findSubSingletons should be re-written to support automatic discovery of all singletons
	 * inheriting from Property. Then the explicit listing will not be needed.*/
	val allConcrete: Set[ConcreteProp] = {
		val specials: Iterable[ConcreteProp] = Iterable(FileName, FileSize, SamplingHeight, EnvriProp)
		Iterable(
			findSubSingletons[StringCategProp],
			findSubSingletons[UriProperty],
			findSubSingletons[OptUriProperty],
			findSubSingletons[BoolProperty],
			findSubSingletons[DateProperty],
			specials
		).flatten.toSet
	}

	private inline def findSubSingletons[T](using m: SumOf[T]): List[T & Singleton] =
		getSingles[m.MirroredElemTypes, m.MirroredType]

	private inline def getSingles[MET <: Tuple, T]: List[T & Singleton] = {
		inline erasedValue[MET] match{
			case _: EmptyTuple => Nil
			case _: (t *: ts) => summonInline[ValueOf[t]].value.asInstanceOf[T & Singleton] :: getSingles[ts, T]
		}
	}
}
