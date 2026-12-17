package se.lu.nateko.cp.meta.test.routes

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, RequestEntity, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.testkit.ScalatestRouteTest
import akka.stream.scaladsl.Source
import akka.util.ByteString
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.core.crypto.Sha256Sum
import se.lu.nateko.cp.meta.routes.UploadApiRoute

import java.util.concurrent.atomic.AtomicBoolean

class UploadDtoRouteTest extends AnyFunSpec with ScalatestRouteTest:

	val route = UploadApiRoute.uploadDto(
		obj => complete(s"object ${obj.hashSum.id}"),
		coll => complete(s"collection with ${coll.members.size} members")
	)

	def streamedEntity(json: String): RequestEntity =
		val bytes = ByteString(json)
		val used = AtomicBoolean(false)
		val source = Source.lazySource: () =>
			if used.getAndSet(true) then
				Source.failed(IllegalStateException("Request body cannot be materialized more than once"))
			else Source(bytes.grouped(1024).toList)
		HttpEntity.Default(ContentTypes.`application/json`, bytes.length.toLong, source)

	def collectionJson(nMembers: Int) =
		val members = (1 to nMembers).map(i => f"\"https://meta.icos-cp.eu/objects/$i%024d\"").mkString(",")
		s"""{"submitterId": "CP", "title": "Test collection", "members": [$members]}"""

	it("accepts a valid streamed object"):
		val hash = Seq.fill(64)('a').mkString
		val json = s"""{"submitterId": "CP", "hashSum": "$hash", "fileName": "test.pdf", "authors": []}"""
		Post("/", streamedEntity(json)) ~> route ~> check:
			assert(status === StatusCodes.OK)
			assert(responseAs[String] === s"object ${Sha256Sum.fromHex(hash).get.id}")

	it("accepts a large streamed collection"):
		Post("/", streamedEntity(collectionJson(470))) ~> route ~> check:
			assert(status === StatusCodes.OK)
			assert(responseAs[String] === "collection with 470 members")

	it("reports the collection validation error for a malformed streamed collection"):
		val json = """{"submitterId": "CP", "members": []}"""
		Post("/", streamedEntity(json)) ~> route ~> check:
			assert(status === StatusCodes.BadRequest)
			val msg = responseAs[String]
			assert(msg.startsWith("Invalid collection metadata"))
			assert(msg.contains("title"))

	it("reports the object validation error for a malformed streamed object"):
		val json = """{"submitterId": "CP", "hashSum": "not a hash"}"""
		Post("/", streamedEntity(json)) ~> route ~> check:
			assert(status === StatusCodes.BadRequest)
			assert(responseAs[String].startsWith("Invalid object metadata"))

	it("explains what was expected when the JSON is neither an object nor a collection"):
		Post("/", streamedEntity("""{"title": "what am I?"}""")) ~> route ~> check:
			assert(status === StatusCodes.BadRequest)
			assert(responseAs[String].contains("'hashSum'"))
			assert(responseAs[String].contains("'members'"))

	it("reports a JSON syntax error"):
		Post("/", streamedEntity("""{"members": [""")) ~> route ~> check:
			assert(status === StatusCodes.BadRequest)
			assert(responseAs[String].contains("Unexpected end-of-input"))

end UploadDtoRouteTest
