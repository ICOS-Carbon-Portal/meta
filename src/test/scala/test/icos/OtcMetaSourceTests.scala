package se.lu.nateko.cp.meta.test.icos

import scala.language.unsafeNulls

import akka.event.NoLogging
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.repository.Repository
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AnyFunSpec
import eu.icoscp.envri.Envri
import se.lu.nateko.cp.meta.api.UriId
import se.lu.nateko.cp.meta.core.data.{EnvriConfig, EnvriConfigs, OtcStationSpecifics, StationEvent}
import se.lu.nateko.cp.meta.instanceserver.{Rdf4jInstanceServer, WriteNotifyingInstanceServer}
import se.lu.nateko.cp.meta.metaflow.{TcInstrument, TcState}
import se.lu.nateko.cp.meta.metaflow.icos.{OTC, OtcMetaSource}
import se.lu.nateko.cp.meta.services.{CpVocab, CpmetaVocab, Rdf4jSparqlRunner}
import se.lu.nateko.cp.meta.test.services.linkeddata.Fixture

import java.net.URI
import java.time.{Instant, LocalDate}

class OtcMetaSourceTests extends AnyFunSpec with BeforeAndAfterAll {

	private val otcResBase = "http://meta.icos-cp.eu/resources/otcmeta/"

	private val repo: Repository = Fixture.createRepoWith("/otc/otc-sync-fixture.trig")
	override def afterAll(): Unit = repo.shutDown()

	private val ctxt = SimpleValueFactory.getInstance().createIRI(otcResBase)
	private val server = new WriteNotifyingInstanceServer(new Rdf4jInstanceServer(repo, ctxt))
	private given EnvriConfigs = Map(
		Envri.ICOS -> EnvriConfig(null, null, null, null, new URI("http://meta.icos-cp.eu/"), null)
	)
	private val vocab = new CpVocab(server.factory)
	private val source = new OtcMetaSource(server, Rdf4jSparqlRunner(repo), vocab, NoLogging)

	private lazy val validated = source.readState
	private lazy val state: TcState[OTC.type] = validated.result.getOrElse(
		fail(s"OTC state could not be read: ${validated.errors.mkString("; ")}")
	)

	private def instrument(localName: String): TcInstrument[OTC.type] =
		state.instruments.find(_.tcId.id == localName).getOrElse(fail(s"Instrument $localName not synced"))

	private def date(d: String) = Some(Instant.parse(s"${d}T12:00:00Z"))

	it("reads the state without errors"){
		assert(validated.errors.isEmpty, validated.errors.mkString("\n"))
	}

	describe("stations"){

		it("syncs stations by station ID, falling back to alternative IDs, and skips stations without any ID"){
			assert(state.stations.map(_.core.id).toSet === Set("XX-SOOP-A", "OS-B", "XX-FOS-D"))
		}

		it("keeps the OTC IRI local name as the TC id"){
			val ids = state.stations.map(s => s.core.id -> s.tcId.id).toMap
			assert(ids("OS-B") === "StB")
		}

		describe("station events"){
			def events(stationId: String): Seq[StationEvent] =
				state.stations.find(_.core.id == stationId).get.core.specificInfo match
					case otc: OtcStationSpecifics => otc.events
					case other => fail(s"Expected OTC station specifics, got $other")

			it("are attached to their station, sorted by start date"){
				assert(events("XX-SOOP-A").map(_.description) === Seq("Equilibrator replaced", "Dry dock"))
			}

			it("carry their dates"){
				val Seq(first, second) = events("XX-SOOP-A")
				assert(first.start === Some(LocalDate.parse("2021-05-01")))
				assert(first.stop === None)
				assert(second.start === Some(LocalDate.parse("2022-01-10")))
				assert(second.stop === Some(LocalDate.parse("2022-02-20")))
			}

			it("get an OTC-scoped ICOS station event IRI"){
				assert(events("XX-SOOP-A").head.self.uri === new URI("http://meta.icos-cp.eu/resources/stationevents/OTC_evA1"))
			}

			it("are empty for stations without events"){
				assert(events("OS-B").isEmpty)
			}
		}
	}

