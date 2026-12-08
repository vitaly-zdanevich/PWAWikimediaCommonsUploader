import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
	id("com.android.application")
	id("dev.detekt")
}

abstract class SyncWebAssetsTask : DefaultTask() {
	@get:InputDirectory
	@get:PathSensitive(PathSensitivity.RELATIVE)
	abstract val distDir: DirectoryProperty

	@get:OutputDirectory
	abstract val outputDir: DirectoryProperty

	@get:Inject
	abstract val fs: FileSystemOperations

	@TaskAction
	fun sync() {
		val src = distDir.get().asFile
		if (!File(src, "index.html").exists()) {
			throw GradleException(
				"Web build output missing at $src. Run 'npm run build' in the repo root first.",
			)
		}
		fs.sync {
			from(src) {
				exclude("sw.js", "icons/splash-*.png")
			}
			into(outputDir.get().dir("www"))
		}
	}
}

android {
	namespace = "io.github.vitalyzdanevich.commonsuploader"
	compileSdk = 35

	defaultConfig {
		applicationId = "io.github.vitalyzdanevich.commonsuploader"
		minSdk = 26
		targetSdk = 35
		versionCode = 10212
		versionName = "1.2.12"
	}

	dependenciesInfo {
		includeInApk = false
		includeInBundle = false
	}

	val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
	val hasReleaseKey = !keystorePath.isNullOrBlank() && File(keystorePath).exists()
	val debugSignRelease = System.getenv("ANDROID_DEBUG_SIGN_RELEASE") == "true"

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
			signingConfig = when {
				hasReleaseKey -> signingConfigs.getByName("release")
				debugSignRelease -> signingConfigs.getByName("debug")
				else -> null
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

val rootDistDir = rootProject.layout.projectDirectory.dir("../dist")
androidComponents {
	onVariants { variant ->
		val taskName = "sync${variant.name.replaceFirstChar { it.uppercase() }}WebAssets"
		val syncTask = tasks.register<SyncWebAssetsTask>(taskName) {
			distDir.set(rootDistDir)
		}
		variant.sources.assets?.addGeneratedSourceDirectory(syncTask, SyncWebAssetsTask::outputDir)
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
