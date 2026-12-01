package se.lu.nateko.cp.meta.rdfstore.sparql.magic

import scala.language.unsafeNulls

import org.eclipse.rdf4j.query.algebra.evaluation.EvaluationStrategyFactory
import org.eclipse.rdf4j.query.algebra.evaluation.federation.{FederatedServiceResolver, FederatedServiceResolverClient}
import org.eclipse.rdf4j.sail.{NotifyingSail, NotifyingSailConnection}
import org.eclipse.rdf4j.sail.helpers.NotifyingSailWrapper

import scala.reflect.Selectable.reflectiveSelectable

private[rdfstore] type MainSail = FederatedServiceResolverClient & NotifyingSail:
	def getEvaluationStrategyFactory(): EvaluationStrategyFactory
	def setEvaluationStrategyFactory(factory: EvaluationStrategyFactory): Unit

/** A view of the same storage with its own query evaluator. RDF4J's native and LMDB connections
  * capture the evaluator when opened. Serialize that step so vanilla and magic repositories can
  * share storage without changing each other's query semantics; query execution remains concurrent.
  */
private[rdfstore] final class EvaluationSail(inner: MainSail)
	extends NotifyingSailWrapper(inner) with FederatedServiceResolverClient:

	@volatile private var factory = inner.getEvaluationStrategyFactory()

	def fork(): EvaluationSail = new EvaluationSail(inner)

	def setEvaluationStrategyFactory(value: EvaluationStrategyFactory): Unit = factory = value

	override def getConnection(): NotifyingSailConnection = inner.synchronized:
		val previous = inner.getEvaluationStrategyFactory()
		inner.setEvaluationStrategyFactory(factory)
		try inner.getConnection()
		finally inner.setEvaluationStrategyFactory(previous)

	override def getFederatedServiceResolver(): FederatedServiceResolver = inner.getFederatedServiceResolver()
	override def setFederatedServiceResolver(resolver: FederatedServiceResolver): Unit =
		inner.setFederatedServiceResolver(resolver)
