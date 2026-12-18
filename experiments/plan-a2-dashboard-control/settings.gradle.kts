pluginManagement {
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral(); gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }; mavenCentral() }
}
rootProject.name = "GrandVisorA2IsolatedDashboards"
include(":compose")
if(System.getenv("A2_SLINT_ABI_DIR")!=null)include(":slint")
