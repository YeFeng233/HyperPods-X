pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                val token = providers.gradleProperty("gpr.key").orElse(providers.environmentVariable("GITHUB_TOKEN"))
                if (token.isPresent) {
                    maven("https://maven.pkg.github.com/compose-miuix-ui/miuix") {
                        name = "miuixSnapshots"
                        credentials {
                            username = providers.gradleProperty("gpr.user").orElse(providers.environmentVariable("GITHUB_ACTOR")).get()
                            password = token.get()
                        }
                    }
                } else {
                    mavenLocal()
                }
            }
            filter { includeVersionByRegex("top[.]yukonga[.]miuix[.]kmp", "miuix-.*", ".*-SNAPSHOT") }
        }
    }
}
rootProject.name = "HyperPods-X"
val localProperties = java.util.Properties().apply {
    providers.fileContents(layout.settingsDirectory.file("local.properties")).asText.orNull?.reader()?.use(::load)
}
val glasmioSource = file(providers.gradleProperty("glasmio.sourceDir")
    .getOrElse(localProperties.getProperty("glasmio.sourceDir", "../Glasmio")))
require(glasmioSource.resolve("settings.gradle.kts").isFile) {
    "Glasmio source is missing at $glasmioSource. Run scripts/prepare-ui.py or set -Pglasmio.sourceDir to a checkout."
}
includeBuild(glasmioSource) { name = "Glasmio" }
include(":app", ":core:protocol", ":core:wire", ":hook")
