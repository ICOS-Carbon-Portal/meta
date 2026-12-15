package se.lu.nateko.cp.meta.utils

import akka.actor.{ActorSystem, ExtendedActorSystem}
import akka.event.{BusLogging, DiagnosticLoggingAdapter, LoggingAdapter}
import org.slf4j.MDC

/** Makes log events carry the id of the HTTP request they relate to, under the MDC key [[MdcKey]].
  * There are two separate MDCs to take care of:
  *  - SLF4J's, which is thread-local, so it must be set on the thread doing the work (see [[withMdc]]);
  *  - Akka's, which travels with each log event to the logger actor, which copies it into SLF4J's MDC
  *    on its own thread (see [[akkaLog]]).
  */
object RequestIdLogging:
	val MdcKey = "requestId"

	/** Runs `thunk` with the request id (if any) in the SLF4J MDC of the current thread, restoring the previous value afterwards */
	def withMdc[T](requestId: Option[String])(thunk: => T): T = requestId match
		case None => thunk
		case Some(id) =>
			val prev = MDC.get(MdcKey)
			MDC.put(MdcKey, id)
			try thunk
			finally
				if prev == null then MDC.remove(MdcKey) else MDC.put(MdcKey, prev)

	/** An Akka logging adapter whose events carry the request id in their MDC. The MDC is set once, at creation,
	  * so the adapter can be shared between threads (DiagnosticLoggingAdapter is not thread-safe if the MDC changes). */
	def akkaLog(system: ActorSystem, logSource: String, logClass: Class[?], requestId: String): LoggingAdapter =
		val logFilter = system.asInstanceOf[ExtendedActorSystem].logFilter
		val log = new BusLogging(system.eventStream, logSource, logClass, logFilter) with DiagnosticLoggingAdapter
		log.mdc(Map(MdcKey -> requestId))
		log
