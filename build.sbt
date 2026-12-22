ThisBuild / scalaVersion := "3.3.4"
ThisBuild / organization := "posttrade"
ThisBuild / version      := "0.1.0-SNAPSHOT"

val CatsEffectVersion = "3.5.7"
val Fs2Version        = "3.11.0"
val Http4sVersion     = "0.23.30"
val CirceVersion      = "0.14.10"
val DoobieVersion     = "1.0.0-RC5"

lazy val root = (project in file("."))
  .settings(
    name := "trade-confirmation-lifecycle",
    libraryDependencies ++= Seq(
      "org.typelevel"  %% "cats-effect"         % CatsEffectVersion,
      "co.fs2"         %% "fs2-core"            % Fs2Version,
      "org.http4s"     %% "http4s-ember-server" % Http4sVersion,
      "org.http4s"     %% "http4s-dsl"          % Http4sVersion,
      "org.http4s"     %% "http4s-circe"        % Http4sVersion,
      "io.circe"       %% "circe-core"          % CirceVersion,
      "io.circe"       %% "circe-generic"       % CirceVersion,
      "io.circe"       %% "circe-parser"        % CirceVersion,
      "org.tpolecat"   %% "doobie-core"         % DoobieVersion,
      "org.tpolecat"   %% "doobie-postgres"     % DoobieVersion,
      "org.postgresql"  % "postgresql"          % "42.7.4",
      "org.typelevel"  %% "log4cats-slf4j"      % "2.7.0",
      "ch.qos.logback"  % "logback-classic"     % "1.5.12" % Runtime,
      "org.scalameta"  %% "munit"               % "1.0.3"  % Test,
      "org.typelevel"  %% "munit-cats-effect"   % "2.0.0"  % Test
    ),
    scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-Wunused:imports"),
    Compile / run / fork := true
  )
