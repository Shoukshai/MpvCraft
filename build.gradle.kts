import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("net.fabricmc.fabric-loom")
    kotlin("jvm")
}

apply(from = "gradle/bundle-libmpv.gradle.kts")

group = property("maven_group") as String
version = property("mod_version") as String

repositories {
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    implementation("net.fabricmc:fabric-language-kotlin:${property("fabric_kotlin_version")}")
    implementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_api_version")}")
}

loom {
    runConfigs.named("client") {
        vmArg("--enable-native-access=ALL-UNNAMED")
    }
}

tasks {
    processResources {
        val metadata = listOf(
            "mod_id",
            "mod_version",
            "mod_name",
            "mod_description",
            "loader_version",
            "fabric_api_version",
            "minecraft_version_range",
            "fabric_kotlin_version",
        ).associateWith { providers.gradleProperty(it).get() }
        inputs.properties(metadata)
        filesMatching("fabric.mod.json") {
            expand(metadata)
        }
    }

    compileKotlin {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_25
        }
    }

    compileJava {
        sourceCompatibility = "25"
        targetCompatibility = "25"
        options.encoding = "UTF-8"
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}
