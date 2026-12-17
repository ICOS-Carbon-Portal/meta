package se.lu.nateko.cp.meta.routes

import scala.language.unsafeNulls

import akka.http.scaladsl.model.*
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.{ExceptionHandler, MalformedRequestContentRejection, RejectionHandler, Route}
import akka.stream.Materializer
import akka.stream.scaladsl.Keep
import se.lu.nateko.cp.meta.core.MetaCoreConfig
import se.lu.nateko.cp.meta.core.crypto.Sha256Sum
import se.lu.nateko.cp.meta.core.data.JsonSupport.given
import se.lu.nateko.cp.meta.core.data.{EnvriConfigs, UploadCompletionInfo}
import se.lu.nateko.cp.meta.core.etcupload.EtcUploadMetadata
import se.lu.nateko.cp.meta.core.etcupload.JsonSupport.given
import se.lu.nateko.cp.meta.metaflow.MetaUploadService
import se.lu.nateko.cp.meta.services.*
import se.lu.nateko.cp.meta.services.upload.*
import se.lu.nateko.cp.meta.{CpmetaJsonProtocol, ObjectUploadDto, StaticCollectionDto}
import org.slf4j.LoggerFactory

import java.net.URI
import scala.collection.immutable.Seq
import scala.concurrent.Future
import scala.language.implicitConversions
import scala.util.{Failure, Success, Try}
import spray.json.{JsObject, JsonReader}

object UploadApiRoute extends CpmetaJsonProtocol{

	private val log = LoggerFactory.getLogger(getClass)

	private val errHandler = ExceptionHandler{
		case authErr: UnauthorizedUploadException =>
			complete((StatusCodes.Unauthorized, authErr.getMessage))
		case userErr: UploadUserErrorException =>
			complete((StatusCodes.BadRequest, userErr.getMessage))
		case err => throw err
	}

	private val replyWithErrorOnBadContent = handleRejections(
		RejectionHandler.newBuilder().handleAll[MalformedRequestContentRejection]{ rejs =>
			complete(StatusCodes.BadRequest -> rejs.map(_.message).mkString("\n"))
		}.result()
	)

	val Sha256Segment = Segment.flatMap(Sha256Sum.fromString(_).toOption)
	import AuthenticationRouting.ensureLocalRequest

	def apply(
		service: UploadService,
		authRouting: AuthenticationRouting,
		metaFlows: Seq[MetaUploadService],
		coreConf: MetaCoreConfig
	)(using Materializer): Route = handleExceptions(errHandler):

		given EnvriConfigs = coreConf.envriConfigs
		val extractEnvri = AuthenticationRouting.extractEnvriDirective

		pathPrefix("upload"){
			pathPrefix(Segment){uplServiceId =>
				metaFlows.find(_.dirName == uplServiceId).fold(reject): uplService =>
					(post & path(Segment)): tblKind =>
						authRouting.mustBeLoggedIn: uploader =>
							onSuccess(Future.fromTry(uplService.getTableSink(tblKind, uploader))): sink =>
								extractDataBytes: data =>
									onSuccess(data.toMat(sink)(Keep.right).run()):_ =>
										complete(StatusCodes.OK)
					~
					getFromBrowseableDirectory(uplService.directory.toString)
			} ~
			post{
				path("etc"){
					(ensureLocalRequest & replyWithErrorOnBadContent){
						entity(as[EtcUploadMetadata]){ uploadMeta =>
							reportAccessUri(service.registerEtcUpload(uploadMeta))
						}
					}
				} ~
				extractEnvri{implicit envri =>
					path(Sha256Segment){hash =>
						(ensureLocalRequest & replyWithErrorOnBadContent){
							entity(as[UploadCompletionInfo]){ completionInfo =>
								onSuccess(service.completeUpload(hash, completionInfo)){r => complete(r.message)}
							}
						}
					} ~
					pathEnd{
						authRouting.mustBeLoggedIn{uploader =>
							optionalHeaderValueByName("X-Request-ID"){ reqId =>
								reqId.foldLeft(log.atInfo())(_.addKeyValue("requestId", _))
									.log(s"Metadata upload started")
								uploadDto(
									uploadMeta => reportAccessUri(service.registerUpload(uploadMeta, uploader)),
									collMeta => reportAccessUri(service.registerStaticCollection(collMeta, uploader))
								)
							}
						}
					}
				}
			} ~
			get{
				import spray.json.*
				extractEnvri { implicit envri =>
					import MetaCoreConfig.given
					path("envri"){
						complete(envri)
					} ~
					path("envriconfig"){
						complete(coreConf.envriConfigs(envri))
					} ~
					path("permissions"){
						parameters("submitter", "userId")((submitter, userId) => {
							val isAllowed: Boolean = service.checkPermissions(new java.net.URI(submitter), userId)
							complete(JsBoolean(isAllowed))
						})
					} ~
					path("submitterids"){
						authRouting.mustBeLoggedIn { uploader =>
							complete(service.availableSubmitterIds(uploader))
						}
					}
				}
			}
		}
	end apply

	def reportAccessUri(uriTry: Try[AccessUri]): Route = complete(uriTry.get.uri.toString)

	private[meta] def uploadDto(
		onObject: ObjectUploadDto => Route,
		onCollection: StaticCollectionDto => Route
	): Route = replyWithErrorOnBadContent:
		entity(as[JsObject]): json =>
			if json.fields.contains("hashSum") then
				withParsed(json, "object")(onObject)
			else if json.fields.contains("members") then
				withParsed(json, "collection")(onCollection)
			else complete(StatusCodes.BadRequest -> (
				"Expected either data/document object metadata (with 'hashSum' property) or static collection metadata (with 'members' property)"
			))

	private def withParsed[T: JsonReader](json: JsObject, kind: String)(inner: T => Route): Route =
		Try(json.convertTo[T]) match
			case Success(dto) => inner(dto)
			case Failure(err) => complete(StatusCodes.BadRequest -> s"Invalid $kind metadata: ${err.getMessage}")
}
