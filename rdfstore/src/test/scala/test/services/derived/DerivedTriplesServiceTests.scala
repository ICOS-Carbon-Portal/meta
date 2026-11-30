package se.lu.nateko.cp.meta.test.services.derived

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.{IRI, Value}
import org.eclipse.rdf4j.query.BindingSet
import org.scalatest.funspec.AsyncFunSpec
import se.lu.nateko.cp.meta.test.services.sparql.regression.TestDb

import scala.concurrent.Future

@tags.DbTest
class DerivedTriplesServiceTests extends AsyncFunSpec {

	lazy val db = TestDb()
	private def f = db.repo.getValueFactory
	private def service = db.derivedTriples

	private val dobjWithDoi = "https://meta.icos-cp.eu/objects/7ohkrsfAN-rj2hqoe3oo2ciR"
	private val dobjNoDoi = "https://meta.icos-cp.eu/objects/hoidzqcaqmCU3mOZ435r2crG"
	private val document = "https://meta.icos-cp.eu/objects/5stgMTshDNdDe_Y8obQOpe0u"
	private val collection = "https://meta.icos-cp.eu/collections/CkSE78VzQ3bmHBtkMLt4ogJy"
	private val station = "http://meta.icos-cp.eu/resources/stations/AS_GAT"

	private val citable = Seq(dobjWithDoi, dobjNoDoi, document, collection)

	private def sparqlRows[T](query: String)(extract: BindingSet => T): Future[Set[T]] =
		db.runSparql(query).map: rows =>
			try rows.map(extract).toSet finally rows.close()

	private def sparqlPredObjs(subj: String): Future[Set[(Value, Value)]] =
		sparqlRows(s"select ?p ?o where{ <$subj> ?p ?o }")(bs => bs.getValue("p") -> bs.getValue("o"))

	private def sparqlObjs(subj: String, pred: IRI): Future[Set[Value]] =
		sparqlRows(s"select ?o where{ <$subj> <$pred> ?o }")(_.getValue("o"))

	describe("DerivedTriplesService"):

		for subj <- citable :+ station do
			it(s"gives the same triples as SPARQL with unbound predicate for $subj"):
				sparqlPredObjs(subj).map: sparqlRes =>
					val fromSparql = sparqlRes.filter((p, _) => service.predicates.contains(p))
					val fromService = service.getStatements(f.createIRI(subj))
						.map(st => st.getPredicate -> st.getObject).toSet
					assert(fromService === fromSparql)

			it(s"gives the same triples as SPARQL with bound predicate for $subj"):
				val subjIri = f.createIRI(subj)
				Future.traverse(service.predicates): pred =>
					sparqlObjs(subj, pred).map: fromSparql =>
						val fromService = service.getStatement(subjIri, pred).map(_.getObject).toSet
						assert(fromService === fromSparql, s"mismatch for predicate $pred")
				.map(_ => succeed)

		it("derives all the triples for a data object"):
			val preds = service.getStatements(f.createIRI(dobjNoDoi)).map(_.getPredicate)
			assert(preds === service.predicates)

		it("derives triples for every citable item when the predicate is bound"):
			for subj <- citable; pred <- service.predicates.tail do
				assert(service.getStatement(f.createIRI(subj), pred).isDefined, s"nothing derived for $subj $pred")
			succeed

		it("derives nothing for non-citable resources"):
			assert(service.getStatements(f.createIRI(station)).isEmpty)

		it("does not consider ordinary predicates derived"):
			assert(!service.isDerived(f.createIRI("http://purl.org/dc/terms/title")))
}
