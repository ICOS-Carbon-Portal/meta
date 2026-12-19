package se.lu.nateko.cp.meta.test.icos

import scala.language.unsafeNulls

import eu.icoscp.envri.Envri
import org.eclipse.rdf4j.model.{Statement, ValueFactory}
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.scalatest.GivenWhenThen
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.api.{RdfLens, UriId}
import se.lu.nateko.cp.meta.core.data.*
import se.lu.nateko.cp.meta.instanceserver.{InstanceServer, Rdf4jInstanceServer}
import se.lu.nateko.cp.meta.metaflow.*
import se.lu.nateko.cp.meta.metaflow.icos.{ATC, ETC, OTC, AtcConf, EtcConf, OtcConf}
import se.lu.nateko.cp.meta.services.upload.DobjMetaReader
import se.lu.nateko.cp.meta.services.{CpVocab, CpmetaVocab}
import se.lu.nateko.cp.meta.utils.rdf4j.{Loading, toJava, toRdf}

import java.net.URI
import java.time.LocalDate

import se.lu.nateko.cp.meta.core.data.Network
import se.lu.nateko.cp.meta.core.tests.TestFactory.make
import se.lu.nateko.cp.meta.test.MetaTestFactory.given

import RdfDiffCalcTests.*

class RdfDiffCalcTests extends AnyFunSpec with GivenWhenThen:

	given EnvriConfigs = Map(
		Envri.ICOS -> EnvriConfig(null, null, null, null, new URI("http://test.icos.eu/"), null)
	)

	type A = ATC.type
	import AtcConf.{makeId => aId}

	val jane = TcPerson[A](UriId("Jane_Doe"), Some(aId("pers_0")), "Jane", "Doe", Some("jane.doe@icos-ri.eu"), None)
	val se = CountryCode.unapply("SE").get

	val airCpStation = TcStation[A](
		cpId = UriId("AIR1"),
		tcId = aId("43"),
		core = Station(
			org = Organization(
				self = UriResource(new URI("http://test.icos.eu/resources/stations/AIR1"), Some("AIR1"), Seq.empty),
				name = "Airplane 1",
				email = None,
				website = None,
				webpageDetails = None
			),
			id = "AIR1",
			location = None,
			coverage = None,
			responsibleOrganization = None,
			pictures = Seq.empty,
			Some(se),
			specificInfo = AtcStationSpecifics(Some("wigos"), None, None, None, false, None, Nil),
			funding = None,
			networks = Nil
		),
		responsibleOrg = None,
		funding = Nil,
		networks = Nil
	)

	def atcInitSnap(pi: TcPerson[A]): TcState[A] = {
		val piMemb = Membership[A](UriId(""), new AssumedRole(PI, pi, airCpStation, None, None), None, None)
		new TcState[A](stations = Seq(airCpStation), networks = Nil, roles = Seq(piMemb), instruments = Nil)
	}

	describe("person name change"){

		Given("starting with an empty state with no own CP statements")

		val state = init(Nil, _ => Nil)

		When("an ATC-state snapshot with single station is inserted")
		val diffV = state.calc.calcDiff(atcInitSnap(jane))
		val initUpdates = diffV.result.get.toIndexedSeq

		it("Then it results in expected sequence of RDF updates"){
			assert(diffV.errors.isEmpty)
			assert(initUpdates.forall(_.isAssertion))
			assert(initUpdates.size >= 13) //the number may change if metadata model changes
		}

		state.tcServer.applyAll(initUpdates)()

		And("reading current TC state back produces expected value")

		it("(has the expected PI, the station and the role)"){
			val sV = state.reader.getCurrentState[A]
			assert(sV.errors.isEmpty)
			val s = sV.result.get
			assert(s.stations.size === 1)
			assert(s.stations.head === airCpStation)
			assert(s.instruments.isEmpty)
			assert(s.roles.size === 1)
			val memb = s.roles.head
			assert(memb.start.isEmpty) //init state was empty, so cannot know when the role was assumed first
			assert(memb.stop.isEmpty) //just created, so cannot have ended
			assert(memb.role.kind === PI)
			assert(memb.role.org === airCpStation)
			assert(memb.role.holder === jane)
		}

		When("afterwards a new snapshot comes with person's last name (and consequently cpId) changed")

		val jane2 = jane.copy(cpId = UriId("Jane_Smith"), lname = "Smith")

		val peopleUpdates = state.calc.calcDiff(atcInitSnap(jane2)).result.get
			.filter(_.statement.getSubject.toString.contains("people")).toIndexedSeq

		it("Then only name-changing updates are applied"){
			assert(peopleUpdates.size === 2)

			val gist = peopleUpdates.map{upd =>
				upd.statement.getObject.stringValue -> upd.isAssertion
			}.toMap

			assert(gist === Map("Doe" -> false, "Smith" -> true))
		}
	}

	describe("ETC station network associations") {
		val testState: TestState = init(Nil, _ => Nil)
		val factory = testState.tcServer.factory

		val stationWithoutNetwork = make[TcStation[ETC.type]]
		val initialTcState = new TcState(stations = Seq(stationWithoutNetwork), networks = Nil, roles = Seq(), instruments = Nil)
		testState.tcServer.applyAll(testState.calc.calcDiff(initialTcState).result.get)()

		val stationWithNetworkTcState = {
			val etcStationWithNetwork = stationWithoutNetwork.copy(networks = Seq(
				UriId("TestNetwork")
			))

			new TcState(stations = Seq(etcStationWithNetwork), networks = Nil, roles = Seq(), instruments = Nil)
		}

		it("does not generate hasAssociatedNetwork triple, when network does not exist") {
			// Simulate ingestion of a station which has associated network, but the network itself is not yet known
			val triples = testState.calc.calcDiff(stationWithNetworkTcState).result.get.toSeq
			assert(triples == Seq.empty)
		}

		val networkIri = factory.createIRI("http://test.icos.eu/resources/networks/ETC/TestNetwork")

		it("produces hasAssociatedNetwork triples, when network exists") {
			import org.eclipse.rdf4j.model.vocabulary.RDF

			// Insert the network
			testState.tcServer.add(factory.createStatement(networkIri, RDF.TYPE, testState.maker.meta.etcNetworkClass))

			val Seq(addition) = testState.calc.calcDiff(stationWithNetworkTcState).result.get
			val statement = addition.statement
			assert(addition.isAssertion)
			assert(statement.getPredicate().stringValue() == "http://meta.icos-cp.eu/ontologies/cpmeta/hasAssociatedNetwork")
			assert(statement.getObject() == networkIri)

			// Apply the diff, so that next test can check for removal
			testState.tcServer.applyAll(Seq(addition))()
		}

		it("reads associated networks") {
			val Seq(station) = testState.reader.getCurrentState[ETC.type].result.get.stations
			val Seq(networkUri) = station.networks
			assert(networkUri.toString() == "TestNetwork")
		}

		it("removes hasAssociatedNetwork triple, when network is removed") {
			val stateWithoutNetwork = new TcState(stations = Seq(stationWithoutNetwork), networks = Nil, roles = Seq(), instruments = Nil)
			val Seq(removeTriple) = testState.calc.calcDiff(stateWithoutNetwork).result.get
			assert(removeTriple.statement.getPredicate.stringValue.endsWith("hasAssociatedNetwork"))
			assert(removeTriple.statement.getObject == networkIri)
			assert(!removeTriple.isAssertion)
		}
	}

	describe("ETC Network") {
		val testState: TestState = init(Nil, _ => Nil)

		val sourceNetwork = TcNetwork[ETC.type](
			cpId = UriId("ICOS"),
			tcIdOpt = Some(EtcConf.makeId("ICOS")),
			core = Network(
				self = UriResource(new URI("http://dummy"), Some("ICOS Network"), Seq("A description")),
				website = Some(new URI("https://www.icos-cp.eu"))
			)
		)

		val tcState = new TcState[ETC.type](
			stations = Nil,
			networks = Seq(sourceNetwork),
			roles = Nil,
			instruments = Nil
		)

		it("is ingested") {
			val diff = testState.calc.calcDiff(tcState)
			assert(diff.errors.isEmpty)
			val updates = diff.result.get.toIndexedSeq
			assert(updates.nonEmpty)
			assert(updates.forall(_.isAssertion))

			testState.tcServer.applyAll(updates)()

			val state = testState.reader.getCurrentState[ETC.type]
			assert(state.errors.isEmpty)
			val readState = state.result.get

			val Seq(readNetwork) = readState.networks
			assert(readNetwork.cpId === UriId("ICOS"))
			assert(readNetwork.tcIdOpt === Some(EtcConf.makeId("ICOS")))
			assert(readNetwork.core.self.uri.toString() === "http://test.icos.eu/resources/networks/ETC/ICOS")
			assert(readNetwork.core.self.label === Some("ICOS Network"))
			assert(readNetwork.core.self.comments === Seq("A description"))
			assert(readNetwork.core.website === Some(new URI("https://www.icos-cp.eu")))
		}

		it("has only one rdf:comment after description change") {
			val updatedNetwork = sourceNetwork.copy(
				core = sourceNetwork.core.copy(
					self = sourceNetwork.core.self.copy(comments = Seq("A new description"))
				)
			)
			val updatedTcState = new TcState[ETC.type](
				stations = Nil,
				networks = Seq(updatedNetwork),
				roles = Nil,
				instruments = Nil
			)

			val diff = testState.calc.calcDiff(updatedTcState)
			assert(diff.errors.isEmpty)
			testState.tcServer.applyAll(diff.result.get)()

			val state = testState.reader.getCurrentState[ETC.type]
			assert(state.errors.isEmpty)
			val Seq(readNetwork) = state.result.get.networks
			assert(readNetwork.core.self.comments === Seq("A new description"))
		}
	}

	describe("ETC station funding whose id contains spaces") {
		type E = ETC.type
		val testState: TestState = init(Nil, _ => Nil)

		// ETC grant ids look like this; EtcMetaSource percent-encodes them into the funding IRI
		val fundingId = UriId.escaped("107_Grant agreement ID: 637519")
		val funder = TcFunder[E](
			cpId = UriId("EU"),
			tcIdOpt = Some(EtcConf.makeId("EU")),
			core = Funder(
				Organization(UriResource(new URI("http://dummy"), Some("EU"), Nil), "European Union", None, None, None),
				None
			)
		)
		val funding = TcFunding[E](
			cpId = fundingId,
			funder = funder,
			core = Funding(
				self = UriResource(new URI("http://dummy"), None, Nil),
				funder = funder.core,
				awardTitle = None,
				awardNumber = Some("637519"),
				awardUrl = None,
				start = None,
				stop = None
			)
		)
		val station = make[TcStation[E]].copy(funding = Seq(funding))
		val snapshot = new TcState[E](stations = Seq(station), networks = Nil, roles = Nil, instruments = Nil)

		testState.tcServer.applyAll(testState.calc.calcDiff(snapshot).result.get)()

		def readStation: TcStation[E] =
			val Seq(st) = testState.reader.getCurrentState[E].result.get.stations
			st

		it("is stored under a percent-encoded IRI") {
			val fundingIri = new CpVocab(testState.tcServer.factory).getFunding(fundingId)(using Envri.ICOS)
			assert(fundingIri.stringValue === "http://test.icos.eu/resources/fundings/107_Grant%20agreement%20ID:%20637519")
			val stored = testState.tcServer.getStatements(None, Some(testState.maker.meta.hasFunding), Some(fundingIri))
			try assert(stored.hasNext) finally stored.close()
		}

		it("is read back with the same, still encoded, id") {
			assert(readStation.funding.map(_.cpId) === Seq(fundingId))
		}

		it("is described with IRIs that a remote (SPARQL-over-HTTP) store can look up") {
			// RdfDiffCalc.keepMeaningful looks up the statements of the current state in the store;
			// with rdfStore behind a SPARQLRepository, an IRI with spaces fails the whole diff
			val iris = testState.maker.getStatements(readStation)
				.flatMap(s => Seq(s.getSubject, s.getPredicate, s.getObject))
				.collect { case iri: org.eclipse.rdf4j.model.IRI => iri.stringValue }
			assert(iris.filter(_.exists(_.isWhitespace)) === Nil)
		}

		it("is unaffected by an unchanged snapshot") {
			val diff = testState.calc.calcDiff(snapshot)
			assert(diff.errors.isEmpty)
			assert(diff.result.get.isEmpty)
		}
	}

	describe("OTC station events") {
		type O = OTC.type
		val testState: TestState = init(Nil, _ => Nil)
		val vocab = new CpVocab(testState.tcServer.factory)

		def event(id: String, descr: String, start: Option[String], stop: Option[String]) = StationEvent(
			self = UriResource(vocab.getStationEvent(UriId(id))(using Envri.ICOS).toJava, None, Nil),
			description = descr,
			start = start.map(LocalDate.parse),
			stop = stop.map(LocalDate.parse)
		)
		val dryDock = event("OTC_ev1", "Dry dock", Some("2022-01-10"), Some("2022-02-20"))
		val equilibrator = event("OTC_ev2", "Equilibrator replaced", Some("2021-05-01"), None)

		def otcStation(events: Seq[StationEvent]) = TcStation[O](
			cpId = UriId("OS_SHIP"),
			tcId = OtcConf.makeId("SHIP"),
			core = airCpStation.core.copy(
				id = "SHIP",
				specificInfo = OtcStationSpecifics(None, None, None, false, None, None, Nil, events)
			),
			responsibleOrg = None,
			funding = Nil,
			networks = Nil
		)
		def snapshot(events: StationEvent*) =
			new TcState[O](stations = Seq(otcStation(events)), networks = Nil, roles = Nil, instruments = Nil)

		def apply(snap: TcState[O]): Unit =
			testState.tcServer.applyAll(testState.calc.calcDiff(snap).result.get)()

		def readEvents: Seq[StationEvent] =
			val Seq(st) = testState.reader.getCurrentState[O].result.get.stations
			st.core.specificInfo match
				case otc: OtcStationSpecifics => otc.events
				case other => fail(s"Expected OTC station specifics, got $other")

		apply(snapshot(dryDock, equilibrator))

		it("are read back, sorted by start date") {
			assert(readEvents === Seq(equilibrator, dryDock))
		}

		it("are unaffected by an unchanged snapshot") {
			val diff = testState.calc.calcDiff(snapshot(dryDock, equilibrator))
			assert(diff.errors.isEmpty)
			assert(diff.result.get.isEmpty)
		}

		it("are updated and removed together with the station") {
			apply(snapshot(dryDock.copy(stop = None)))
			assert(readEvents === Seq(dryDock.copy(stop = None)))
			val leftovers = testState.tcServer.getStatements(Some(equilibrator.self.uri.toRdf(using testState.tcServer.factory)), None, None)
			try assert(!leftovers.hasNext) finally leftovers.close()
		}

		it("are all removed when the TC has no events any more") {
			apply(snapshot())
			assert(readEvents.isEmpty)
			val leftovers = testState.tcServer.getStatements(None, Some(testState.maker.meta.hasStationEvent), None)
			try assert(!leftovers.hasNext) finally leftovers.close()
		}
	}

	describe("PI change") {

		Given("starting with a single station with single PI and no own CP statements")

		val state = init(Nil, _ => Nil)
		state.tcServer.applyAll(state.calc.calcDiff(atcInitSnap(jane)).result.get)()

		When("a new snapshot comes where the PI has changed")

		val john = TcPerson[A](UriId("John_Brown"), Some(aId("pers_1")), "John", "Brown", Some("john.brown@icos-ri.eu"), None)
		val piUpdates = state.calc.calcDiff(atcInitSnap(john)).result.get.toIndexedSeq
		state.tcServer.applyAll(piUpdates)()

		it("Then previous PI's membership stays and the new ones' is created and started"){
			assert(piUpdates.size >= 10)
			val membs = state.reader.getCurrentState[A].result.get.roles
			assert(membs.size === 2)
			val johnMemb = membs.find(_.role.holder == john).get
			val janeMemb = membs.find(_.role.holder == jane).get
			assert(johnMemb.start.isEmpty)
			assert(johnMemb.stop.isEmpty)
			assert(janeMemb.start.isEmpty)
			assert(janeMemb.stop.isEmpty)
		}

	}

	describe("CP takes over a description of a PI person"){

		Given("starting with a single station with single PI and no own CP statements")

		val state = init(Nil, _ => Nil)
		val initSnap = atcInitSnap(jane)

		state.tcServer.applyAll(state.calc.calcDiff(initSnap).result.get)()

		When("CP creates a new person metadata and associates it with the exising TC person metadata")

		val cpJane = TcPerson[A](UriId("Jane_CP"), jane.tcIdOpt, "Jane", "CP", Some("jane.cp@icos-cp.eu"), None)
		state.cpServer.addAll(state.maker.getStatements(cpJane))

		it("Then arrival of an unchanged TC metadata snapshot results in deletion of TC's own statements"){

			val updates = state.calc.calcDiff(initSnap).result.get.toIndexedSeq //no change in the TC picture
			state.tcServer.applyAll(updates)()

			val personStats = state.maker.getStatements(jane)
			val deleted = updates.filter(!_.isAssertion).map(_.statement).toSet
			assert(personStats.forall(deleted.contains))
		}

		it("And subsequent arrival of an unchanged TC metadata has no further effect"){
			val updates2 = state.calc.calcDiff(initSnap).result.get.toIndexedSeq
			assert(updates2.isEmpty)
		}
	}

	describe("CP takes over a description of an organization (not station) where a person has a role"){

		Given("starting with a single org with a single researcher and no own CP statements")

		val uniOrg = Organization(UriResource(null, Some("uni"), Nil), "Just Some Uni", None, None, None)
		val uni = TcGenericOrg(UriId("uni"), Some(aId("uni0")), uniOrg)
		val janeAtUni = Membership[A](UriId(""), new AssumedRole[A](Researcher, jane, uni, None, None), None, None)
		val initSnap = new TcState[A](Nil, Nil, Seq(janeAtUni), Nil)
		val state = init(Nil, _ => Nil)
		state.tcServer.applyAll(state.calc.calcDiff(initSnap).result.get)()

		When("CP creates a new org metadata and associates it with the exising TC org metadata")

		val cpUniOrg = Organization(UriResource(null, Some("uni proper"), Nil), "Properly named Uni", None, None, None)
		val cpUni = TcGenericOrg(UriId("cpuni"), Some(aId("uni0")), cpUniOrg)
		state.cpServer.addAll(state.maker.getStatements(cpUni))

		it("Unchanged TC metadata snapshot results in deletion of TC's own org and in membership using the CP one instead"){
			val updates = state.calc.calcDiff(initSnap).result.get.toIndexedSeq //no change in the TC picture
			state.tcServer.applyAll(updates)()
			val tcUri = state.maker.getIri(uni)
			val cpUri = state.maker.getIri(cpUni)
			assert(updates.filter(_.statement.getSubject == tcUri).forall(_.isAssertion == false))

			val meta = new CpmetaVocab(state.cpServer.factory)
			val atOrgStats = updates.filter(_.statement.getPredicate == meta.atOrganization)
				.map(u => u.statement.getObject -> u.isAssertion)
				.toMap
			assert(atOrgStats === Map(tcUri -> false, cpUri -> true))
		}

		it("And subsequent arrival of an unchanged TC metadata has no further effect"){
			val updates2 = state.calc.calcDiff(initSnap).result.get.toIndexedSeq
			assert(updates2.isEmpty)
		}
	}

	describe("TC adds ORCID id info to a person that CP took responsibility for"):
		Given("starting with a single org with single researcher without ORCID, described by both CP and TC")
		val initSnap = atcInitSnap(jane)
		val state = init(initSnap :: Nil, _.getStatements(jane))
		When("a no-change metadata update comes")
		val diffV = state.calc.calcDiff(initSnap)
		val initUpdates = diffV.result.get
		state.tcServer.applyAll(initUpdates)()
		it("erases all the duplicate statements about the researcher from the TC/ICOS RDF graph"):
			assert(diffV.errors.isEmpty)
			assert(initUpdates.length === 5)
			assert(initUpdates.forall(_.isAssertion == false))

		When("a new TC metadata snapshot comes, where the researcher got an ORCID id")
		val orcidStr = "0000-0002-4742-958X"
		val janeWithOrcid = jane.copy(orcid = Orcid.unapply(orcidStr))
		val snapWithOrcid = atcInitSnap(janeWithOrcid)

		it("results in a single-triple ORCID info update"):
			val updates = state.calc.calcDiff(snapWithOrcid).result.get.toIndexedSeq
			assert(updates.size === 1)
			val theUpdate = updates.head
			assert(theUpdate.isAssertion)
			assert(theUpdate.statement.getObject.stringValue.endsWith(orcidStr))


	describe("people with ambiguous TC ids"){

		val janeIdB = "pers_0b"
		val janeDup = jane.copy(cpId = UriId("jane_doe"), fname = "jane", lname = "doe")

		def researcher(person: TcPerson[A]) =
			Membership[A](UriId(s"${person.cpId}_memb"), new AssumedRole[A](Researcher, person, airCpStation, None, None), None, None)

		def snapshot(holder: TcPerson[A]) =
			new TcState[A](Seq(airCpStation), Nil, Seq(researcher(holder).copy(cpId = UriId(""))), Nil)

		/** Initial state with a membership for each of `holders`, and statements about `others` */
		def initState(holders: Seq[TcPerson[A]], others: Seq[TcPerson[A]] = Nil): TestState = {
			val state = init(Seq(new TcState[A](Seq(airCpStation), Nil, holders.map(researcher), Nil)), _ => Nil)
			state.tcServer.addAll(others.flatMap(state.maker.getStatements[A]))
			state
		}

		def addTcId(state: TestState, person: TcPerson[A], tcId: String): Unit = {
			val f = state.tcServer.factory
			val tcIdPred = AtcConf.tcIdPredicate(state.maker.meta)
			state.tcServer.add(f.createStatement(state.maker.getIri(person), tcIdPred, f.createLiteral(tcId)))
		}

		def countMemberships(state: TestState): Int = {
			val stats = state.tcServer.getStatements(None, Some(RDF.TYPE), Some(state.maker.meta.membershipClass))
			try stats.size finally stats.close()
		}

		/** Calculates and applies the diff `n` times, returns the number of memberships after each time */
		def applyRepeatedly(state: TestState, snap: TcState[A], n: Int): Seq[Int] = (1 to n).map{_ =>
			state.tcServer.applyAll(state.calc.calcDiff(snap).result.get)()
			countMemberships(state)
		}

		describe("a person with two TC ids"){

			Given("Jane holds a membership and has TC ids pers_0 and pers_0b")

			def twoIdsState: TestState = {
				val state = initState(Seq(jane))
				addTcId(state, jane, janeIdB)
				state
			}

			val snapWithIdB = snapshot(jane.copy(tcIdOpt = Some(aId(janeIdB))))

			it("is reported as an error when reading the current state"){
				val stateV = twoIdsState.reader.getCurrentState[A]
				assert(stateV.errors.exists(_.contains("Expected at most one")))
			}

			it("results in no diff, since reading the current state reported errors"){
				val diffV = twoIdsState.calc.calcDiff(snapWithIdB)
				assert(diffV.errors.nonEmpty)
				assert(diffV.result.forall(_.isEmpty))
			}

			it("does not get duplicated (person and membership) when the TC lists the role under the id that was not picked"){
				val state = twoIdsState
				assert(applyRepeatedly(state, snapWithIdB, 3) === Seq(1, 1, 1))
				val janeCopy = state.maker.getIri(jane.copy(cpId = UriId("Jane_Doe_2")))
				val copyStats = state.tcServer.getStatements(Some(janeCopy), None, None)
				try assert(!copyStats.hasNext, "a duplicate person Jane_Doe_2 was created") finally copyStats.close()
			}
		}

		describe("a TC id shared by two people"){

			Given("Jane_Doe and jane_doe both have TC id pers_0")

			it("is not silently resolved to one of the people when building the TC-id lookup"){
				val lookup = RdfDiffCalc.toTcIdMap[A, TcPerson[A]](Seq(jane, janeDup))
				assert(lookup.size === 2, "one of the two people sharing a TC id was silently dropped")
			}

			it("is reported as an error by the diff calculation"){
				val diffV = initState(Seq(jane, janeDup)).calc.calcDiff(snapshot(jane))
				assert(diffV.errors.nonEmpty)
			}
		}

		describe("a membership whose holder shares a TC id with a person who has a second TC id"){

			Given("jane_doe holds a membership and has TC id pers_0; Jane_Doe has TC ids pers_0 and pers_0b")

			def sharedIdState: TestState = {
				val state = initState(Seq(janeDup), others = Seq(jane))
				addTcId(state, jane, janeIdB)
				state
			}

			val snapWithIdB = snapshot(jane.copy(tcIdOpt = Some(aId(janeIdB))))

			it("does not get a new copy every time the diff is applied, when the TC lists the role under pers_0b"){
				val state = sharedIdState
				assert(countMemberships(state) === 1)
				assert(applyRepeatedly(state, snapWithIdB, 5) === Seq(1, 1, 1, 1, 1))
			}

			it("is reported as an error by the diff calculation"){
				// Jane_Doe holds no membership, so her two TC ids are never read, and nothing is reported
				val diffV = sharedIdState.calc.calcDiff(snapWithIdB)
				assert(diffV.errors.nonEmpty)
			}
		}
	}

	def init(initTcState: Seq[TcState[_ <: TC]], cpOwn: RdfMaker => Seq[Statement]): TestState = {
		val repo = Loading.emptyInMemory
		given factory: ValueFactory = repo.getValueFactory
		val vocab = new CpVocab(factory)
		val meta = new CpmetaVocab(factory)
		val rdfMaker = RdfMaker(vocab, meta)(using Envri.ICOS)

		val tcGraphUri = new URI("http://test.icos.eu/tcState")
		val cpGraphUri = new URI("http://test.icos.eu/cpOwnMetaInstances")
		val tcGraphIri = tcGraphUri.toRdf
		val cpGraphIri = cpGraphUri.toRdf
		val tcServer = new Rdf4jInstanceServer(repo, Seq(tcGraphIri, cpGraphIri), tcGraphIri)
		val cpServer = new Rdf4jInstanceServer(repo, cpGraphIri)

		val cpOwnStats = cpOwn(rdfMaker)
		cpServer.addAll(cpOwnStats)

		tcServer.addAll(initTcState.flatMap(getStatements(rdfMaker, _)))
		val metaReader = new DobjMetaReader(vocab):
			val metaVocab = meta
		val lenses = MetaflowLenses(
			cpLens = RdfLens.cpLens(cpGraphUri, Seq(cpGraphUri)),
			envriLens = RdfLens.metaLens(tcGraphUri, Seq(cpGraphUri, tcGraphUri)),
			docLens = RdfLens.docLens(cpGraphUri, Seq.empty)
		)
		val rdfReader = new RdfReader(metaReader, tcServer, lenses)
		new TestState(new RdfDiffCalc(rdfMaker, rdfReader), rdfReader, rdfMaker, tcServer, cpServer)
	}

	def getStatements[T <: TC](rdfMaker: RdfMaker, state: TcState[T]): Seq[Statement] =
		given TcConf[T] = state.tcConf
		state.networks.flatMap(rdfMaker.getStatements) ++
		state.stations.flatMap(rdfMaker.getStatements) ++
		state.roles.flatMap(rdfMaker.getStatements) ++
		state.roles.map(_.role.holder).flatMap(rdfMaker.getStatements) ++
		state.instruments.flatMap(rdfMaker.getStatements)

end RdfDiffCalcTests

object RdfDiffCalcTests:
	class TestState(
		val calc: RdfDiffCalc, val reader: RdfReader, val maker: RdfMaker,
		val tcServer: InstanceServer, val cpServer: InstanceServer
	)
