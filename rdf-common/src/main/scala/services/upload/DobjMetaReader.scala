package se.lu.nateko.cp.meta.services.upload

import scala.language.unsafeNulls

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.vocabulary.{RDF, RDFS}
import se.lu.nateko.cp.meta.api.RdfLens
import se.lu.nateko.cp.meta.core.data.*
import se.lu.nateko.cp.meta.core.data.OptionalOneOrSeq.fromSeq
import se.lu.nateko.cp.meta.instanceserver.{TriplestoreConnection, StatementSource}
import se.lu.nateko.cp.meta.services.CpVocab
import se.lu.nateko.cp.meta.utils.rdf4j.*
import se.lu.nateko.cp.meta.utils.{Validated, parseCommaSepList, parseJsonStringArray}

import java.net.URI as JavaUri
import java.time.{Instant, LocalDate, ZoneId}
import scala.collection.mutable
import scala.util.Try


trait DobjMetaReader(val vocab: CpVocab) extends CpmetaReader:
	import StatementSource.*
	import RdfLens.{MetaConn, DocConn, DobjConn, GlobConn}

	def getSpecification(spec: IRI)(using DocConn): Validated[DataObjectSpec] =
		for
			self <- getLabeledResource(spec)
			projectUri <- getSingleUri(spec, metaVocab.hasAssociatedProject)
			project <- getProject(projectUri)
			dataThemeUri <- getSingleUri(spec, metaVocab.hasDataTheme)
			dataTheme <- getDataTheme(dataThemeUri)
			formatUri <- getSingleUri(spec, metaVocab.hasFormat)
			format <- getObjectFormat(formatUri)
			specificDatasetType <- getSpecDatasetType(spec)
			encoding <- getLabeledResource(spec, metaVocab.hasEncoding)
			dataLevel <- getSingleInt(spec, metaVocab.hasDataLevel)
			datasetSpecUri <- getOptionalUri(spec, metaVocab.containsDataset)
			datasetSpec <- datasetSpecUri.map(getDatasetSpec).sinkOption
			documentation <- getDocumentationObjs(spec)
			keywords <- getOptionalString(spec, metaVocab.hasKeywords)
		yield
			DataObjectSpec(
				self = self,
				project = project,
				theme = dataTheme,
				format = format,
				specificDatasetType = specificDatasetType,
				encoding = encoding,
				dataLevel = dataLevel,
				datasetSpec = datasetSpec,
				documentation = documentation,
				keywords = keywords.map(s => parseCommaSepList(s).toIndexedSeq)
			)

	def getObjSpecFormat(spec: IRI)(using MetaConn): Validated[IRI] =
		getSingleUri(spec, metaVocab.hasFormat)

	def getObjFormatForDobj(dobj: IRI)(using GlobConn): Validated[IRI] =
		getSingleUri(dobj, metaVocab.hasObjectSpec).flatMap(getObjSpecFormat)

	def getObjSubmitter(dobj: IRI): GlobConn ?=> Validated[IRI] =
		getSingleUri(dobj, metaVocab.wasSubmittedBy).flatMap: subm =>
			getSingleUri(subm, metaVocab.prov.wasAssociatedWith)

	private def getDatasetSpec(ds: IRI): MetaConn ?=> Validated[DatasetSpec] =
		for
			self <- getLabeledResource(ds)
			resolution <- getOptionalString(ds, metaVocab.hasTemporalResolution)
		yield
			DatasetSpec(
				self = self,
				resolution = resolution
			)

	def getSpecDatasetType(spec: IRI)(using MetaConn): Validated[DatasetType] =
		getSingleUri(spec, metaVocab.hasSpecificDatasetType).flatMap(getDatasetType)

	private def getDatasetType(iri: IRI): Validated[DatasetType] =
		if (iri === metaVocab.stationTimeSeriesDs) Validated.ok(DatasetType.StationTimeSeries)
		else if (iri === metaVocab.spatioTemporalDs) Validated.ok(DatasetType.SpatioTemporal)
		else Validated.error(s"URL $iri does not correspond to any of the expected dataset type instances")

	// only usable for doc objects associated to the metadata items (not colls or dobjs)
	private def getDocumentationObjs(item: IRI): DocConn ?=> Validated[Seq[PlainStaticObject]] =
		Validated.sequence(getUriValues(item, metaVocab.hasDocumentationObject).map(getPlainDocObject))

	def getOptionalStation(station: IRI): DocConn ?=> Validated[Option[Station]] =
		if hasStatement(station, metaVocab.hasStationId, null) then
			getStation(station).map(Some.apply)
		else Validated.ok(None)

	def getNetwork(iri: IRI): DocConn ?=> Validated[Network] = {
		for {
			label <- getOptionalString(iri, RDFS.LABEL)
			website <- getOptionalUri(iri, RDFS.SEEALSO).map(_.map(_.toJava))
		}
		yield
			val descriptions = getStringValues(iri, RDFS.COMMENT)
			Network(UriResource(iri.toJava, label, descriptions), website)
	}

	def getStation(stat: IRI): DocConn ?=> Validated[Station] =
		for
			org <- getOrganization(stat)
			id <- getSingleString(stat, metaVocab.hasStationId)
			locationOpt <- getStationLocation(stat, Some(org.name)).optional
			coverageUri <- getOptionalUri(stat, metaVocab.hasSpatialCoverage)
			coverage <- coverageUri.map(getCoverage[MetaConn]).sinkOption
			responsibleOrganizationUri <- getOptionalUri(stat, metaVocab.hasResponsibleOrganization)
			responsibleOrganization <- responsibleOrganizationUri.map(getOrganization).sinkOption
			specificInfo <- getStationSpecifics(stat)
			countryCode <- getOptionalString(stat, metaVocab.countryCode)
			funding <- getFundings(stat)
			networks <- Validated.sequence(getUriValues(stat, metaVocab.hasAssociatedNetwork).map(getNetwork))
		yield
			val labeledCov = coverage.map: cov =>
				if cov.label.isDefined then cov else cov.withLabel(org.name)
			Station(
				org = org,
				id = id,
				location = locationOpt,
				coverage = labeledCov,
				responsibleOrganization = responsibleOrganization,
				specificInfo = specificInfo,
				pictures = getUriLiteralValues(stat, metaVocab.hasDepiction),
				countryCode = countryCode.flatMap(CountryCode.unapply),
				funding = Option(funding).filterNot(_.isEmpty).map(_.sorted(using fundingOrder)),
				networks = networks
			)

	private def getStationSpecifics(stat: IRI): DocConn ?=> Validated[StationSpecifics] = mc ?=>
		val types = getTypes(stat).toSet
		if types.contains(metaVocab.sites.stationClass) then
			for
				sites <- Validated.sequence(getUriValues(stat, metaVocab.operatesOn).map(getSite))
				ecosystems <- Validated.sequence:
					getUriValues(stat, metaVocab.hasEcosystemType).map(getLabeledResource)
				climateZoneUri <- getOptionalUri(stat, metaVocab.hasClimateZone)
				climateZone <- climateZoneUri.map(getLabeledResource).sinkOption
				meanAnnualTemp <- getOptionalFloat(stat, metaVocab.hasMeanAnnualTemp)
				meanAnnualPrecip <- getOptionalFloat(stat, metaVocab.hasMeanAnnualPrecip)
				operationalPeriod <- getOptionalString(stat, metaVocab.hasOperationalPeriod)
				discontinued <- getOptionalBool(stat, metaVocab.isDiscontinued)
				documentation <- getDocumentationObjs(stat)
			yield
				SitesStationSpecifics(
					sites = sites,
					ecosystems = ecosystems,
					climateZone = climateZone,
					meanAnnualTemp = meanAnnualTemp,
					meanAnnualPrecip = meanAnnualPrecip,
					operationalPeriod = operationalPeriod,
					discontinued = discontinued.getOrElse(false),
					documentation = documentation
				)
		else if types.contains(metaVocab.ecoStationClass) then
			for
				icosSpecs <- getBasicIcosSpecifics(stat, vocab.etc)
				climateZoneUri <- getOptionalUri(stat, metaVocab.hasClimateZone)
				climateZone <- climateZoneUri.map(getLabeledResource).sinkOption
				ecosystemTypeUri <- getOptionalUri(stat, metaVocab.hasEcosystemType)
				ecosystemType <- ecosystemTypeUri.map(getLabeledResource).sinkOption
				meanAnnualTemp <- getOptionalFloat(stat, metaVocab.hasMeanAnnualTemp)
				meanAnnualPrecip <- getOptionalFloat(stat, metaVocab.hasMeanAnnualPrecip)
				meanAnnualRad <- getOptionalFloat(stat, metaVocab.hasMeanAnnualRadiation)
			yield
				EtcStationSpecifics(icosSpecs).copy(
					climateZone = climateZone,
					ecosystemType = ecosystemType,
					meanAnnualTemp = meanAnnualTemp,
					meanAnnualPrecip = meanAnnualPrecip,
					meanAnnualRad = meanAnnualRad,
					stationDocs = getUriLiteralValues(stat, metaVocab.hasDocumentationUri),
					stationPubs = getUriLiteralValues(stat, metaVocab.hasAssociatedPublication)
				)
		else if types.contains(metaVocab.atmoStationClass) then
			for
				spec <- getBasicIcosSpecifics(stat, vocab.atc)
				wigosId <- getOptionalString(stat, metaVocab.hasWigosId)
			yield
				AtcStationSpecifics(spec, wigosId)
		else if types.contains(metaVocab.oceStationClass) then
			for
				spec <- getBasicIcosSpecifics(stat, vocab.otc)
				events <- getStationEvents(stat)
			yield spec.copy(events = events)
		else if types.contains(metaVocab.cityStationClass) then
			for
				timeZoneOffset <- getOptionalInt(stat, metaVocab.hasTimeZoneOffset)
				networkStr <- getOptionalString(stat, metaVocab.belongsToNetwork)
			yield IcosCitiesStationSpecifics(
				timeZoneOffset,
				networkStr.fold(CityNetwork.Unspecified)(cityNetworkFromStr)
			)
		else Validated.ok(NoStationSpecifics)
	end getStationSpecifics

	private def getStationEvents(stat: IRI)(using MetaConn): Validated[Seq[StationEvent]] =
		Validated.sequence:
			getUriValues(stat, metaVocab.hasStationEvent).map: eventUri =>
				for
					self        <- getLabeledResource(eventUri)
					description <- getSingleString(eventUri, metaVocab.hasEventDescription)
					start       <- getOptionalLocalDate(eventUri, metaVocab.hasStartDate)
					stop        <- getOptionalLocalDate(eventUri, metaVocab.hasEndDate)
				yield StationEvent(self, description, start, stop)
		.map(_.sortBy(ev => (ev.start.map(_.toEpochDay), ev.description)))

	private def getBasicIcosSpecifics(stat: IRI, thematicCenter: IRI)(using DocConn): Validated[OtcStationSpecifics] =
		for
			lblDate <- getLabelingDate(stat)
			themeUri <- getOptionalUri(thematicCenter, metaVocab.hasDataTheme)
			theme <- themeUri.map(getDataTheme).sinkOption
			stationClass <- getOptionalString(stat, metaVocab.hasStationClass)
			operationalPeriod <- getOptionalString(stat, metaVocab.hasOperationalPeriod)
			timeZoneOffset <- getOptionalInt(stat, metaVocab.hasTimeZoneOffset)
			discontOpt <- getOptionalBool(stat, metaVocab.isDiscontinued)
			documentation <- getDocumentationObjs(stat)
		yield
			OtcStationSpecifics(
				theme = theme,
				stationClass = stationClass.map(IcosStationClass.valueOf),
				labelingDate = lblDate,
				discontinued = discontOpt.getOrElse(false),
				operationalPeriod = operationalPeriod,
				timeZoneOffset = timeZoneOffset,
				documentation = documentation,
				events = Nil
			)

	private def getLabelingDate(stat: IRI)(using conn: TriplestoreConnection): Validated[Option[LocalDate]] =
		//one-off local hack to avoid extensive config for fetching the labeling date from the labeling app metadata layer
		val vf = conn.factory

		val ctxts = Seq(
			"http://meta.icos-cp.eu/resources/stationentry/",
			"http://meta.icos-cp.eu/resources/stationlabeling/"
		).map(vf.createIRI)

		// overriding the graph view to the labeling graphs only
		given StatementSource = conn.withReadContexts(ctxts)

		val Seq(prodStLink, appStatus, statusDate) = Seq(
				"hasProductionCounterpart", "hasApplicationStatus", "hasAppStatusDate"
			)
			.map(vf.createIRI("http://meta.icos-cp.eu/ontologies/stationentry/", _))

		val labelingDate = getPropValueHolders(prodStLink, vocab.lit(stat.toJava))
			.filter: provSt =>
				hasStatement(provSt, appStatus, vf.createLiteral(CpVocab.LabeledStationStatus))
			.headOption
			.map: labeledSt =>
				getOptionalInstant(labeledSt, statusDate)
					.map(_.map(_.atZone(ZoneId.of("UTC")).toLocalDate))

		labelingDate.sinkOption.map(_.flatten)

	protected def getStationTimeSerMeta(
		dobj: IRI, vtLookup: VarMetaLookup, prod: Option[DataProduction], docConn: DocConn
	): DobjConn ?=> Validated[StationTimeSeriesMeta] = dobjConn ?=>
		val resV = for
			acqUri <- getSingleUri(dobj, metaVocab.wasAcquiredBy)
			instrumentsSeq <- Validated.sequence(getUriValues(acqUri, metaVocab.wasPerformedWith).map(getInstrumentLite))
			stationUri <- getSingleUri(acqUri, metaVocab.prov.wasAssociatedWith)
			station <- getStation(stationUri)(using docConn)
			siteUri <- getOptionalUri(acqUri, metaVocab.wasPerformedAt)
			site <- siteUri.map(getSite).sinkOption
			startOpt <- getOptionalInstant(acqUri, metaVocab.prov.startedAtTime)
			stopOpt <- getOptionalInstant(acqUri, metaVocab.prov.endedAtTime)
			samplingPointUri <- getOptionalUri(acqUri, metaVocab.hasSamplingPoint)
			samplingPoint <- samplingPointUri.map(getPosition).sinkOption
			samplingHeight <- getOptionalFloat(acqUri, metaVocab.hasSamplingHeight)
			nRows <- getOptionalInt(dobj, metaVocab.hasNumberOfRows)
			coverageUri <- getOptionalUri(dobj, metaVocab.hasSpatialCoverage)
			coverage <- coverageUri.map(getCoverage).sinkOption
			columnNames <- getOptionalString(dobj, metaVocab.hasActualColumnNames)
		yield
			val instrument = instrumentsSeq.toList match
				case Nil => None
				case single :: Nil => Some(Left(single))
				case many => Some(Right(many))

			val acqIntervalOpt = for start <- startOpt; stop <- stopOpt yield TimeInterval(start, stop)
			val acq = DataAcquisition(
				station = station,
				site = site,
				interval = acqIntervalOpt,
				instrument = instrument,
				samplingPoint = samplingPoint,
				samplingHeight = samplingHeight
			)

			val lblCoverage = coverage.map: cov =>
				if cov.label.isDefined then cov else cov.withLabel(station.org.name)

			val columnsOptV = columnNames.flatMap(parseJsonStringArray)
				.map:
					_.flatMap(vtLookup.lookup).toIndexedSeq
				.orElse: //if no actualColumnNames info is available, then all the plain mandatory columns have to be there
					Some(vtLookup.plainMandatory)
				.filter(_.nonEmpty)
				.map: columns =>
					acqIntervalOpt match
						case None => Validated.ok(columns)
						case Some(interval) =>
							addInstrDeplInfo(stationUri, station.org, interval, columns)
			columnsOptV.sinkOption.map: columnsOpt =>
				StationTimeSeriesMeta(acq, prod, nRows, lblCoverage, columnsOpt)
		resV.flatMap(identity)
	end getStationTimeSerMeta

	private def addInstrDeplInfo(
		stationUri: IRI, station: Organization, acqInterval: TimeInterval, cols: Seq[VarMeta]
	): MetaConn ?=> Validated[Seq[VarMeta]] =

		def isRelevantFor(vm: VarMeta)(
			variableName: Option[String], forProperty: Option[JavaUri], start: Option[Instant], stop: Option[Instant]
		): Boolean =
			variableName.contains(vm.label) &&                    //variable name matches
			forProperty.exists(_ === vm.model.uri) &&             //variable metadata URI matches
			start.fold(true)(start => start.isBefore(acqInterval.stop)) && //starts before data collection end
			stop.fold(true)(stop => stop.isAfter(acqInterval.start))       //ends after data collection start

		// a cheap look at the deployment, to avoid reading the irrelevant ones in full
		def mayBeRelevant(depl: IRI): Boolean =
			val relevance = for
				variableName <- getOptionalString(depl, metaVocab.hasVariableName)
				forProperty <- getOptionalUri(depl, metaVocab.ssn.forProperty)
				start <- getOptionalInstant(depl, metaVocab.hasStartTime)
				stop <- getOptionalInstant(depl, metaVocab.hasEndTime)
			yield
				cols.exists(isRelevantFor(_)(variableName, forProperty.map(_.toJava), start, stop))
			// if the deployment metadata is broken, reading it in full will report the problem
			relevance.result.getOrElse(true) || relevance.errors.nonEmpty

		val deploymentVs = getPropValueHolders(metaVocab.atOrganization, stationUri)
			.collect:
				case depl if hasStatement(depl, RDF.TYPE, metaVocab.ssn.deploymentClass) && mayBeRelevant(depl) =>
					val instrs = getPropValueHolders(metaVocab.ssn.hasDeployment, depl).toList
					val instr = instrs match
						case Nil => Validated.error(s"No instruments for deployment $depl")
						case one :: Nil => Validated.ok(one)
						case many => Validated.error(s"Too many instruments for deployment $depl")
					instr.flatMap(getInstrumentDeployment(depl, _, station))
			.toIndexedSeq
		Validated.sequence(deploymentVs).map: deployments =>
			cols.map: vm =>
				val deps: Seq[InstrumentDeployment] = deployments.filter: dep =>
					isRelevantFor(vm)(dep.variableName, dep.forProperty.map(_.uri), dep.start, dep.stop)
				vm.copy(instrumentDeployments = Some(deps).filter(_.nonEmpty))
	end addInstrDeplInfo

	protected def getSpatioTempMeta(
		dobj: IRI, vtLookup: VarMetaLookup, prodOpt: Option[DataProduction], docConn: DocConn
	)(using DobjConn): Validated[SpatioTemporalMeta] =

		val prodV = new Validated(prodOpt)

		for
			title <- getSingleString(dobj, metaVocab.dcterms.title)
			description <- getOptionalString(dobj, metaVocab.dcterms.description)
			covIri <- getSingleUri(dobj, metaVocab.hasSpatialCoverage)
			coverage <- getCoverage(covIri)
			temporal <- getTemporalCoverage(dobj)
			acqOpt <- getOptionalUri(dobj, metaVocab.wasAcquiredBy)
			stationOpt <- acqOpt.map(getOptionalUri(_, metaVocab.prov.wasAssociatedWith)).sinkOption
			station <- stationOpt.flatten.map(getStation(_)(using docConn)).sinkOption
			samplingHeightOpt <- acqOpt.map(getOptionalFloat(_, metaVocab.hasSamplingHeight)).sinkOption
			prod <- prodV.require("Production info must be provided for a spatial data object")
			variables <- Validated.sequence(getUriValues(dobj, metaVocab.hasActualVariable).map(getL3VarInfo(_, vtLookup)))
		yield
			SpatioTemporalMeta(
				title = title,
				description = description,
				spatial = coverage,
				temporal = temporal,
				station = station,
				samplingHeight = samplingHeightOpt.flatten,
				productionInfo = prod,
				variables = Some(variables.flatten).filterNot(_.isEmpty)
			)

	def getContributors(objIri: IRI, contribPredicate: IRI)(using conn: DobjConn | DocConn): Validated[IndexedSeq[Agent]] = 
		import se.lu.nateko.cp.meta.services.citation.AttributionProvider.agentOrdering
		getUriValues(objIri, contribPredicate) match
			case IndexedSeq(contribSeq) if getTypes(contribSeq).contains(RDF.SEQ) =>
				Validated.sequence:
					getStatements(contribSeq, null, null).toIndexedSeq
						.filter(s => s.getPredicate.getLocalName.matches("^_\\d+$"))
						.sortBy(s => s.getPredicate.getLocalName.drop(1).toInt)
						.map(_.getObject)
						.collect:
							case contrib: IRI => getAgent(contrib)
			case several => Validated
				.sequence:
					several.map(getAgent(_))
				.map(_.sorted)

	protected def getDataProduction(obj: IRI, prod: IRI, docConn: DocConn)(using DobjConn): Validated[DataProduction] =
		for
			creatorUri <- getSingleUri(prod, metaVocab.wasPerformedBy)
			creator <- getAgent(creatorUri)
			contributors <- getContributors(prod, metaVocab.wasParticipatedInBy)
			hostUri <- getOptionalUri(prod, metaVocab.wasHostedBy)
			host <- hostUri.map(getOrganization).sinkOption
			comment <- getOptionalString(prod, RDFS.COMMENT)
			sources <- Validated.sequence(getUriValues(obj, metaVocab.prov.hadPrimarySource)
				.map(getPlainDataObject(_)(using RdfLens.global(using docConn))))
			documentation <- Validated.sequence(getUriValues(prod, RDFS.SEEALSO)
				.map(getPlainDocObject(_)(using docConn)))
			dateTime <- getSingleInstant(prod, metaVocab.hasEndTime)
		yield
			DataProduction(
				creator = creator,
				contributors = contributors,
				host = host,
				comment = comment,
				sources = sources,
				documentation = fromSeq(documentation),
				dateTime = dateTime
			)

	private def getFundings(stat: IRI): MetaConn ?=> Validated[Seq[Funding]] =
		//stations tend to be funded by the same funder many times over
		val funders = mutable.Map.empty[IRI, Validated[Funder]]
		Validated.sequence:
			getUriValues(stat, metaVocab.hasFunding).map: furi =>
				for
					self        <- getLabeledResource(furi)
					funderUri   <- getSingleUri(furi, metaVocab.hasFunder)
					funder      <- funders.getOrElseUpdate(funderUri, getFunder(funderUri))
					awardTitle  <- getOptionalString(furi, metaVocab.awardTitle)
					awardNumber <- getOptionalString(furi, metaVocab.awardNumber)
					awardUrl    <- getOptionalUriLiteral(furi, metaVocab.awardURI)
					start       <- getOptionalLocalDate(furi, metaVocab.hasStartDate)
					stop        <- getOptionalLocalDate(furi, metaVocab.hasEndDate)
				yield
					Funding(
						self = self,
						funder = funder,
						awardTitle = awardTitle,
						awardNumber = awardNumber,
						awardUrl = awardUrl,
						start = start,
						stop = stop
					)

	def getFunder(iri: IRI): MetaConn ?=> Validated[Funder] =
		for
			org <- getOrganization(iri)
			funder <- getOptionalString(iri, metaVocab.funderIdentifier)
			funderType <- getOptionalString(iri, metaVocab.funderIdentifierType)
		yield
			Funder(
				org = org,
				id = for
					idStr <- funder
					idTypeStr <- funderType
					idType <- Try(FunderIdType.valueOf(idTypeStr)).toOption
				yield idStr -> idType
			)

end DobjMetaReader

given fundingOrder: Ordering[Funding] = Ordering
	.by[Funding, LocalDate](_.stop.getOrElse(LocalDate.MAX))
	.orElseBy(_.start.getOrElse(LocalDate.MIN))
	.orElseBy(_.funder.org.name)
