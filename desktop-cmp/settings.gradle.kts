// 本机离线仓库：CI/正常机器上不存在，自动跳过
val localRepo = file("${System.getProperty("user.home")}/.m2/repo2")

pluginManagement {
    repositories {
        val local = file("${System.getProperty("user.home")}/.m2/repo2")
        if (local.isDirectory) maven { url = uri(local) }
        // Maven Central 放前面：Kotlin 插件和它的 BOM 都以它为权威源，
        // 插件门户前几天出现过 POM 拉得到、BOM 拉不到的情况，会把整条打包卡在配置阶段
        mavenCentral()
        gradlePluginPortal()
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
