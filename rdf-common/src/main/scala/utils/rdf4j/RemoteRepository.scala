package se.lu.nateko.cp.meta.utils.rdf4j

import scala.language.unsafeNulls

import org.eclipse.rdf4j.query.UpdateExecutionException
import org.eclipse.rdf4j.repository.base.{RepositoryConnectionWrapper, RepositoryWrapper}
import org.eclipse.rdf4j.repository.sparql.SPARQLRepository
import org.eclipse.rdf4j.repository.{Repository, RepositoryConnection, RepositoryException}

import scala.jdk.CollectionConverters.MapHasAsJava

/**
 * A repository served over the SPARQL 1.1 protocol, at a query endpoint and possibly an update endpoint.
 * `headers` are added to every request to the endpoints.
 */
object RemoteRepository:

	def apply(queryUrl: String, updateUrl: Option[String], headers: Map[String, String] = Map.empty): Repository =
		val sparqlRepo = updateUrl.fold(SPARQLRepository(queryUrl))(SPARQLRepository(queryUrl, _))
		sparqlRepo.setAdditionalHttpHeaders(headers.asJava)
		val repo = new UnwrappingRepository(sparqlRepo)
		repo.init()
		repo

	/** Fails commits with the error reported by the update endpoint, rather than wrapped in a generic one */
	private class UnwrappingRepository(inner: Repository) extends RepositoryWrapper(inner):
		override def getConnection(): RepositoryConnection =
			new RepositoryConnectionWrapper(this, super.getConnection()):
				override def commit(): Unit =
					try super.commit()
					catch case err: RepositoryException if err.getCause.isInstanceOf[UpdateExecutionException] =>
						throw err.getCause
