import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.10.2"
}

group = "io.github.kadirmalak"
version = "0.1.5"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation("org.commonmark:commonmark:0.22.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.22.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.assertj:assertj-core:3.26.3")

    intellijPlatform {
        intellijIdeaCommunity("2023.2.8")
        testFramework(TestFrameworkType.Platform)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

intellijPlatform {
    pluginConfiguration {
        id = "io.github.kadirmalak.cagey"
        name = "Cagey"
        version = project.version.toString()
        // Written into plugin.xml at build time; the Marketplace page shows it.
        description = """
            JetBrains IDE plugin for coding agents (Codex, Antigravity, Claude Code) that run sandboxed in Docker containers.
            Select code in any editor, ask about it, and get answers in a side pane with clickable
            <code>file:line</code> links.
        """.trimIndent()
        // "What's New" on the Marketplace page. Update it with each version bump.
        changeNotes = """
            <ul>
                <li>Status and error messages now say Antigravity instead of agy.</li>
            </ul>
        """.trimIndent()
        vendor {
            name = "Kadir Malak"
            url = "https://github.com/kadirmalak"
        }
        ideaVersion {
            sinceBuild = "232"
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2023.2.8")
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2025.2.6")
            // Community stopped at 2025.2; 2025.3+ ships as one unified IntelliJ IDEA.
            create(IntelliJPlatformType.IntellijIdea, "2026.3.1")
        }
    }

    // Release CI supplies these as secrets; signing is skipped when they're absent.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    buildSearchableOptions = false
}

// runIde uses the 2023.2 compile target; this runs the plugin in a current IDE.
intellijPlatformTesting {
    runIde {
        register("runIdeLatest") {
            type = IntelliJPlatformType.IntellijIdea
            version = "2026.3.1"
        }
    }
}

tasks.processResources {
    // The plugin copies its own bridge into each container, so it ships the script.
    from("../bridge/cagey_bridge.py") {
        into("bridge")
    }
}

tasks.test {
    useJUnit()
}
