pluginManagement {
    repositories {
        // 国内网络直连 dl.google.com 常超时，插件仓库先走阿里云镜像
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/google")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // 本 fork 去掉了 gsai.sdk（SharedViewKit，ITGSA 内网 Maven + 专有许可），
        // 所以这里也不再登记那个 HTTP 仓库，CI 上不会去连一个连不上的地址。
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}

rootProject.name = "PUIInstaller"
include(":composeApp")
