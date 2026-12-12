pluginManagement {
    repositories {
        // 阿里云镜像（国内稳定），优先于官方仓库
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        // 离线兜底：本地 maven 布局仓库（junit/hamcrest 的 jar+pom 取自 gradle 缓存）
        maven { url = uri("app/libs-repo") }
        google()
        mavenCentral()
    }
}

rootProject.name = "QAgent"
include(":app")
