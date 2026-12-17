package se.lu.nateko.cp.meta.services.sparql

import scala.language.unsafeNulls

import akka.NotUsed
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.eclipse.rdf4j.query.resultio.{BooleanQueryResultWriterFactory, TupleQueryResultWriterFactory}
import org.eclipse.rdf4j.query.{BooleanQuery, Dataset, GraphQuery, Query, TupleQuery}
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.rio.RDFWriterFactory

import java.io.OutputStream

import QueryStreaming.{IteratingResultWriting, ResultWriting}

private[sparql] trait QueryEvaluator[Q <: Query] {
	def evaluate(query: Q, os: OutputStream): ResultWriting

	/** See QueryStreaming.source */
	def source(
		getConnection: () => RepositoryConnection,
		queryStr: String,
		dataset: Option[Dataset],
		dispatcher: String,
		onFinish: () => Unit
	): Source[ByteString, NotUsed] = QueryStreaming.source(this, getConnection, queryStr, dataset, dispatcher, onFinish)
}

private[sparql] object QueryEvaluator {

	class TupleQueryEvaluator(wf: TupleQueryResultWriterFactory) extends QueryEvaluator[TupleQuery] {

		override def evaluate(query: TupleQuery, os: OutputStream): ResultWriting = {
			val resultWriter = wf.getWriter(os)
			val tupleRes = query.evaluate()
			IteratingResultWriting(tupleRes, resultWriter.startQueryResult(tupleRes.getBindingNames()), resultWriter.handleSolution, resultWriter.endQueryResult)
		}
	}


	class GraphQueryEvaluator(wf: RDFWriterFactory) extends QueryEvaluator[GraphQuery] {

		override def evaluate(query: GraphQuery, os: OutputStream): ResultWriting = {
			val resultWriter = wf.getWriter(os)
			val graphRes = query.evaluate()
			IteratingResultWriting(
				graphRes,
				{
					resultWriter.startRDF()
					graphRes.getNamespaces().forEach(resultWriter.handleNamespace)
				},
				resultWriter.handleStatement,
				resultWriter.endRDF
			)
		}
	}


	class BooleanQueryEvaluator(wf: BooleanQueryResultWriterFactory) extends QueryEvaluator[BooleanQuery] {

		override def evaluate(query: BooleanQuery, os: OutputStream): ResultWriting = {
			val answer = query.evaluate()
			new ResultWriting {
				def writeNext(): Boolean = {
					wf.getWriter(os).handleBoolean(answer)
					false
				}
				def close(): Unit = ()
			}
		}
	}
}
