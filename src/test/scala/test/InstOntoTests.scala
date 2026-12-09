package se.lu.nateko.cp.meta.test

import org.eclipse.rdf4j.model.{IRI, Value}
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.query.parser.sparql.SPARQLParser
import org.eclipse.rdf4j.query.parser.ParsedTupleQuery
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.instanceserver.{InstanceServer, Rdf4jInstanceServer}
import se.lu.nateko.cp.meta.onto.{toAsciiEquivalent, InstOnto, Onto}
import se.lu.nateko.cp.meta.utils.rdf4j.Loading
import scala.jdk.CollectionConverters.SetHasAsScala

import java.net.URI

class InstOntoTests extends AnyFunSpec{

	val onto = new Onto(TestConfig.owlOnto)
	val instOnto = new InstOnto(TestConfig.instServer, onto)
	val stationClassUri = new URI(TestConfig.ontUri + "Station")
	private def parseTupleQuery(query: String): ParsedTupleQuery =
		(new SPARQLParser).parseQuery(query, null) match
			case parsed: ParsedTupleQuery => parsed
			case other => fail(s"Expected ParsedTupleQuery, got ${other.getClass.getSimpleName}")

	describe("getIndividual"){

		it("constructs display name for Membership individual"){
			val uri = new URI(TestConfig.instOntUri + "atcDirector")
			val indInfo = instOnto.getIndividual(uri)
			
			assert(indInfo.resource.displayName === "Director at Atmosphere Thematic Centre")
		}
		
	}

	describe("getRangeValues"){

		it("lists LatLonBox instances as range values of hasSpatialCoverage (on Station class instances)"){
			val stationClass = new URI(TestConfig.ontUri + "Station")
			val spatialCovProp = new URI(TestConfig.ontUri + "hasSpatialCoverage")
			val globalBox = new URI(TestConfig.instOntUri + "globalLatLonBox")
			val range = instOnto.getRangeValues(stationClass, spatialCovProp)
			assert(range.map(_.uri).contains(globalBox))
		}
	}

	describe("getIndividualsSparql"){
		it("includes basic query structure and common projected properties"){
			val query = instOnto.getIndividualsSparql(stationClassUri, None)
			val parsed = parseTupleQuery(query)
			val bindingNames = parsed.getTupleExpr.nn.getBindingNames.nn.asScala

			assert(bindingNames.contains("s"))
			assert(bindingNames.contains("label"))
			assert(bindingNames.contains("comment"))
			assert(bindingNames.contains("seeAlso"))
			assert(query.contains(s"?s rdf:type <$stationClassUri> ."))
			assert(query.contains("ORDER BY ?s"))
		}

		it("includes subject prefix filter when provided"){
			val prefix = new URI("http://meta.icos-cp.eu/")
			val query = instOnto.getIndividualsSparql(stationClassUri, Some(prefix))
			parseTupleQuery(query)

			assert(query.contains(s"""FILTER(STRSTARTS(STR(?s), "$prefix"))"""))
		}

		it("omits subject prefix filter when not provided"){
			val query = instOnto.getIndividualsSparql(stationClassUri, None)
			parseTupleQuery(query)

			assert(!query.contains("STRSTARTS(STR(?s),"))
		}
	}

	val metaResourcesPeopleStr = "http://meta.icos-cp.eu/resources/people/"

	describe("toAsciiEquivalent") {

		it("normalizes strings without special characters"){
			assert(toAsciiEquivalent("").equals(""))
			assert(toAsciiEquivalent("test").equals("test"))
		}
		it("normalizes strings containing accented characters"){
			assert(toAsciiEquivalent("tést").equals("test"))
			assert(toAsciiEquivalent("èàóṕåñ").equals("eaopan"))
		}
		it("normalizes strings containing characters with diacritics other than accents"){
			assert(toAsciiEquivalent("œæøđł").equals("oeaeodl"))
			assert(toAsciiEquivalent("å_ö_é_ñ_æ_ø").equals("a_o_e_n_ae_o"))
		}
		it("leaves percent-encoded strings unchanged"){
			val uriStr = metaResourcesPeopleStr+"J%C3%B6rg%20M%C3%BCller"
			assert(toAsciiEquivalent(uriStr) == uriStr)
		}

	}

