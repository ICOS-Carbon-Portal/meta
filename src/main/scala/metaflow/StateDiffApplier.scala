package se.lu.nateko.cp.meta.metaflow

import scala.language.unsafeNulls

import eu.icoscp.envri.Envri
import org.slf4j.LoggerFactory
import se.lu.nateko.cp.meta.core.data.EnvriConfigs
import se.lu.nateko.cp.meta.rdfstore.SparqlClientStats
import se.lu.nateko.cp.meta.{CitiesMetaFlowConfig, IcosMetaFlowConfig, MetaDb, MetaFlowConfig}

import java.util.Locale
import scala.util.{Failure, Success, Try}


class StateDiffApplier(
	db: MetaDb, flowConf: MetaFlowConfig
)(using EnvriConfigs, Envri):

	private val log = LoggerFactory.getLogger(getClass())
	private val rdfMaker = new RdfMaker(db.vocab, db.metaVocab)

	private val envriServId = flowConf match
		case c: CitiesMetaFlowConfig => c.citiesMetaInstanceServerId
		case i: IcosMetaFlowConfig => i.icosMetaInstanceServerId
	private val envriServer = db.instanceServers(envriServId)


	private val diffCalcV =
		for
			cpLens <- db.lenses.cpLens(flowConf)
			envriLens <- db.lenses.metaInstanceLens
			docLens <- db.lenses.documentLens
		yield
			val lenses = MetaflowLenses(cpLens, envriLens, docLens)
			val reader = RdfReader(db.metaReader, db.metaflowGlob, lenses)
			new RdfDiffCalc(rdfMaker, reader)

	/** Calculates and applies the diff between `state` and the metadata in the RDF store. Logs a line when it starts
	  * and one when it ends, with the time it took and the number of requests to the RDF store it made, as in
	  * "Calculated and applied ETC station-metadata diff (127 RDF changes) in 638.2 s with 1130045 rdfStore requests
	  * (0 failed) for ICOS". The requests are only those of this run, also while other runs are going on.
	  */
	def apply[T <: TC](state: TcState[T])(using tcconf: TcConf[T]): Unit =
		inline def tip = tcconf.tcPrefix
		log.info(s"Calculating $tip station-metadata diff for ${summon[Envri]}")
		val start = System.nanoTime()
		val (outcome, tally) = SparqlClientStats.tallyOnThisThread(calcAndApply(state))
		val seconds = "%.1f".formatLocal(Locale.ROOT, (System.nanoTime() - start) / 1e9)
		val runStats =
			s"in $seconds s with ${tally.requests} rdfStore requests (${tally.failedRequests} failed) for ${summon[Envri]}"
		outcome match
			case Success(Some((nChanges, Success(_)))) =>
				log.info(s"Calculated and applied $tip station-metadata diff ($nChanges RDF changes) $runStats")
			case Success(Some((nChanges, Failure(err)))) =>
				log.error(s"Problem applying $tip station-metadata diff ($nChanges RDF changes) $runStats", err)
			case Success(None) =>
				log.warn(s"Could not calculate $tip station-metadata diff $runStats")
			case Failure(err) =>
				log.error(s"Failed calculating $tip station-metadata diff $runStats", err)

	/** The number of changes and the outcome of applying them, if the diff could be calculated */
	private def calcAndApply[T <: TC](state: TcState[T])(using tcconf: TcConf[T]): Option[(Int, Try[Unit])] =
		val diffV = diffCalcV.flatMap(_.calcDiff(state))
		if diffV.errors.nonEmpty then
			val nUpdates = diffV.result.fold(0)(_.size)
			val errors = diffV.errors.distinct.mkString("\n")
			log.warn(s"Error(s) calculating RDF diff (got $nUpdates updates) for ${tcconf.tcPrefix} metadata:\n$errors")
		diffV.result.map(updates => updates.size -> envriServer.applyAll(updates)())

end StateDiffApplier

