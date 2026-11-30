package se.lu.nateko.cp.meta.services.derived

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.{IRI, Resource, Statement, Value, ValueFactory}
import se.lu.nateko.cp.meta.core.data.{Licence, References}
import se.lu.nateko.cp.meta.services.citation.CitationProvider
import se.lu.nateko.cp.meta.utils.rdf4j.{createStringLiteral, toRdf}
import spray.json.*
import se.lu.nateko.cp.meta.core.data.JsonSupport.given

case class DerivedInfo(
	references: Option[References],
	citationString: Option[String],
	licence: Option[Licence]
)

/**
 * Computes the "magic" triples that are not stored in the triplestore,
 * but derived on the fly (bibliographic info, citation string, licence).
 * Independent from the SPARQL machinery, to be usable by other APIs too.
 */
class DerivedTriplesService(citer: CitationProvider):
	import citer.metaVocab
	private given factory: ValueFactory = metaVocab.factory

	val predicates: Seq[IRI] = Seq(metaVocab.hasBiblioInfo, metaVocab.hasCitationString, metaVocab.dcterms.license)

	def isDerived(pred: IRI): Boolean = predicates.contains(pred)

	/** Computes all the derived info for a resource, looking up the references only once */
	def getAll(subj: Resource): DerivedInfo =
		val refs = citer.getReferences(subj)
		DerivedInfo(refs, refs.flatMap(_.citationString), refs.flatMap(_.licence))

	/** All derived triples for a resource */
	def getStatements(subj: Resource): Seq[Statement] =
		val info = getAll(subj)
		Seq(
			metaVocab.hasBiblioInfo -> info.references.map(biblioInfoValue),
			metaVocab.hasCitationString -> info.citationString.map(factory.createStringLiteral),
			metaVocab.dcterms.license -> info.licence.map(licenceValue)
		).flatMap: (pred, vOpt) =>
			vOpt.map(factory.createStatement(subj, pred, _))

	/** A single derived triple; `None` if `pred` is not a derived predicate or no value could be derived */
	def getStatement(subj: Resource, pred: IRI): Option[Statement] =
		getValue(subj, pred).map(factory.createStatement(subj, pred, _))

	private def getValue(subj: Resource, pred: IRI): Option[Value] =
		if pred == metaVocab.hasBiblioInfo then citer.getReferences(subj).map(biblioInfoValue)
		else if pred == metaVocab.hasCitationString then citer.getCitation(subj).map(factory.createStringLiteral)
		else if pred == metaVocab.dcterms.license then citer.getLicence(subj).map(licenceValue)
		else None

	private def biblioInfoValue(refs: References): Value =
		factory.createStringLiteral(refs.toJson.compactPrint)

	private def licenceValue(lic: Licence): Value = lic.url.toRdf

end DerivedTriplesService
