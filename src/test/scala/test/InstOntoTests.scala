package se.lu.nateko.cp.meta.test

import org.eclipse.rdf4j.query.parser.sparql.SPARQLParser
import org.eclipse.rdf4j.query.parser.ParsedTupleQuery
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.onto.{toAsciiEquivalent, InstOnto, Onto}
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

		it("correctly constructs display name for Membership individual"){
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
			val encoded = "http://meta.icos-cp.eu/resources/people/J%C3%B6rg%20M%C3%BCller"
			assert(toAsciiEquivalent(encoded) == encoded)
		}

	}

	describe("isUriFree") {

		it("accepts an individual that contains accented characters and spaces"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/tést æç1"
			assert(instOnto.isUriFree(uriStr))
		}
		it("doesnt accept an individual that contains cyrillic characters"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/Привет мир"
			assert(!instOnto.isUriFree(uriStr))
		}
		it("doesnt accept an individual that contains chinese characters"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/你好世界"
			assert(!instOnto.isUriFree(uriStr))
		}

	}
	
	describe("createIndividual") {

		it("correctly creates an individual without the accented characters and spaces"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/tést æç2"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			instOnto.createIndividual(uriStr, typeUriStr).get
			assert(instOnto.hasIndividual("http://meta.icos-cp.eu/resources/people/test_aec2"))
			assert(instOnto.hasIndividual("http://meta.icos-cp.eu/resources/people/tést æç2"))
		}
		it("correctly creates 'Strasse' individual"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/Straße"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			val result = instOnto.createIndividual(uriStr, typeUriStr).get
			assert(result == "http://meta.icos-cp.eu/resources/people/Strasse")
		}
		it("correctly creates 'Thordis_Gudmundsdottir' individual"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/Þórdís Guðmundsdóttir"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			val result = instOnto.createIndividual(uriStr, typeUriStr).get
			assert(result == "http://meta.icos-cp.eu/resources/people/Thordis_Gudmundsdottir")
		}
		it("correctly creates 'Aegir' individual"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/Ægir"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			val result = instOnto.createIndividual(uriStr, typeUriStr).get
			assert(result == "http://meta.icos-cp.eu/resources/people/Aegir")
		}
		it("doesnt create an individual that contains unrecognized cyrillic characters"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/Привет мир"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			val result = instOnto.createIndividual(uriStr, typeUriStr)
			assert(result.isFailure)
		}
		it("doesnt create an individual that contains unrecognized chinese characters"){
			val uriStr = "http://meta.icos-cp.eu/resources/people/你好世界"
			val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"
			val result = instOnto.createIndividual(uriStr, typeUriStr)
			assert(result.isFailure)
		}

	}
}
