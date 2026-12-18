package se.lu.nateko.cp.meta.test.icos

import scala.language.unsafeNulls

import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.UriId
import se.lu.nateko.cp.meta.metaflow.icos.{AtcConf, AtcMetaSource, EtcMetaSource}

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.LocalDate

class AtcMetaSourceTests extends AnyFunSpec:
	import AtcMetaSource.{parseFundings, parseStations, checkFundedStations}

	private val fundingHeader = "#Id;Funder;Grant;Title;Comment;Url;startDate;EndDate"

	private def tempTable(lines: String*): Path =
		val file = Files.createTempFile("atcTable", ".csv")
		file.toFile.deleteOnExit()
		Files.write(file, lines.mkString("\n").getBytes(UTF_8))

	describe("parseFundings"):

		it("yields no funding and no errors if the funding table is absent"):
			val absent = Files.createTempDirectory("atcmeta").resolve("funding")
			val res = parseFundings(absent)
			assert(res.result === Some(Map.empty))
			assert(res.errors.isEmpty)

		it("yields no funding, but reports, if the funding table cannot be read"):
			val res = parseFundings(tempTable())
			assert(res.result === Some(Map.empty))
			assert(res.errors.nonEmpty)

		val table = tempTable(
			fundingHeader,
			"12;Swedish Research Council;2019-00205;ICOS Sweden;a comment;www.vr.se/grant;2020-01-01;2024-12-31",
			"12;Swedish Research Council;-;;-;;2025-01-01;-",
			"13;  ;G1;;;;;",
			"14;Some Funder;G2;;;;01/01/2020;",
			"15;Other Funder;G3;;;http://example.org/g3;;"
		)
		val res = parseFundings(table)
		val fundings = res.result.get
		lazy val Seq(withGrant, noGrant) = fundings("12")

		it("parses the valid rows, grouped by station id"):
			assert(fundings.keySet === Set("12", "15"))
			assert(fundings("12").size === 2)

		it("reports and skips the rows with a missing funder or a malformed date"):
			assert(res.errors.size === 2)
			assert(res.errors.exists(_.contains("Funder is missing for funding of ATC station 13")))
			assert(res.errors.exists(_.contains("01/01/2020")))

		it("reads all the provided fields"):
			val core = withGrant.core
			assert(core.awardNumber === Some("2019-00205"))
			assert(core.awardTitle === Some("ICOS Sweden"))
			assert(core.self.comments === Seq("a comment"))
			assert(core.start === Some(LocalDate.of(2020, 1, 1)))
			assert(core.stop === Some(LocalDate.of(2024, 12, 31)))
			assert(core.funder.org.name === "Swedish Research Council")

		it("treats blanks and '-' as absent"):
			val core = noGrant.core
			assert(core.awardNumber.isEmpty)
			assert(core.awardTitle.isEmpty)
			assert(core.awardUrl.isEmpty)
			assert(core.self.comments.isEmpty)
			assert(core.stop.isEmpty)

		it("adds https:// to URLs without a scheme, and keeps an existing scheme"):
			assert(withGrant.core.awardUrl === Some(new URI("https://www.vr.se/grant")))
			assert(fundings("15").head.core.awardUrl === Some(new URI("http://example.org/g3")))

		it("makes funding ids from station id and grant, or else funder id and dates"):
			assert(withGrant.cpId === UriId("12_2019-00205"))
			val funderId = EtcMetaSource.funderTcIdStr("Swedish Research Council")
			assert(noGrant.cpId === UriId.escaped(s"12_${funderId}_2025-01-01"))

		it("identifies funders like ETC does, so that same-named funders share an organization IRI"):
			val funders = fundings("12").map(_.funder).distinct
			assert(funders.size === 1)
			val funder = funders.head
			assert(funder.cpId === EtcMetaSource.funderCpId("Swedish Research Council"))
			assert(funder.cpId === UriId("Swedish%20Research%20Council"))
			assert(funder.tcIdOpt === Some(AtcConf.makeId(EtcMetaSource.funderTcIdStr("Swedish Research Council"))))

		it("reports conflicting rows with the same funding id, and keeps the first"):
			val dupRes = parseFundings(tempTable(
				fundingHeader,
				"12;Funder;G1;First;;;;",
				"12;Funder;G1;First;;;;",
				"12;Funder;G1;Second;;;;"
			))
			assert(dupRes.result.get("12").map(_.core.awardTitle) === Seq(Some("First")))
			assert(dupRes.errors.size === 1)

	describe("parseStations with funding"):
		val stationsTable = tempTable(
			"#Id;ShortName;FullName;Latitude;Longitude;EAS;Class;Country",
			"12;HTM;Hyltemossa;56.1;13.4;115;1;Sweden",
			"16;NOR;Norunda;60.1;17.5;46;1;Sweden"
		)
		val fundings = parseFundings(tempTable(
			fundingHeader,
			"12;Swedish Research Council;2019-00205;ICOS Sweden;;;;",
			"99;Swedish Research Council;2019-00205;ICOS Sweden;;;;"
		)).result.get

		val stationsV = parseStations(stationsTable, Map.empty, fundings)
		val stations = stationsV.result.get

		it("attaches funding to the right station, with a label"):
			assert(stationsV.errors.isEmpty)
			val htm = stations.find(_.core.id == "HTM").get
			val nor = stations.find(_.core.id == "NOR").get
			assert(htm.funding.map(_.cpId) === Seq(UriId("12_2019-00205")))
			assert(htm.funding.head.core.self.label === Some("ICOS Sweden to Hyltemossa"))
			assert(htm.core.funding.map(_.map(_.awardNumber)) === Some(Seq(Some("2019-00205"))))
			assert(nor.funding.isEmpty)
			assert(nor.core.funding.isEmpty)

		it("reports funding of unknown stations"):
			val check = checkFundedStations(fundings, stations)
			assert(check.result.isDefined)
			assert(check.errors.size === 1)
			assert(check.errors.head.contains("99"))

end AtcMetaSourceTests
