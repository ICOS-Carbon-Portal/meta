package se.lu.nateko.cp.meta.test.services.upload

import scala.language.unsafeNulls

import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.DataObjectDto
import se.lu.nateko.cp.meta.services.UploadUserErrorException
import se.lu.nateko.cp.meta.services.upload.StatementsProducer
import se.lu.nateko.cp.meta.core.crypto.Sha256Sum
import se.lu.nateko.cp.meta.core.data.OptionalOneOrSeq
import org.eclipse.rdf4j.model.vocabulary.RDFS
import UploadTestFixture.{given, *}

class StatementsProducerTests extends AnyFunSpec{
	it("generates document metadata and submission provenance, preserving author order"){
		withStore{ s =>
			import s.*
			val authors = Seq(organization, java.net.URI("https://example.org/second-author"))
			val dto = document.copy(title = Some("Report"), description = Some("Description"), authors = authors)
			val producer = StatementsProducer(vocab, meta)
			val before = java.time.Instant.now()
			val statements = server.access(producer.getObjStatements(dto, organization))
			val after = java.time.Instant.now()
			val submission = vocab.getSubmission(hash)
			val expected = fixture("statements", "document")
			val timestamps = statements.filter(_.getPredicate == meta.prov.startedAtTime)
			assert(timestamps.size == 1)
			assert(timestamps.head.getSubject == submission)
			val started = java.time.Instant.parse(timestamps.head.getObject.stringValue)
			assert(!started.isBefore(before) && !started.isAfter(after))
			assert(statements.filterNot(timestamps.contains).toSet == expected)
			assert(statements.size == expected.size + 1)
		}
	}

	// Several authors (ordered sequence) are covered by the document fixture above.
	it("uses direct contributor links without a sequence for zero or one author"){
		withStore{ s =>
			val producer = StatementsProducer(s.vocab, s.meta)
			val obj = s.vocab.getStaticObject(hash)
			for (authors <- Seq(Nil, Seq(organization))) {
				val result = producer.getContribStatements(s.meta.dcterms.creator, authors, obj, fail("sequence requested")).toSeq
				assert(result.map(_.getObject) == authors.map(a => s.factory.createIRI(a.toString)))
			}
		}
	}

	it("links full replacements directly and partial replacements through a shared collection"){
		withStore{ s =>
			import s.*
			val producer = StatementsProducer(vocab, meta)
			val coll = vocab.getNextVersionColl(previous)
			val replacement = document.copy(isNextVersionOf = Some(Left(previous)))
			val direct = server.access(producer.getObjStatements(replacement, organization))
			assert(fixture("statements", "direct-replacement").subsetOf(direct.toSet))
			val partial = replacement.copy(references = Some(references.copy(partialUpload = Some(true))))
			val first = server.access(producer.getObjStatements(partial, organization))
			assert(first.filter(_.getSubject == coll).toSet == fixture("statements", "partial-first"))
			assert(!fixture("statements", "direct-replacement").subsetOf(first.toSet))
			loadFixture("statements", "partial-existing")
			val subsequent = server.access(producer.getObjStatements(partial, organization))
			assert(subsequent.filter(_.getSubject == coll).toSet == fixture("statements", "partial-subsequent"))
			intercept[UploadUserErrorException]{
				server.access(producer.getObjStatements(partial.copy(isNextVersionOf = Some(Right(Seq(previous, other)))), organization))
			}
		}
	}

	it("generates station acquisition metadata, trims keywords, and includes only future moratoria"){
		withStore{ s =>
			import s.*
			val producer = StatementsProducer(vocab, meta)
			val future = java.time.Instant.now().plusSeconds(86400)
			for ((keywords, moratorium, expectedKeywords, hasMoratorium) <- Seq(
				(Some(Seq(" CO2 ", "", "  ", "temperature")), Some(future), Some("CO2,temperature"), true),
				(Some(Seq("", "  ")), Some(java.time.Instant.EPOCH), None, false),
				(None, None, None, false)
			)) {
				val dto = dataObject.copy(references = Some(references.copy(keywords = keywords, moratorium = moratorium)))
				val statements = server.access(producer.getObjStatements(dto, organization))
				assert(fixture("statements", "station-acquisition").subsetOf(statements.toSet))
				assert(statements.filter(_.getPredicate == meta.hasKeywords).map(_.getObject.stringValue) == expectedKeywords.toSeq)
				val embargo = statements.filter(_.getPredicate == meta.prov.endedAtTime)
				assert(embargo == (if hasMoratorium then Seq(factory.createStatement(vocab.getSubmission(hash), meta.prov.endedAtTime, vocab.lit(future))) else Nil))
			}
		}
	}

	it("generates collection membership, provenance, and previous-version links"){
		withStore{ s =>
			import s.*
			val coll = vocab.getCollection(hash)
			val member = java.net.URI(vocab.getStaticObject(other).stringValue)
			val dto = se.lu.nateko.cp.meta.StaticCollectionDto("test", Seq(member), "Collection", Some("Description"),
				Some(Left(previous)), None, Some(Left(other)), None)
			val statements = StatementsProducer(vocab, meta).getCollStatements(dto, coll, organization)
			val expected = fixture("statements", "collection")
			assert(statements.toSet == expected)
			assert(statements.size == expected.size)
		}
	}

	it("links the collection to none, one or several documentation objects via rdfs:seeAlso"){
		withStore{ s =>
			import s.*
			val coll = vocab.getCollection(hash)
			val producer = StatementsProducer(vocab, meta)
			for ((docs, expected) <- Seq[(OptionalOneOrSeq[Sha256Sum], Set[Sha256Sum])](
				(None, Set()),
				(Some(Left(previous)), Set(previous)),
				(Some(Right(Seq(previous, other))), Set(previous, other))
			)) withClue(s"docs=$docs: "){
				val dto = se.lu.nateko.cp.meta.StaticCollectionDto("test", Nil, "Collection", None, None, None, docs, None)
				val seeAlso = producer.getCollStatements(dto, coll, organization).filter(_.getPredicate == RDFS.SEEALSO)
				assert(seeAlso.forall(_.getSubject == coll))
				assert(seeAlso.size == expected.size)
				assert(seeAlso.map(_.getObject).toSet == expected.map(vocab.getStaticObject))
			}
		}
	}

	it("links the production to none, one or several documentation objects via rdfs:seeAlso"){
		def toDobjDto(docs: OptionalOneOrSeq[Sha256Sum]): DataObjectDto = dataObject.specificInfo match
			// see ScopedValidatorTests.scala:89
			case Right(stationTs) => dataObject.copy(specificInfo = Right(stationTs.copy(production = Some(production(docs)))))
			case Left(_) => throw IllegalStateException("dataObject fixture is expected to be a station time series")
		withStore{ s =>
			import s.*
			val producer = StatementsProducer(vocab, meta)
			val productionUri = vocab.getProduction(hash)
			for ((docs, expected) <- Seq[(OptionalOneOrSeq[Sha256Sum], Set[Sha256Sum])](
				(None, Set()),
				(Some(Left(previous)), Set(previous)),
				(Some(Right(Seq(previous, other))), Set(previous, other))
			)) withClue(s"docs=$docs: "){
				val statements = server.access(producer.getObjStatements(toDobjDto(docs), organization))
				val seeAlso = statements.filter(_.getPredicate == RDFS.SEEALSO)
				assert(seeAlso.forall(_.getSubject == productionUri))
				assert(seeAlso.size == expected.size)
				assert(seeAlso.map(_.getObject).toSet == expected.map(vocab.getStaticObject))
			}
		}
	}
}
