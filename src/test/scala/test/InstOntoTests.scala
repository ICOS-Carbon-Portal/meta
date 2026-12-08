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
		it("doesnt accept an individual that contains cyrillic characters"){
			val uriStr = metaResourcesPeopleStr+"Привет мир"
			assert(!instOnto.isUriFree(uriStr))
		}
		it("doesnt accept an individual that contains chinese characters"){
			val uriStr = metaResourcesPeopleStr+"你好世界"
			assert(!instOnto.isUriFree(uriStr))
		}

	}
	
	describe("createIndividual") {
		
		val typeUriStr = "http://meta.icos-cp.eu/ontologies/cpmeta/Person"

		it("correctly creates an individual without the accented characters and spaces"){
			val uriStr = metaResourcesPeopleStr+"tést æç2"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"test_aec2")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"test_aec2"))
		}
		it("correctly creates 'Strasse' individual"){
			val uriStr = metaResourcesPeopleStr+"Straße"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"Strasse")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"Strasse"))
		}
		it("correctly creates 'Thordis_Gudmundsdottir' individual"){
			val uriStr = metaResourcesPeopleStr+"Þórdís Guðmundsdóttir"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"Thordis_Gudmundsdottir")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"Thordis_Gudmundsdottir"))
		}
		it("correctly creates 'Aegir' individual"){
			val uriStr = metaResourcesPeopleStr+"Ægir"
			assert(instOnto.createIndividual(uriStr, typeUriStr).get == metaResourcesPeopleStr+"Aegir")
			assert(instOnto.hasIndividual(uriStr))
			assert(instOnto.hasIndividual(metaResourcesPeopleStr+"Aegir"))
		}
		it("doesnt create an individual that contains unrecognized cyrillic characters"){
			val uriStr = metaResourcesPeopleStr+"Привет мир"
			assert(instOnto.createIndividual(uriStr, typeUriStr).isFailure)
			assert(!instOnto.hasIndividual(uriStr))
		}
		it("doesnt create an individual that contains unrecognized chinese characters"){
			val uriStr = metaResourcesPeopleStr+"你好世界"
			assert(instOnto.createIndividual(uriStr, typeUriStr).isFailure)
			assert(!instOnto.hasIndividual(uriStr))
		}

	}
}
