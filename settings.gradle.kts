pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral(); maven { url = uri(System.getenv("OKTODRIVE_MAVEN_LOCAL") ?: "${System.getProperty("user.home")}/.m2/repository"); content { includeGroup("com.github.manevolent") } } } }
rootProject.name = "OktoDrive"
include(":app")
