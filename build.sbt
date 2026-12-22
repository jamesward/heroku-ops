// To build against a zio-http-mcp checkout instead of the release, list it in .local-deps (sbt-local-deps; see AGENTS.md)
libraryDependencies += "com.jamesward" %% "zio-http-mcp" % "0.16.2"

enablePlugins(JavaAppPackaging)

name := "heroku-ops"

Compile / mainClass := Some("herokuops.HerokuOps")

scalaVersion := "3.10.1"

scalacOptions ++= Seq(
  "-language:strictEquality",
  "-deprecation",
  "-Werror",
)

val zioVersion = "2.1.28"

libraryDependencies ++= Seq(
  "dev.zio"   %% "zio"                 % zioVersion,
  "dev.zio"   %% "zio-http"            % "3.12.0",
  "com.jamesward" %% "zio-http-guard"  % "0.4.0",
  "dev.zio"   %% "zio-logging"         % "2.5.5",
  // The slf4j2 bridge is the sole slf4j provider, so Netty and the other Java libraries log through ZIO's logger.
  "dev.zio"   %% "zio-logging-slf4j2-bridge" % "2.5.5",
  "dev.zio"   %% "zio-test"            % zioVersion % Test,
  "dev.zio"   %% "zio-test-sbt"        % zioVersion % Test,
)

Compile / packageDoc / publishArtifact := false

Compile / doc / sources := Seq.empty

javaOptions += "-Djava.net.preferIPv4Stack=true"

// SkillsJars: extract agent Skills with `./sbta extractSkillsJars`
skillsJarsOutputDir := Some(file(".kiro/skills"))

libraryDependencies += "com.jamesward" % "skills" % "0.0.33" % Skills
