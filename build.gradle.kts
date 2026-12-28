import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.jvm.JvmTargetValidationMode
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("fabric-loom") version "1.17-SNAPSHOT"
    id("ploceus") version "1.17-SNAPSHOT"
    kotlin("jvm") version "2.4.20"
    `maven-publish`
}

val archivesBaseName = property("archives_base_name")!!.toString()
val modVersion = property("mod_version")!!.toString()
val minecraftVersion = property("minecraft_version")!!.toString()
val fabricLoaderVersion = property("fabric_loader_version")!!.toString()
val featherBuild = property("feather_build")!!.toString()
val oslVersion = property("osl_version")!!.toString()
val mavenGroup = property("maven_group")!!.toString()
val pylonVersion = property("pylon_version")!!.toString()

ploceus {
    setIntermediaryGeneration(2)
}

version = "${modVersion}+mc${minecraftVersion}"
group = mavenGroup

repositories {
    maven("https://maven.ornithemc.net/releases")
    maven("https://maven.cloverclient.com/snapshots")
    maven("https://maven.cloverclient.com/releases")
    mavenCentral()
}

loom {
    accessWidenerPath.set(file("src/main/resources/slate.accesswidener"))
}

val kitCompileOnly = configurations.create("kitCompileOnly") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")

    mappings(ploceus.featherMappings(featherBuild))

    modImplementation("net.fabricmc:fabric-loader:${fabricLoaderVersion}")

    ploceus.dependOsl(oslVersion)

    modCompileOnly("pl.tomgirl:pylon:${pylonVersion}")

    kitCompileOnly(kotlin("stdlib"))
    kitCompileOnly("gg.sona:kit:0.1.0-SNAPSHOT")
}

tasks.named<KotlinCompile>("compileKotlin") {
    jvmTargetValidationMode.set(JvmTargetValidationMode.IGNORE)
    libraries.from(kitCompileOnly)
}

tasks.processResources {
    inputs.property("version", version)
    filesMatching("fabric.mod.json") {
        expand("version" to version)
    }
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 8
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
    withSourcesJar()
}

tasks.jar {
    from("LICENSE") {
        rename { "${it}_$archivesBaseName" }
    }
}
