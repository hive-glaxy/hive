ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := "2.13.18"

lazy val chiselVersion = "7.13.0"

lazy val commonSettings = Seq(
  // 各工程的 run/test 以工程目录为工作目录，Elaborate 的 "verilog" 相对路径才能落到 <mod>/verilog
  Compile / run / fork := true,
  libraryDependencies ++= Seq(
    "org.chipsalliance" %% "chisel" % chiselVersion,
    "com.lihaoyi" %% "sourcecode" % "0.4.2", // regif: SymbolName 隐式取名（替代 SpinalHDL 宏）
    "org.scalatest" %% "scalatest" % "3.2.19" % Test
  )
)

lazy val chiselPlugin = addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % chiselVersion cross CrossVersion.full)

lazy val utils = (project in file("utils"))
  .settings(commonSettings, chiselPlugin)
  .settings(
    name := "hive-utils",
    Compile / unmanagedSources / excludeFilter := "MaskedLiteral.scala"
  )

lazy val queen = (project in file("queen"))
  .dependsOn(utils)
  .settings(commonSettings, chiselPlugin)
  .settings(name := "queen")

lazy val workerbee = (project in file("workerbee"))
  .dependsOn(utils, queen)
  .settings(commonSettings, chiselPlugin)
  .settings(name := "workerbee")

lazy val foragerbee = (project in file("foragerbee"))
  .dependsOn(utils, queen)
  .settings(commonSettings, chiselPlugin)
  .settings(name := "foragerbee")

lazy val llc = (project in file("llc"))
  .dependsOn(utils)
  .settings(commonSettings, chiselPlugin)
  .settings(name := "llc")

lazy val gingercat = (project in file("gingercat"))
  .dependsOn(utils)
  .settings(commonSettings, chiselPlugin)
  .settings(name := "gingercat")

lazy val loom = (project in file("loom"))
  .settings(commonSettings, chiselPlugin)
  .settings(
    name := "loom",
    Compile / unmanagedResourceDirectories := Seq(baseDirectory.value / "gui"),
    // loom 的测试用相对路径读取 examples/ 与 testdata/；fork 后工作目录为工程目录
    Test / fork := true,
    Test / javaOptions += "-Xmx6G"
  )

lazy val root = (project in file("."))
  .aggregate(utils, queen, workerbee, foragerbee, llc, gingercat, loom)
  .settings(
    name := "hive",
    publish / skip := true
  )
