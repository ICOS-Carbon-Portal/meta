package se.lu.nateko.cp.meta.test

import scala.language.unsafeNulls

import com.typesafe.config.ConfigFactory
import se.lu.nateko.cp.cpauth.core.ConfigLoader.parseAs
import se.lu.nateko.cp.meta.CpmetaConfig
import se.lu.nateko.cp.meta.ConfigLoader.given

object RdfTestConfig {
	/**
	 * The config bundled with the app, unlike ConfigLoader.default not overridden by an
	 * application.conf in the working directory, so that tests do not depend on where they are run.
	 */
	lazy val metaConfig: CpmetaConfig = ConfigFactory.defaultApplication
		.withFallback(ConfigFactory.defaultReferenceUnresolved)
		.resolve
		.getValue("cpmeta")
		.parseAs[CpmetaConfig]
}
