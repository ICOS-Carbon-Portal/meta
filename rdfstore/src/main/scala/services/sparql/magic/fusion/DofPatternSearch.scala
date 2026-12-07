package se.lu.nateko.cp.meta.services.sparql.magic.fusion

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.query.algebra.*
import se.lu.nateko.cp.meta.services.CpmetaVocab
import se.lu.nateko.cp.meta.utils.asOptInstanceOf
import se.lu.nateko.cp.meta.utils.rdf4j.*

import scala.jdk.CollectionConverters.IterableHasAsScala

import DofPattern.*
import DofPatternSearch.*
import StatsFetchPatternSearch.*

private[magic] class DofPatternSearch(meta: CpmetaVocab){

	def find(e: TupleExpr): DofPattern = mergeProjectionPatterns(find0(e))

	private def find0(e: TupleExpr): DofPattern = e match{

		case sp: StatementPattern =>
			val pred = sp.getPredicateVar
			if(pred.isAnonymous && pred.hasValue) pred.getValue match{

				case iri: IRI =>
					val obj = sp.getObjectVar
					val subj = sp.getSubjectVar
					val subjVar = QVar(subj)

					val varVals = if(obj.hasValue) Map(
						QVar(obj) -> ValueInfoPattern(
							Some(Set(obj.getValue)),
							Seq(sp)
						)
					) else Map.empty[QVar, ValueInfoPattern]

					DofPattern.Empty.copy(
						dobjVar = Some(subjVar).collect{case nv: NamedVar if iri === meta.hasObjectSpec => nv},
						propPaths = Map(subjVar -> Seq(StatementPattern2(iri, sp))),
						varValues = varVals
					)

				case _ => DofPattern.Empty
			} else DofPattern.Empty

		case bsa: BindingSetAssignment => bsa.getBindingNames.asScala.toList match{

			case varName :: Nil =>
				val values = bsa.getBindingSets().asScala.map(_.getValue(varName)).toSet
				val vif = ValueInfoPattern(Some(values), Seq(bsa))
				DofPattern.Empty.copy(varValues = Map(NamedVar(varName) -> vif))

			case _ => DofPattern.Empty
		}

		case join: Join =>
			find0(join.getLeftArg).join(find0(join.getRightArg))

		case union: Union => new DofPatternUnion(
			subs = Seq(find0(union.getLeftArg), find0(union.getRightArg)).flatMap{
				case inner: DofPatternUnion => inner.subs
				case other => Seq(other)
			},
			union
		)

		case leftJoin: LeftJoin =>
			val rightPatt = find0(leftJoin.getRightArg)
			find0(leftJoin.getLeftArg) match{
				case lj: LeftJoinDofPattern => lj.joinOptional(rightPatt)
				case other => other.join(new LeftJoinDofPattern(DofPattern.Empty, Seq(rightPatt)))
			}

		case filter: Filter =>
			DofPattern.Empty.copy(filters = Seq(filter.getCondition)).join(find0(filter.getArg))

		case slice: Slice => find0(slice.getArg) match{
			case pdofp: ProjectionDofPattern =>
				if(!slice.hasOffset) pdofp else {
					val newOffset = if (pdofp.offset.isEmpty) Some(new OffsetPattern(slice)) else None
					pdofp.copy(offset = newOffset)
				}
			case other => other
		}

		case root: QueryRoot => find0(root.getArg)

		case proj: Projection => find0(proj.getArg) match{
			case pdofp: ProjectionDofPattern => pdofp
			case any => ProjectionDofPattern(any, None, None, None, None)
		}

		case order: Order =>
			val inner = find0(order.getArg)

			val opOpt: Option[OrderPattern] = {
				val elems = order.getElements
				if(elems.size == 1){
					val elem = elems.get(0)
					Option(elem.getExpr).collect{case v: Var => QVar(v)}
						.collect{
							case nv: NamedVar => OrderPattern(order, nv, !elem.isAscending)
						}
				} else None
			}
			opOpt.fold(inner)(op => ProjectionDofPattern(inner, Some(op), None, None, None))

		case ext: Extension if ext.getArg.isInstanceOf[SingletonSet] =>
			ext.getElements.asScala.toSeq match {
				case Seq(elem) => elem.getExpr match{
					case vc: ValueConstant =>
						val vif = ValueInfoPattern(Some(Set(vc.getValue)), Seq(ext))
						DofPattern.Empty.copy(varValues = Map(NamedVar(elem.getName) -> vif))

					case _ => DofPattern.Empty
				}
				case _ => DofPattern.Empty
			}

		case DistinctKeywordsExtension(bindingName, ext) =>
			UniqueKeywordsPattern(bindingName, ext, find0(ext.getArg()))

		case ext: Extension =>
			val groupByOpt = for(
				(countVar, dobjCandVar) <- singleCountExtension(ext);
				group <- ext.getArg.asOptInstanceOf[Group];
				grpVars = group.getGroupBindingNames.asScala.toSet;
				countedVar <- singleVarCountGroup(group)
					if (countedVar == dobjCandVar) && (grpVars.size == 3 || grpVars.size == 4);
				_ = countedVar //to prevent spurious unused warning, see https://github.com/scala/bug/issues/10287
			) yield {
				val statGbPatt = Some(new StatGroupByPattern(countVar, dobjCandVar, grpVars, ext))

				def mergeWithInner(patt: DofPattern): DofPattern = patt match{
					case pdp @ ProjectionDofPattern(_, _, _, _, None) => pdp.groupBy match{
						case None => pdp.copy(groupBy = statGbPatt)
						case Some(_) => pdp
					}
					case pdp @ ProjectionDofPattern(_, _, _, _, Some(outer)) =>
						pdp.copy(outer = Some(mergeWithInner(outer)))
					case inner =>
						ProjectionDofPattern(inner, None, statGbPatt, None, None)
				}
				mergeWithInner(find0(group.getArg))
			}
			groupByOpt.getOrElse(find0(ext.getArg))

		case grp: Group =>
			find0(grp.getArg)

		case dist: Distinct =>
			find0(dist.getArg)

		case _ => DofPattern.Empty

	}
}

private[magic] object DofPatternSearch{
	private final case class DistinctKeywordsExtension(bindingName: String, ext: Extension)
	private object DistinctKeywordsExtension {
		def unapply(expr: TupleExpr): Option[DistinctKeywordsExtension] = {
			expr match {
				case ext: Extension => findDistinctKeywordsBinding(ext).map(bindingName =>
						DistinctKeywordsExtension(bindingName, ext)
					)
				case _ => None
			}
		}

		private def findDistinctKeywordsBinding(ext: Extension): Option[String] = {
			ext.getElements().asScala.headOption.flatMap(elem =>
				elem.getExpr() match {
					case f: FunctionCall if f.getURI() == "http://meta.icos-cp.eu/ontologies/cpmeta/distinct_keywords" => {
						Some(elem.getName())
					}
					case _ =>
						None
				}
			)
		}
	}

	private def mergeProjectionPatterns(patt: DofPattern): DofPattern = patt match{

		case pdp @ ProjectionDofPattern(inner: ProjectionDofPattern, _, _, _, None) =>
			mergeProjectionPatterns(pdp.copy(inner = DofPattern.Empty) join inner)

		case pdp @ ProjectionDofPattern(_, _, _, _, Some(outer)) =>
			pdp.copy(outer = Some(mergeProjectionPatterns(outer)))

		case other => other

	}

}
