package se.lu.nateko.cp.meta.rdfstore

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.{IRI, ValueFactory}
import se.lu.nateko.cp.meta.api.{DerivedMetadata, DerivedMetadataResponse, DerivedMetadataResult}
import se.lu.nateko.cp.meta.rdfstore.citation.CitationProvider

import java.net.URI

private[rdfstore] final class DerivedMetadataService private (
	factory: ValueFactory,
	resolveIri: IRI => DerivedMetadataResult,
	dropCache: String => Boolean
):

	def resolve(resource: IRI): DerivedMetadataResult = resolveIri(resource)

	private[rdfstore] def resolve(resources: Seq[URI]): DerivedMetadataResponse =
		val results = resources.map: uri =>
			try resolve(factory.createIRI(uri.toString))
			catch case err: IllegalArgumentException =>
				DerivedMetadataResult(uri, "invalid", None)
		DerivedMetadataResponse(version = 1, results)

	private[rdfstore] def dropDoiCache(doi: String): Boolean = dropCache(doi)

private[rdfstore] object DerivedMetadataService:
	def apply(citations: CitationProvider): DerivedMetadataService =
		new DerivedMetadataService(citations.metaVocab.factory, resource =>
			val uri = new URI(resource.stringValue)
			val found = citations.getDerivedCitation(resource)
			found.result match
				case None => DerivedMetadataResult(uri, "notFound", None)
				case Some(derived) =>
					val metadata = DerivedMetadata(
						uri, derived.references, derived.citationString, derived.licence, found.errors, Some(derived.remoteCitation)
					)
					DerivedMetadataResult(uri, "ready", Some(metadata))
		, doi =>
			se.lu.nateko.cp.doi.Doi.parse(doi).toOption.exists: parsed =>
				citations.doiCiter.dropCache(parsed)
				true
		)
