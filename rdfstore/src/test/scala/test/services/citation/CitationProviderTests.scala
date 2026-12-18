package se.lu.nateko.cp.meta.test.services.citation

import scala.language.unsafeNulls

import akka.actor.ActorSystem
import org.eclipse.rdf4j.model.IRI
import org.scalatest.funspec.AsyncFunSpec
import se.lu.nateko.cp.meta.api.PidFactory
import se.lu.nateko.cp.meta.rdfstore.CitationProviderConfig
import se.lu.nateko.cp.meta.services.citation.CitationProvider
import se.lu.nateko.cp.meta.services.external.{ExternalObjFetcher, ExternalProviders}
import se.lu.nateko.cp.meta.test.TestConfig
import se.lu.nateko.cp.meta.test.services.sparql.regression.{CitationClientDummy, TestDb}

import scala.concurrent.Future

@tags.DbTest
class CitationProviderTests extends AsyncFunSpec {

	private lazy val db = TestDb()

	private lazy val citer = {
		given ActorSystem = ActorSystem("CitationProviderTests")
		val metaConf = TestConfig.metaConfig
		val upload = metaConf.dataUploadService
		new CitationProvider(
			db.repo,
			CitationClientDummy,
			metaConf.core,
			CitationProviderConfig.getLenses(metaConf.instanceServers, upload),
			new PidFactory(upload.handle.baseUrl, upload.handle.prefix),
			new ExternalObjFetcher(ExternalProviders(upload.externalProviders))
		)
	}

	private def allOfClass(className: String): Future[Seq[IRI]] = {
		val query = s"""prefix cpmeta: <http://meta.icos-cp.eu/ontologies/cpmeta/>
			select ?s where{ ?s a cpmeta:$className } order by ?s"""
		db.runSparql(query).map(_.toIndexedSeq.map(_.getValue("s").asInstanceOf[IRI]))
	}

	/** The magic SPARQL predicates cpmeta:hasCitationString and dcterms:license, when queried on their own,
	  * are served by CitationProvider.getCitation and getLicence, while cpmeta:hasBiblioInfo and the landing
	  * pages use the citation and licence in the references. These should agree.
	  */
	describe("citation and licence resolves the same citation and licence as the references for every "){
		Seq("DataObject", "DocumentObject", "Collection").foreach{className =>
			it(s"$className"){
				allOfClass(className).map{iris =>
					assert(iris.nonEmpty, s"no cpmeta:$className in the regression fixtures")
					iris.foreach{iri =>
						citer.getReferences(iri).foreach{refs =>
							val citation = citer.getCitation(iri).orElse(refs.citationString)
							val licence = citer.getLicence(iri).orElse(refs.licence)
							assert(citation === refs.citationString, s"citation of $iri")
							assert(licence === refs.licence, s"licence of $iri")
						}
					}
					succeed
				}
			}
		}
	}

	/** When the references of an item cannot be produced, querying the magic predicates without a bound
	  * predicate (or via cpmeta:hasBiblioInfo) yields nothing, so the citation and licence served for the
	  * bound predicates should be absent too.
	  */
	describe("citation and licence are absent when the references are absent for every "){
		Seq("DataObject", "DocumentObject", "Collection").foreach{className =>
			it(s"$className"){
				allOfClass(className).map{iris =>
					assert(iris.nonEmpty, s"no cpmeta:$className in the regression fixtures")
					iris.filter(citer.getReferences(_).isEmpty).foreach{iri =>
						assert(citer.getCitation(iri) === None, s"citation of $iri")
						assert(citer.getLicence(iri) === None, s"licence of $iri")
					}
					succeed
				}
			}
		}
	}
}
