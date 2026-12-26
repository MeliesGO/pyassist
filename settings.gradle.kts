pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = uri("https://chaquo.com/maven") }   // Chaquopy 插件仓库，必加
    }
}
dependencyResolutionManagement {
    // ⚠️ 偏离文档：本机 ~/.gradle/init.gradle 全局注入了仓库，FAIL_ON_PROJECT_REPOS 会与之冲突，
    // 故用 PREFER_SETTINGS（语义等价：一切以 settings 声明的仓库为准，忽略项目级仓库）。
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://chaquo.com/maven") }   // Chaquopy 运行时仓库，必加
    }
}
rootProject.name = "PyAssist"
include(":app")
