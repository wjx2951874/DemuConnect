// 本机离线仓库：CI/正常机器上不存在，自动跳过
val localRepo = file("${System.getProperty("user.home")}/.m2/repo2")

pluginManagement {
    repositories {
        val local = file("${System.getProperty("user.home")}/.m2/repo2")
        if (local.isDirectory) maven { url = uri(local) }
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        if (localRepo.isDirectory) maven { url = uri(localRepo) }
        mavenLocal()
        mavenCentral()
        google()
    }
}

rootProject.name = "DemuConnectDesktop"
