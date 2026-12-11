package se.lu.nateko.cp.meta.services.upload.validation

import akka.NotUsed
import org.scalatest.funspec.AnyFunSpec
import se.lu.nateko.cp.meta.{DataObjectDto, SpatioTemporalDto}
import se.lu.nateko.cp.meta.core.data.DataObjectSpec
import se.lu.nateko.cp.meta.services.UploadUserErrorException
import se.lu.nateko.cp.meta.test.services.upload.UploadTestFixture.dataObject

import scala.util.Try
import scala.language.unsafeNulls
import se.lu.nateko.cp.meta.DataProductionDto
import java.net.URI
import se.lu.nateko.cp.meta.StationTimeSeriesDto
import java.time.Instant

class NoSpatioTemporalIfL0Tests extends AnyFunSpec:

	private val validator: UploadValidator =
		val f = classOf[sun.misc.Unsafe].getDeclaredField("theUnsafe")
		f.setAccessible(true)
		f.get(null).asInstanceOf[sun.misc.Unsafe]
			.allocateInstance(classOf[UploadValidator]).asInstanceOf[UploadValidator]

	private val method =
		val m = classOf[UploadValidator].getDeclaredMethod(
			"noSpatioTemporalIfL0", classOf[DataObjectDto], classOf[DataObjectSpec])
		m.setAccessible(true)
		m

	private def check(dto: DataObjectDto, level: Int): Try[NotUsed] =
		val spec = DataObjectSpec(null, null, null, null, null, level, null, None, Nil, None)
		method.invoke(validator, dto, spec).asInstanceOf[Try[NotUsed]]

	it("accepts a level 0 station time series"):
		assert(check(dataObject, 0).isSuccess)

	it("accepts a level 0 station time series containing production metadata"):
		val organization = URI("https://meta.icos-cp.eu/organizations/test")
		val productionMetadata = Some(DataProductionDto(URI("http://meta.icos-cp.eu/resources/people/test"), Nil, None, None, None, None, Instant.now()))
		val dataObjectProduction = dataObject.copy(specificInfo = Right(StationTimeSeriesDto(organization, None, None, None, None, None, None, productionMetadata, None, None)))
		assert(check(dataObjectProduction, 0).isSuccess)

	private val spatioTemporal: DataObjectDto =
		dataObject.copy(specificInfo = Left(null.asInstanceOf[SpatioTemporalDto]))

	it("rejects a level 0 spatio-temporal object"):
		val err = check(spatioTemporal, 0).failed.get
		assert(err.isInstanceOf[UploadUserErrorException])
		assert(err.getMessage.contains("Level 0 data object cannot be spatio-temporal"))

	it("accepts a spatio-temporal object at level 1 and above"):
		assert(check(spatioTemporal, 1).isSuccess)
