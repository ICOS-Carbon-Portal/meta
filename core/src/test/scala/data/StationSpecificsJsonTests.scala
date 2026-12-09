package se.lu.nateko.cp.meta.core.data

import scala.language.unsafeNulls

import org.scalatest.funsuite.AnyFunSuite
import spray.json.*
import se.lu.nateko.cp.meta.core.data.JsonSupport.given

import java.net.URI
import java.time.LocalDate

class StationSpecificsJsonTests extends AnyFunSuite {

	private val event = StationEvent(
		self = UriResource(new URI("http://meta.icos-cp.eu/resources/stationevents/OTC_ev1"), None, Nil),
		description = "Dry dock",
		start = Some(LocalDate.parse("2022-01-10")),
		stop = None
	)
	private val otc = OtcStationSpecifics(None, None, None, false, Some("2019-"), None, Nil, Seq(event))

	test("OTC station specifics with events survive a JSON round trip"){
		val js = (otc: StationSpecifics).toJson
		assert(js.convertTo[StationSpecifics] === otc)
	}

	test("OTC station specifics JSON without the events field is read with no events"){
		val js = (otc: StationSpecifics).toJson.asJsObject
		val legacyJs = JsObject(js.fields - "events")
		assert(legacyJs.convertTo[StationSpecifics] === otc.copy(events = Nil))
	}
}
