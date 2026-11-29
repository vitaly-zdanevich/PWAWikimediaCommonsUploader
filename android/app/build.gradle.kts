import java.io.File
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
	id("com.android.application")
	id("dev.detekt")
}

val pkgJson = file("../../package.json").readText()
val appVersionName = Regex(""""version"\s*:\s*"([^"]+)"""").find(pkgJson)?.groupValues?.get(1) ?: "1.0.0"
val appVersionCode = appVersionName
	.split('.')
	.map { it.toIntOrNull() ?: 0 }
	.let { p -> (p.getOrElse(0) { 0 } * 10000) + (p.getOrElse(1) { 0 } * 100) + p.getOrElse(2) { 0 } }
	.coerceAtLeast(1)

android {
	namespace = "io.github.vitalyzdanevich.commonsuploader"
	compileSdk = 35

	defaultConfig {
		applicationId = "io.github.vitalyzdanevich.commonsuploader"
		minSdk = 26
		targetSdk = 35
		versionCode = appVersionCode
		versionName = appVersionName
	}

	val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
	val hasReleaseKey = !keystorePath.isNullOrBlank() && File(keystorePath).exists()

	signingConfigs {
		if (hasReleaseKey) {
			create("release") {
				storeFile = File(keystorePath)
				storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: ""
				keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: ""
				keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: ""
			}
		}
	}

	buildTypes {
		release {
			isMinifyEnabled = true
			isShrinkResources = true
			proguardFiles(
				getDefaultProguardFile("proguard-android-optimize.txt"),
				"proguard-rules.pro",
			)
			signingConfig = if (hasReleaseKey) {
				signingConfigs.getByName("release")
			} else {
				signingConfigs.getByName("debug")
			}
		}
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}

	lint {
		abortOnError = true
		warningsAsErrors = true
		disable += setOf(
			"GradleDependency",
			"AndroidGradlePluginVersion",
			"NewerVersionAvailable",
			"OldTargetApi",
			"IconLocation",
			"IconDensities",
			"IconMissingDensityFolder",
			"MonochromeLauncherIcon",
		)
	}
}

tasks.withType<KotlinCompile>().configureEach {
	compilerOptions {
		jvmTarget.set(JvmTarget.JVM_17)
		allWarningsAsErrors.set(true)
	}
}

detekt {
	buildUponDefaultConfig.set(true)
	config.setFrom(files("../detekt.yml"))
	ignoreFailures.set(false)
}

dependencies {
	implementation("androidx.core:core:1.15.0")
	testImplementation("junit:junit:4.13.2")
}