	describe("instruments"){

		it("syncs instruments from both the legacy and the new instrument model"){
			assert(state.instruments.map(_.tcId.id).toSet === Set(
				"LegacyInstr", "LegacySensor", "NewSensor", "SensorOnEndedPlatform", "BareSensor"
			))
		}

		it("produces exactly one entry per instrument"){
			val ids = state.instruments.map(_.tcId.id)
			assert(ids.size === ids.distinct.size)
		}

		describe("legacy Instrument with a Device"){
			lazy val instr = instrument("LegacyInstr")

			it("takes model and vendor from the device"){
				assert(instr.model === "Model X")
				assert(instr.vendor.map(_.org.name) === Some("Acme Instruments"))
			}

			it("keeps its own name and serial number"){
				assert(instr.name === Some("Legacy system"))
				assert(instr.sn === "SN-1")
			}

			it("lists the sensors mounted on it as parts"){
				assert(instr.partsCpIds === Seq(instrument("LegacySensor").cpId))
			}

			it("has its platform deployment, mapped to the station"){
				val station = state.stations.find(_.core.id == "XX-SOOP-A").get
				assert(instr.deployments.size === 1)
				val depl = instr.deployments.head
				assert(depl.cpId === UriId("idLegacy"))
				assert(depl.stationTcId === station.tcId)
				assert(depl.stationUriId === station.cpId)
				assert(depl.start === date("2021-01-01"))
				assert(depl.stop === None)
			}
		}

		describe("legacy Sensor"){
			lazy val sensor = instrument("LegacySensor")

			it("has an owner of class Funder"){
				assert(sensor.owner.map(_.org.name) === Some("Funding Agency"))
			}

			it("has no station deployment when mounted on an instrument"){
				assert(sensor.deployments.isEmpty)
			}
		}

		describe("Sensor_Instance"){
			lazy val sensor = instrument("NewSensor")

			it("falls back to the sensor name when the sensor model has no model name"){
				assert(sensor.model === "Sensor Y")
				assert(sensor.name === Some("Sensor Y"))
			}

			it("takes the vendor from the sensor model"){
				assert(sensor.vendor.map(_.org.name) === Some("Acme Instruments"))
			}

			it("has its own serial number and owner"){
				assert(sensor.sn === "SN-2")
				assert(sensor.owner.map(_.org.name) === Some("Ocean University"))
			}

			it("has its sensor deployment, with dates, mapped to the station"){
				val station = state.stations.find(_.core.id == "OS-B").get
				assert(sensor.deployments.size === 1)
				val depl = sensor.deployments.head
				assert(depl.cpId === UriId("sdNew"))
				assert(depl.stationTcId === station.tcId)
				assert(depl.start === date("2022-03-01"))
				assert(depl.stop === date("2023-03-01"))
			}
		}

		describe("Sensor_Instance on a platform whose station deployment has ended"){
			lazy val sensor = instrument("SensorOnEndedPlatform")

			it("has an owner of class Organization"){
				assert(sensor.owner.map(_.org.name) === Some("Generic Org"))
			}

			it("has no deployments"){
				assert(sensor.deployments.isEmpty)
			}
		}

		describe("Sensor_Instance with minimal information"){
			lazy val sensor = instrument("BareSensor")

			it("uses the default model and serial number"){
				assert(sensor.model === CpmetaVocab.defaultInstrModel)
				assert(sensor.sn === CpmetaVocab.defaultSerialNum)
			}

			it("has no name, vendor, owner or deployments"){
				assert(sensor.name === None)
				assert(sensor.vendor === None)
				assert(sensor.owner === None)
				assert(sensor.deployments.isEmpty)
			}
		}
	}
}
