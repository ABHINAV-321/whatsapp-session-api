plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
}

// Surface the exact Gradle failure as a GitHub Actions annotation so CI
// errors are visible without downloading logs.
gradle.buildFinished {
    failure?.let { error ->
        var current: Throwable? = error
        val messages = mutableListOf<String>()
        while (current != null) {
            current.message?.let { messages.add(it) }
            current = current.cause
        }
        val text = messages.joinToString(" | ")
            .replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        println("::error title=Gradle failure::$text")
    }
}
