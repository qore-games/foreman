// Flashback, the replay mod, for the flashback_* tools (mc/FlashbackMc.kt): compiled against the one release they are
// made for, Flashback 0.50.0 for 26.3 (Modrinth version U1mfuj15), never shipped nor required: players install
// Flashback themselves, and without it (or with another release) the tools say so. Its jar is ~200 MB (FFmpeg natives
// included): Gradle downloads it once into its cache. A newer Flashback: its Modrinth version id here and Mc.FLASHBACK,
// then check what changed in its classes.
repositories {
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") { name = "Modrinth" } }
        filter { includeGroup("maven.modrinth") }
    }
}

dependencies {
    "compileOnly"("maven.modrinth:flashback:U1mfuj15") { isTransitive = false }
}
