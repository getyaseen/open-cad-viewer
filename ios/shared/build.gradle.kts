// Builds the shared drawing engine (/core) as an iPhone framework, OcvCore.framework.
plugins {
    kotlin("multiplatform") version "2.0.21"
}

kotlin {
    iosArm64 {
        binaries.framework {
            baseName = "OcvCore"
            isStatic = true
        }
    }
    sourceSets {
        getByName("commonMain").kotlin.srcDir("../../core")
        getByName("iosArm64Main").kotlin.srcDir("../iosMain")
    }
}
