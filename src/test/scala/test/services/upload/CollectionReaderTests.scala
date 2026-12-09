package se.lu.nateko.cp.meta.test.services.upload

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.{IRI, Value}
import org.eclipse.rdf4j.model.vocabulary.{RDF, RDFS, XSD}
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.core.crypto.Sha256Sum
import se.lu.nateko.cp.meta.core.data.{References, StaticCollection, flattenToSeq}
import se.lu.nateko.cp.meta.services.upload.CollectionReader
import se.lu.nateko.cp.meta.utils.Validated
import UploadTestFixture.{given, *}

class CollectionReaderTests extends AnyFunSpec{

	/** Reads back a collection whose rdfs:seeAlso points at `docs`; only the `registered` docs exist as document objects. */
	private def readColl(docs: Seq[Sha256Sum], registered: Seq[Sha256Sum]): Validated[StaticCollection] = withStore{ s =>
		import s.*
		val coll = vocab.getCollection(hash)
		val org = factory.createIRI(organization.toString)
		def st(subj: IRI, pred: IRI, obj: Value) = factory.createStatement(subj, pred, obj)
		val collStatements = Seq(
			st(coll, RDF.TYPE, meta.collectionClass),
			st(coll, meta.dcterms.title, vocab.lit("Collection")),
			st(coll, meta.dcterms.creator, org),
			st(org, meta.hasName, vocab.lit("Test organization"))
		) ++ docs.map(doc => st(coll, RDFS.SEEALSO, vocab.getStaticObject(doc)))
		val docStatements = registered.flatMap{ doc =>
			val docIri = vocab.getStaticObject(doc)
			Seq(
				st(docIri, RDF.TYPE, meta.docObjectClass),
				st(docIri, meta.hasName, vocab.lit(s"${doc.id}.pdf")),
				st(docIri, meta.hasSha256sum, vocab.lit(doc.base64, XSD.BASE64BINARY))
			)
		}
		server.addAll(collStatements ++ docStatements).get
		accessGlobal(CollectionReader(meta, _ => References.empty).fetchStaticColl(coll, Some(hash)))
	}

	it("reads none, one or several rdfs:seeAlso documentation objects back"){
		for (docs <- Seq(Nil, Seq(previous), Seq(previous, other))) withClue(s"docs=$docs: "){
			val res = readColl(docs, registered = docs)
			assert(res.errors.isEmpty)
			val documentation = res.result.get.documentation
			documentation match
				case None => assert(docs.isEmpty)
				case Some(Left(_)) => assert(docs.size == 1)
				case Some(Right(_)) => assert(docs.size > 1)
			// the store does not guarantee the order of rdfs:seeAlso values
			val read = documentation.flattenToSeq
			assert(read.map(_.hash).toSet == docs.toSet)
			assert(read.map(_.name).toSet == docs.map(d => s"${d.id}.pdf").toSet)
		}
	}

	it("reports a documentation object that cannot be loaded"){
		val res = readColl(Seq(previous, other), registered = Seq(previous))
		assert(res.errors.nonEmpty, "an unloadable documentation object must produce an error")
		// the collection itself is still returned, with the loadable documentation only
		assert(res.result.map(_.documentation.flattenToSeq.map(_.hash)) == Some(Seq(previous)))
	}
}
