package se.lu.nateko.cp.meta.metaflow.icos

import scala.language.unsafeNulls

import akka.actor.ActorRef
import akka.event.LoggingAdapter
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.model.{IRI, Literal, Value, ValueFactory}
import org.eclipse.rdf4j.query.BindingSet
import se.lu.nateko.cp.meta.api.{CustomVocab, SparqlQuery, SparqlRunner, UriId}
import se.lu.nateko.cp.meta.core.data.{InstrumentDeployment as _, *}
import se.lu.nateko.cp.meta.instanceserver.WriteNotifyingInstanceServer
import se.lu.nateko.cp.meta.metaflow.*
import se.lu.nateko.cp.meta.services.{CpVocab, CpmetaVocab, MetadataException}
import se.lu.nateko.cp.meta.utils.Validated
import se.lu.nateko.cp.meta.utils.rdf4j.*

import eu.icoscp.envri.Envri
import java.time.{Instant, LocalDate}

class OtcMetaSource(
	server: WriteNotifyingInstanceServer, sparql: SparqlRunner, vocab: CpVocab, val log: LoggingAdapter
) extends TriggeredMetaSource[OTC.type] {

	private type O = OTC.type
	private type OtcId = TcId[O]
	private type OrgMap = Map[IRI, TcPlainOrg[O]]
	private val otcVocab = new OtcMetaVocab(server.factory)
	private given Envri = Envri.ICOS

	override def registerListener(actor: ActorRef): Unit = {
		server.setSubscriber(() => actor ! 1)
	}

	override def readState: Validated[State] = for(
		comms <- getComments;
		people <- getPeople;
		otherOrgs <- getCompsAndInsts;
		events <- getStationEvents;
		stations <- getStations(otherOrgs, comms, events);
		orgs = stations ++ otherOrgs;
		membs <- getMemberships(orgs, people);
		sensorLookup <- getSensorDeployment;
		instrumentDeployments <- getInstrumentDeployments(stations);
		instruments <- getInstruments(orgs, sensorLookup, instrumentDeployments)
	) yield new TcState(stations.values.toSeq, Nil, membs, instruments)

	private def getStations(
		orgs: OrgMap, comments: Map[IRI, Seq[String]], events: Map[IRI, Seq[StationEvent]]
	): Validated[Map[IRI, TcStation[O]]] = {
		val q = """
			|prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
			|select *
			|from <http://meta.icos-cp.eu/resources/otcmeta/>
			|where{
			|	{
			|		select ?st (max(?deplInfo) as ?di) where{
			|			?depl otc:toStation ?st .
			|			optional {?depl otc:hasEndTime ?deplEnd}
			|			bind(if(bound(?deplEnd), concat(str(?deplEnd), str(?depl)), ?depl) as ?deplInfo)
			|		}
			|		group by ?st
			|	}
			|	?st otc:hasName ?name .
			|	optional {?st otc:hasStationId ?stationId }
			|	optional {?st otc:EDIOS_ID ?ediosId }
			|	optional {?st otc:OceanSITES_ID ?oceanSitesId }
			|	optional {?st otc:WIGOS_ID ?wigosId }
			|	bind(coalesce(?stationId, ?oceanSitesId, ?ediosId, ?wigosId) as ?id)
			|	filter(bound(?id))
			|	bind(if(isIri(?di), ?di, iri(substr(?di, 11))) as ?depl)
			|	?depl otc:ofPlatform ?plat .
			|	optional {?plat otc:hasLatitude ?lat ; otc:hasLongitude ?lon }
			|	optional {?plat otc:hasSpatialReference ?geoJson }
			|	optional {?plat otc:hasPicture ?picture }
			|	optional {?plat rdfs:seeAlso ?seeAlsoPlat }
			|	optional {?st otc:countryCode ?countryCode }
			|	optional {?st otc:hasStationClass ?stationClass }
			|	optional {?st otc:hasOperationalPeriod ?operationalPeriod }
			|	optional {?st otc:hasResponsibleOrg ?respOrg }
			|	optional {?st rdfs:seeAlso ?seeAlsoSt }
			|}
		|""".stripMargin

		getLookupV(q, "st"){(b, tcId) =>
			for(
				stUri <- qresValueReq(b, "st").flatMap(ensureIriValue);
				platUri <- qresValueReq(b, "plat").flatMap(ensureIriValue);
				latOpt <- qresValue(b, "lat").flatMap(parseDouble).optional;
				lonOpt <- qresValue(b, "lon").flatMap(parseDouble).optional;
				geoJsonOpt <- qresValue(b, "geoJson").map(_.stringValue).optional;
				statClass <- qresValue(b, "stationClass").map(v => IcosStationClass.valueOf(v.stringValue)).optional;
				operationalPeriod <- qresValue(b, "operationalPeriod").map(_.stringValue).optional;
				ccode <- qresValue(b, "countryCode").flatMap{v =>
					val ccStr = v.stringValue
					CountryCode.unapply(ccStr).fold(Validated.error(s"Bad country code $ccStr")){
						Validated.ok
					}
				}.optional;
				stIdStr <- qresValueReq(b, "id").map(_.stringValue);
				name <- qresValueReq(b, "name").map(_.stringValue);
				posOpt = for(lat <- latOpt; lon <- lonOpt) yield Position(lat, lon, None, Some(s"$name position"), None);
				coverOpt <- (new Validated(geoJsonOpt, Nil)).flatMap{geoJson =>
					Validated.fromTry(GeoJson.toFeature(geoJson)).map(_.withLabel(s"$name geo-coverage"))
				}.optional;
				pictUri <- qresValue(b, "picture").flatMap(parseUriLiteral).optional;
				websitePlat <- qresValue(b, "seeAlsoPlat").flatMap(ensureIriValue).optional;
				websiteSt <- qresValue(b, "seeAlsoSt").flatMap(ensureIriValue).optional;
				respOrg <- qresValue(b, "respOrg").flatMap(ensureIriValue).optional
			) yield{

				TcStation[O](
					cpId = stationId(UriId.escaped(stIdStr)),
					tcId = tcId,
					core = Station(
						org = Organization(
							self = UriResource(
								uri = otcVocab.dummyUri,
								label = Some(stIdStr),
								comments = comments.getOrElse(stUri, Nil) ++ comments.getOrElse(platUri, Nil)
							),
							name = name,
							email = None,
							website = websiteSt.orElse(websitePlat).map(_.toJava),
							webpageDetails = None
						),
						id = stIdStr,
						location = posOpt,
						coverage = coverOpt,
						responsibleOrganization = None,
						pictures = pictUri.toSeq,
						countryCode = ccode,
						specificInfo = OtcStationSpecifics(
							theme = None,
							stationClass = statClass,
							labelingDate = None,
							discontinued = false,
							operationalPeriod = operationalPeriod,
							timeZoneOffset = None,
							documentation = Seq.empty,
							events = events.getOrElse(stUri, Nil)
						),
						funding = None,
						networks = Nil
					),
					responsibleOrg = respOrg.flatMap(orgs.get),
					funding = Nil,
					networks = Nil
				)
			}
		}.map(_.toMap)
	}

	private def getStationEvents: Validated[Map[IRI, Seq[StationEvent]]] = {
		val q = """prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
		|select ?event ?st ?descr ?start ?end where{
		|	?event a otc:StationEvent ; otc:ofStation ?st ; otc:hasEventDescription ?descr .
		|	optional{ ?event otc:hasStartTime ?start }
		|	optional{ ?event otc:hasEndTime ?end }
		|}""".stripMargin

		getLookupV(q, "event"){(b, tcId) =>
			for
				st <- qresValueReq(b, "st").flatMap(ensureIriValue);
				descr <- qresValueReq(b, "descr").map(_.stringValue.trim)
			yield st -> StationEvent(
				self = UriResource(vocab.getStationEvent(TcConf.tcScopedId[O](UriId(tcId.id))).toJava, None, Nil),
				description = descr,
				start = parseLocalDate(b.getValue("start")),
				stop = parseLocalDate(b.getValue("end"))
			)
		}.map(_.map(_._2).groupMap(_._1)(_._2).view.mapValues(
			_.sortBy(ev => (ev.start.map(_.toEpochDay), ev.description))
		).toMap)
	}

	private def getCompsAndInsts: Validated[Map[IRI, TcGenericOrg[O]]] = {
		val q = """prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
		|select distinct ?org ?name ?label where{
		|	values ?orgClass {otc:Organization otc:CommercialCompany otc:AcademicInstitution otc:Funder}
		|	?org a ?orgClass .
		|	?org otc:hasName ?name .
		|	filter not exists {?org a otc:Station}
		|	optional{?org rdfs:label ?label }
		|}""".stripMargin

		getLookup(q, "org"){(b, tcId) => TcGenericOrg(
			cpId = UriId(tcId.id),
			tcIdOpt = Some(tcId),
			org = Organization(
				self = UriResource(EtcMetaSource.dummyUri, Option(b.getValue("label")).map(_.stringValue), Nil),
				name = b.getValue("name").stringValue,
				email = None,
				website = None,
				webpageDetails = None
			)
		)}.map(_.toMap)
	}

	private def getPeople: Validated[Map[IRI, TcPerson[O]]] = {
		val q = """prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
		|select distinct * where{
		|	?p a otc:Person .
		|	?p otc:hasFirstName ?fname .
		|	?p otc:hasLastName ?lname .
		|	optional{?p otc:hasEmail ?email }
		|	optional{?p otc:hasOrcidId ?orcid }
		|}""".stripMargin

		getLookup(q, "p"){(b, tcId) =>
			val fname = b.getValue("fname").stringValue
			val lname = b.getValue("lname").stringValue
			TcPerson(
				cpId = CpVocab.getPersonCpId(fname, lname),
				tcIdOpt = Some(tcId),
				fname = fname,
				lname = lname,
				email = Option(b.getValue("email")).map(_.stringValue.toLowerCase),
				orcid = Option(b.getValue("orcid")).flatMap(v => Orcid.unapply(v.stringValue))
			)
		}.map(_.toMap)
	}

	private def getComments: Validated[Map[IRI, Seq[String]]] = {
		val q = """select *
			|from <http://meta.icos-cp.eu/resources/otcmeta/>
			|where{ ?iri rdfs:comment ?comm }
		|""".stripMargin
		getLookupV(q, "iri"){(b, _) =>
			qresValueReq(b, "comm").map(_.stringValue)
		}.map(_.groupMap(_._1)(_._2))
	}

	private def getLookup[T](query: String, entVar: String)(maker: (BindingSet, TcId[O]) => T): Validated[IndexedSeq[(IRI, T)]] = {
		getLookupV(query, entVar)((bs, id) => Validated(maker(bs, id)))
	}

	private def getLookupV[T](query: String, entVar: String)(maker: (BindingSet, TcId[O]) => Validated[T]): Validated[IndexedSeq[(IRI, T)]] = {
		Validated(sparql.evaluateTupleQuery(SparqlQuery(query))).flatMap{iter =>
			val entValids = iter.toIndexedSeq.map{b =>
				for(
					entIri <- qresValueReq(b, entVar)
						.collect{case iri: IRI => iri}
						.require(s"Expected $entVar to be an IRI, got something else");
					ent <- maker(b, TcConf.makeId[O](entIri.getLocalName))
				) yield entIri -> ent
			}
			Validated.sequence(entValids)
		}
	}

	private def qresValue(bs: BindingSet, vname: String): Validated[Value] =
		new Validated(Option(bs.getValue(vname)))

	private def qresValueReq(bs: BindingSet, vname: String): Validated[Value] =
		qresValue(bs, vname).require(s"Variable $vname absent in SPARQL query results")

	private def getMemberships(orgs: Map[IRI, TcOrg[O]], pers: Map[IRI, TcPerson[O]]): Validated[Seq[Membership[O]]] = {
		val q = """prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
		|select * where{
		|	?role a otc:AssumedRole .
		|	?role otc:hasRole ?roleKind .
		|	?role otc:atOrganization ?org .
		|	?role otc:hasHolder ?person .
		|	optional{?role otc:hasAttributionWeight ?weight}
		|	optional{?role otc:hasStartTime ?start}
		|	optional{?role otc:hasEndTime ?end}
		|}""".stripMargin

		getLookup(q, "role"){(b, tcId) =>
			val orgIri = b.getValue("org").asInstanceOf[IRI]
			inline def orgError = s"Organization $orgIri not found, maybe it's a station without a platform deployment"
			val role = new AssumedRole[O](
				kind = otcVocab.Roles.map(b.getValue("roleKind").asInstanceOf[IRI]),
				holder = pers(b.getValue("person").asInstanceOf[IRI]),
				org = orgs.get(orgIri).getOrElse(throw MetadataException(orgError)),
				weight = Option(b.getValue("weight")).map(_.stringValue.toInt),
				extra = None
			)
			Membership[O](
				cpId = UriId(tcId.id),
				role = role,
				start = parseDate(b.getValue("start")),
				stop = parseDate(b.getValue("end"))
			)
		}.map(_.map(_._2))
	}

	private def getInstruments(
		orgLookup: Map[IRI, TcOrg[O]],
		sensorLookup: Map[OtcId, Seq[UriId]],
		deploymentLookup: Map[OtcId, Seq[InstrumentDeployment[O]]]
	): Validated[IndexedSeq[TcInstrument[O]]] = {
		val q = """
			|prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
			|select distinct ?instr ?model ?deviceName ?serNum ?name ?vendor ?owner where{
			|	{
			|		values ?kind {otc:Instrument otc:Sensor}
			|		?instr a ?kind ; otc:device ?device .
			|	} union {
			|		?instr a otc:Sensor_Instance ; otc:is_an_instance_of_sensor ?device .
			|	}
			|	optional{ ?device otc:hasModelName ?model }
			|	optional{ ?device otc:hasName ?deviceName }
			|	optional{ ?device otc:hasManufacturer ?vendor }
			|	optional{ ?instr otc:hasOwner ?owner }
			|	optional{ ?instr otc:hasSerialNumber ?serNum }
			|	optional{ ?instr otc:hasName ?name }
			|}
		|""".stripMargin
		getLookupV(q, "instr"){(b, tcId) =>
			for(
				modelOpt <- qresValue(b, "model").flatMap(parseString).optional;
				deviceNameOpt <- qresValue(b, "deviceName").flatMap(parseString).optional;
				model = modelOpt.orElse(deviceNameOpt).getOrElse(CpmetaVocab.defaultInstrModel);
				sn <- qresValue(b, "serNum").flatMap(parseString).orElse(CpmetaVocab.defaultSerialNum);
				nameOpt <- qresValue(b, "name").flatMap(parseString).optional;
				vendorOpt <- qresValue(b, "vendor").collect{case iri: IRI => iri}.optional;
				ownerOpt <- qresValue(b, "owner").collect{case iri: IRI => iri}.optional
			) yield
				TcInstrument[O](
					tcId = tcId,
					model = model,
					sn = sn,
					name = nameOpt.orElse(deviceNameOpt),
					partsCpIds = sensorLookup.getOrElse(tcId, Nil),
					vendor = vendorOpt.flatMap(orgLookup.get),
					owner = ownerOpt.flatMap(orgLookup.get),
					deployments = deploymentLookup.getOrElse(tcId, Nil)
				)
		}.map(_.map(_._2))
	}

	private def getInstrumentDeployments(
		stationLookup: Map[IRI, TcStation[O]]
	): Validated[Map[OtcId, Seq[InstrumentDeployment[O]]]] = {
		val q = """
			|prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
			|select distinct ?depl ?instr ?st ?start ?end where{
			|	{
			|		?depl a otc:InstrumentDeployment ;
			|			otc:ofInstrument ?instr ;
			|			otc:toPlatform ?plat .
			|	} union {
			|		?depl a otc:SensorDeployment ;
			|			otc:ofSensor ?instr ;
			|			otc:toInstrument ?plat .
			|	}
			|	?platDepl otc:ofPlatform ?plat ; otc:toStation ?st .
			|	filter not exists {?platDepl otc:hasEndTime ?platformDeploymentEnd}
			|	optional{ ?depl otc:hasStartTime ?start }
			|	optional{ ?depl otc:hasEndTime ?end }
			|}
		|""".stripMargin

		getLookupV(q, "depl"){(b, tcId) =>
			for(
				instr <- qresValueReq(b, "instr").flatMap(ensureIriValue);
				st <- qresValueReq(b, "st").flatMap(ensureIriValue);
				station <- new Validated(stationLookup.get(st)).require(s"Station $st not found for OTC instrument deployment $tcId")
			) yield TcConf.makeId[O](instr.getLocalName) -> InstrumentDeployment[O](
				cpId = UriId(tcId.id),
				stationTcId = station.tcId,
				stationUriId = station.cpId,
				pos = None,
				variable = None,
				start = parseDate(b.getValue("start")),
				stop = parseDate(b.getValue("end"))
			)
		}.map(_.map(_._2).groupMap(_._1)(_._2))
	}

	private def getSensorDeployment: Validated[Map[OtcId, Seq[UriId]]] = {
		val q = """|
			prefix otc: <http://meta.icos-cp.eu/ontologies/otcmeta/>
			select distinct ?instr ?sensor where{
				?depl otc:toInstrument ?instr ; otc:ofSensor ?sensor .
				filter not exists {?depl otc:hasEndTime ?deplEnd}
			}
		|""".stripMargin
		getLookupV(q, "instr"){(b, instrId) =>
			qresValueReq(b, "sensor")
				.collect{case iri: IRI => instrId -> TcConf.tcScopedId[O](UriId(iri))}
				.require(s"sensor not found for instrument $instrId")
		}.map(_.groupMap(_._2._1)(_._2._2))
	}

	private def parseLocalDate(v: Value): Option[LocalDate] = v match {
		case lit: Literal if lit.getDatatype == XSD.DATE =>
			scala.util.Try(LocalDate.parse(lit.stringValue.take(10))).toOption
		case _ => None
	}

	private def parseDate(v: Value): Option[Instant] = v match {
		case lit: Literal if lit.getDatatype == XSD.DATE =>
			Some(Instant.parse(lit.stringValue + "T12:00:00Z"))
		case _ => None
	}

	private def parseLiteral(v: Value, dtype: IRI): Validated[String] = v match {
		case lit: Literal if lit.getDatatype === dtype =>
			Validated.ok(lit).map(_.stringValue.trim)
		case _ =>
			Validated.error(s"Expected $v to be a RDF literal of type $dtype")
	}

	private def parseDouble(v: Value) = parseLiteral(v, XSD.DOUBLE).map(_.toDouble)
	private def parseString(v: Value) = parseLiteral(v, XSD.STRING)
	private def parseUriLiteral(v: Value) = parseLiteral(v, XSD.ANYURI).map(new java.net.URI(_))
	private def ensureIriValue(v: Value): Validated[IRI] = v match{
		case iri: IRI => Validated.ok(iri)
		case _ => Validated.error(s"expected an IRI value, got $v")
	}

}

class OtcMetaVocab(val factory: ValueFactory) extends CustomVocab{

	given bup: BaseUriProvider = makeUriProvider("http://meta.icos-cp.eu/ontologies/otcmeta/")

	val dummyUri = new java.net.URI(bup.baseUri + "dummy")

	// val hasHolder = getRelativeRaw("hasHolder")
	// val hasRole = getRelativeRaw("hasRole")
	// val atOrganization = getRelativeRaw("atOrganization")

	// val spatialReference = getRelativeRaw("hasSpatialReference")
	// val hasStartTime = getRelativeRaw("hasStartTime")
	// val hasEndTime = getRelativeRaw("hasEndTime")

	// val assumedRoleClass = getRelativeRaw("AssumedRole")

	object Roles{
		val dataSubmitter = getRelativeRaw("dataSubmitter")
		val engineer = getRelativeRaw("engineer")
		val pi = getRelativeRaw("pi")
		val researcher = getRelativeRaw("researcher")

		val map: Map[IRI, Role] = Map(
			dataSubmitter -> DataManager,
			engineer -> Engineer,
			pi -> PI,
			researcher -> Researcher
		)
	}
}
