package se.lu.nateko.cp.meta.test.services.sparql

import akka.NotUsed
import akka.actor.ActorSystem
import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCode, StatusCodes}
import akka.stream.Materializer
import akka.stream.scaladsl.{Keep, Sink, Source}
import akka.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funspec.AsyncFunSpec
import org.scalatest.funsuite.AnyFunSuite
import se.lu.nateko.cp.meta.routes.SparqlRoute

import java.util.concurrent.CancellationException
import scala.concurrent.Future

class SparqlFailureHandlerTest extends AsyncFunSpec with BeforeAndAfterAll{

	given system: ActorSystem = ActorSystem("YourSystem")
	given materializer: Materializer = Materializer(system)

	override protected def afterAll(): Unit =
		system.terminate()

	def getFailureSource(chunks: Int, exception: Exception): Source[ByteString, NotUsed] = Source
		.fromIterator(() => Iterator.from(1))
		.take(chunks)
		.flatMapConcat: i =>
			if i < chunks then Source.single(ByteString(s"chunk $i, ", "UTF-8"))
			else Source.failed(exception)

	def makeGoodSource(chunks: Int): Source[ByteString, NotUsed] = Source
		.fromIterator(() => Iterator.from(1))
		.take(chunks)
		.map:
			i => ByteString(s"chunk $i, ", "UTF-8")

	def handleErrors(in: Source[ByteString, NotUsed]): Future[HttpResponse] =
		SparqlRoute.handleSparqlFailures(HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, in)))

	def assertStatusCode(in: Source[ByteString, NotUsed], status: StatusCode) = handleErrors(in).map: r =>
		assert(r.status === status)

	describe("SparqlFailureHandleTest"):

		it("Sending error in prologue results in InternalServerError"):
			val source = getFailureSource(2, new RuntimeException())
			assertStatusCode(source, StatusCodes.InternalServerError)

		it("Sending stream with an error after many elements results in a 200"):
			val source = getFailureSource(20, Exception())
			assertStatusCode(source, StatusCodes.OK)

		it("CancellationException results in a BadRequest response"):
			val source = getFailureSource(2, new CancellationException())
			assertStatusCode(source, StatusCodes.BadRequest)

		for chunks <- Seq(0, 3, 4, 5) do
			it(s"preserves the full response body for $chunks chunks"):
				for
					response <- handleErrors(makeGoodSource(chunks))
					body <- response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
				yield
					assert(response.status === StatusCodes.OK)
					assert(body.utf8String === (1 to chunks).map(i => s"chunk $i, ").mkString)

		it("Sending stream with an error after many elements is handled by appending the error report at the end of the stream"):
			val msg = "### special message ###"
			val source = getFailureSource(20, Exception(msg))
			for
				r <- handleErrors(source)
				allBytes <- r.entity.dataBytes.toMat(Sink.reduce(_ ++ _))(Keep.right).run()
			yield
				assert(r.status === StatusCodes.OK)
				assert(allBytes.utf8String.contains(msg))

}

class SparqlPeekLifecycleTest extends AnyFunSuite with BeforeAndAfterAll:
	import akka.stream.testkit.scaladsl.StreamTestKit
	import scala.concurrent.Await
	import scala.concurrent.duration.*

	private given system: ActorSystem = ActorSystem("SparqlPeekLifecycleTest")
	private given Materializer = Materializer(system)
	import system.dispatcher

	override protected def afterAll(): Unit =
		system.terminate()

	private def checkResponse(source: Source[ByteString, NotUsed], status: StatusCode): Unit =
		StreamTestKit.assertAllStagesStopped {
			val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, source))
			val result = Await.result(SparqlRoute.handleSparqlFailures(response), 5.seconds)
			Await.result(result.entity.dataBytes.runWith(Sink.ignore), 5.seconds)
			assert(result.status == status)
		}

	test("a short SPARQL response releases the peek stream"):
		checkResponse(Source.single(ByteString("result")), StatusCodes.OK)

	test("a SPARQL failure before the fourth chunk releases the peek stream"):
		checkResponse(Source.failed(new RuntimeException("failed")), StatusCodes.InternalServerError)
