pluginManagement {
    repositories {
        // Google 官方 Maven Central 镜像优先，规避共享 CI IP 直连 repo.maven.apache.org 偶发 429
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        google()
        mavenCentral()
    }
}
rootProject.name = "kimipocket"
include(":app")
