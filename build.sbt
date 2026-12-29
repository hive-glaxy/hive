ThisBuild / organization := "io.github.hive-glaxy"
ThisBuild / version      := "0.2.0"
ThisBuild / scalaVersion := "2.13.18"

// 仅在提供了 GITHUB_TOKEN 时从 GitHub Packages 解析；否则使用本地 ~/.ivy2/local 里 publishLocal 的产物
val hasGithubToken = sys.env.contains("GITHUB_TOKEN")
val publishSettings = if (hasGithubToken) Seq(
  ThisBuild / githubOwner      := "hive-glaxy",
  ThisBuild / githubRepository := "hive"
) else Seq(credentials := Nil, githubSuppressPublicationWarning := true)

// 统一版本线：各模块仓库按同一版本号发布
val hiveVersion = "0.2.0"

lazy val root = (project in file("."))
  .settings(publishSettings)
  .settings(
    name := "hive",
    Compile / run / fork := true,
    libraryDependencies ++= Seq(
      "org.chipsalliance" %% "chisel" % "7.13.0",
      "io.github.hive-glaxy" %% "hive-utils" % hiveVersion,
      "io.github.hive-glaxy" %% "queen"      % hiveVersion,
      "io.github.hive-glaxy" %% "workerbee"  % hiveVersion,
      "io.github.hive-glaxy" %% "foragerbee" % hiveVersion,
      "org.scalatest" %% "scalatest" % "3.2.19" % Test
    ),
    addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % "7.13.0" cross CrossVersion.full),
    resolvers ++= (if (hasGithubToken) Seq(Resolver.githubPackages("hive-glaxy")) else Nil),
    publish / skip := true
  )
