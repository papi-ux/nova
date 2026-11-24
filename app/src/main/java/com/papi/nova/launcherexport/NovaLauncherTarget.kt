package com.papi.nova.launcherexport

/**
 * The launchers Nova exports to, and what each needs to open an entry in Nova. Every one launches
 * [TRAMPOLINE_ACTIVITY], the component home-screen shortcuts already use, in whichever Nova
 * package is installed; Pegasus launches it with the existing host and app extras, the others hand
 * Nova the entry file with a read grant.
 *
 * Commands and placeholders follow RamazanKara/nightjar at 0659cd2e (docs/FRONTENDS.md,
 * FrontendLauncher.java), GPL-3.0: Beacon's `{file_uri}` differs from Daijisho's and Pegasus's
 * `{file.uri}`, and ES-DE takes `%ROMPROVIDER%`.
 */
enum class NovaLauncherTarget(val id: String, val label: String) {
    BEACON("beacon", "Beacon"),
    ES_DE("esde", "ES-DE"),
    DAIJISHO("daijisho", "Daijisho"),
    PEGASUS("pegasus", "Pegasus");

    /** Whether the export also writes cover art, and where: ES-DE's media folder or Pegasus's. */
    val writesArtwork: Boolean get() = this == ES_DE || this == PEGASUS

    /** Whether the export can also merge a system into a second, ES-DE configuration folder. */
    val usesConfigFolder: Boolean get() = this == ES_DE

    /**
     * What to paste into the launcher, for the Nova package [packageName]; null for ES-DE and
     * Pegasus, whose configuration the export writes itself.
     */
    fun launchCommand(packageName: String): String? {
        val component = component(packageName)
        return when (this) {
            BEACON -> "am start -n $component -a android.intent.action.VIEW --grant-read-uri-permission -d {file_uri}"
            DAIJISHO -> "-n $component -a android.intent.action.VIEW --grant-read-uri-permission -d {file.uri}"
            ES_DE, PEGASUS -> null
        }
    }

    companion object {
        /** The activity every entry opens; the same class in every Nova package. */
        const val TRAMPOLINE_ACTIVITY = "com.papi.nova.ShortcutTrampoline"

        /** The folder entries go in, under the folder the user picks, and ES-DE's system name. */
        const val FOLDER_NAME = "nova"

        /** The packages Nova ships as, release first, for launchers that try them in order. */
        val KNOWN_PACKAGES = listOf("com.papi.nova", "com.papi.nova.pre", "com.papi.nova.root", "com.papi.nova.debug")

        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

        fun fromId(id: String?): NovaLauncherTarget? = entries.firstOrNull { it.id == id }

        /** A package name safe to put in a command or XML; anything else is refused. */
        fun requirePackage(packageName: String): String {
            require(PACKAGE_NAME.matches(packageName)) { "not a package name" }
            return packageName
        }

        fun component(packageName: String): String = "${requirePackage(packageName)}/$TRAMPOLINE_ACTIVITY"

        /** The installed package first, then the others Nova ships as. */
        fun packagesFor(installed: String): List<String> =
            (listOf(requirePackage(installed)) + KNOWN_PACKAGES).distinct()
    }
}