	describe("isUriFree") {

		it("accepts an individual that contains accented characters and spaces"){
			val uriStr = metaResourcesPeopleStr+"tést æç1"
			assert(instOnto.isUriFree(uriStr))
		}
		it("does not accept an individual that contains cyrillic characters"){
			val uriStr = metaResourcesPeopleStr+"Привет мир"
			assert(!instOnto.isUriFree(uriStr))
		}
		it("does not accept an individual that contains chinese characters"){
			val uriStr = metaResourcesPeopleStr+"你好世界"
			assert(!instOnto.isUriFree(uriStr))
		}

	}
	
	describe("createIndividual") {
		
		val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"

		it("creates an individual without the accented characters and spaces"){
			val uriStr = metaResourcesPeopleStr+"tést æç2"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"test_aec2")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"test_aec2"))
		}
		it("creates 'Strasse' individual"){
			val uriStr = metaResourcesPeopleStr+"Straße"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"Strasse")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"Strasse"))
		}
		it("creates 'Thordis_Gudmundsdottir' individual"){
			val uriStr = metaResourcesPeopleStr+"Þórdís Guðmundsdóttir"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"Thordis_Gudmundsdottir")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"Thordis_Gudmundsdottir"))
		}
		it("creates 'Aegir' individual"){
			val uriStr = metaResourcesPeopleStr+"Ægir"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"Aegir")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"Aegir"))
		}
		it("does not create an individual that contains unrecognized cyrillic characters"){
			val uriStr = metaResourcesPeopleStr+"Привет мир"
			assert(instOnto.createIndividual(uriStr, typeUriStr).isFailure)
			assert(!instOnto.hasIndividual(uriStr))
		}
		it("does not create an individual that contains unrecognized chinese characters"){
			val uriStr = metaResourcesPeopleStr+"你好世界"
			assert(instOnto.createIndividual(uriStr, typeUriStr).isFailure)
			assert(!instOnto.hasIndividual(uriStr))
		}
	
	}

	describe("deleteIndividual"){

		it("deletes an individual once and returns 1"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/deleteTest1"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			instOnto.createIndividual(uriStr, typeUriStr).get
			val result = instOnto.deleteIndividual(uriStr).get
			assert(result == 1)
			assert(!instOnto.hasIndividual(uriStr))
		}
		it("deletes no individual and returns 0"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/deleteTest2"
			val result = instOnto.deleteIndividual(uriStr).get
			assert(result == 0)
			assert(!instOnto.hasIndividual(uriStr))
		}

		import scala.language.unsafeNulls

		val f = TestConfig.instServer.factory
		val personType = f.createIRI(TestConfig.ontUri + "Person")

		def has(server: InstanceServer, subj: IRI | Null, pred: IRI | Null, obj: Value | Null): Boolean =
			server.access: conn ?=>
				conn.hasStatement(subj, pred, obj)

		it("counts a self-referencing statement once and deletes it"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/deleteTestSelfRef"
			val uri = f.createIRI(uriStr)
			val server = TestConfig.instServer
			server.addInstance(uri, personType).get
			server.addPropertyValue(uri, RDFS.SEEALSO, uri).get

			assert(instOnto.deleteIndividual(uriStr).get == 2)
			assert(!has(server, uri, null, null))
			assert(!has(server, null, null, uri))
		}

		it("deletes only from the write graph and leaves read-only statements in place"){
			val ontGraph = f.createIRI(TestConfig.ontUri)
			val instGraph = f.createIRI(TestConfig.instOntUri)
			val server = new Rdf4jInstanceServer(Loading.emptyInMemory, Seq(ontGraph, instGraph), instGraph)
			val writeGraph = server.writeContextsView
			val readOnlyGraph = server.withContexts(Seq(ontGraph), ontGraph)
			val localInstOnto = new InstOnto(server, onto)

			val uriStr = "http://meta.icos-cp.eu/resources/people/deleteTestMixed"
			val uri = f.createIRI(uriStr)
			server.addInstance(uri, personType).get
			readOnlyGraph.addPropertyValue(uri, RDFS.LABEL, f.createLiteral("read-only label")).get

			assert(localInstOnto.deleteIndividual(uriStr).get == 1)
			assert(!has(writeGraph, uri, null, null))
			assert(has(readOnlyGraph, uri, RDFS.LABEL, null))

			assert(localInstOnto.deleteIndividual(uriStr).get == 0)
			assert(has(readOnlyGraph, uri, RDFS.LABEL, null))
		}

		it("returns a Failure instead of throwing for an invalid URI"){
			assert(instOnto.deleteIndividual("not-a-uri").isFailure)

		}

	}
}
