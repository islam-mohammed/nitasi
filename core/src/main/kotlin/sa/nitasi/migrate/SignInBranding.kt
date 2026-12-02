package sa.nitasi.migrate

import java.nio.file.Files
import java.nio.file.Path

/*
 * How a tenant's sign-in pages look (docs/sign-in.md, "Settings of every instance", Branding, and
 * "The sign-in pages, right to left", P1-02 step 8): Nitasi's colours and the tenant's logo, set in
 * the tenant's instance by the command that creates tenants.
 */

/**
 * The colours that the sign-in pages take from Nitasi Teal. Nothing is typed here: they are read
 * from `web/src/styles.css`, the one place where a colour is written, which the build copies into
 * the command (`processResources` in build.gradle.kts). So a change of colour there reaches the
 * sign-in pages of every tenant made afterwards.
 */
class BrandColours(val light: Map<String, String>, val dark: Map<String, String>) {

    /** One value of a theme: `ink`, `canvas`, `primary` and so on, as `#rrggbb`. */
    fun of(theme: Map<String, String>, token: String): String =
        theme[token] ?: throw IllegalStateException("styles.css has no colour \"$token\" for this theme")

    companion object {
        /** The tokens the pages use, and what each stands for there. */
        val TOKENS = listOf("primary", "canvas", "critical", "ink")

        private const val RESOURCE = "/sign-in/styles.css"

        /** The colours of the copy of `styles.css` inside the command. */
        fun fromBuild(): BrandColours {
            val stream = BrandColours::class.java.getResourceAsStream(RESOURCE)
                ?: throw IllegalStateException("$RESOURCE is not in the command: the build copies web/src/styles.css there")
            return parse(stream.use { String(it.readAllBytes(), Charsets.UTF_8) })
        }

        /** The colours of the `styles.css` at [path], for tests that read the file itself. */
        fun fromFile(path: Path): BrandColours = parse(Files.readString(path))

        private val colour = Regex("--color-([a-z-]+):[ \t]*(#[0-9a-fA-F]{6})[ \t]*;")

        /**
         * `styles.css` writes the light colours in `@theme`, and the dark ones in the `:root` rule inside
         * `@media (prefers-color-scheme: dark)`, so the text is split at that media query.
         */
        fun parse(css: String): BrandColours {
            val media = css.indexOf("@media (prefers-color-scheme: dark)")
            require(media > 0) { "styles.css has no dark colours (@media (prefers-color-scheme: dark))" }
            fun read(text: String) = colour.findAll(text).associate { it.groupValues[1] to it.groupValues[2].lowercase() }
            val light = read(css.substring(0, media))
            val dark = read(css.substring(media))
            TOKENS.forEach { token ->
                require(token in light) { "styles.css has no light colour \"$token\"" }
                require(token in dark) { "styles.css has no dark colour \"$token\"" }
            }
            return BrandColours(light, dark)
        }
    }
}

/** A tenant's logo, as the file it was given in. */
class TenantLogo(val fileName: String, val contentType: String, val bytes: ByteArray) {
    init {
        require(bytes.size in 1..MAX_BYTES) { "the logo is ${bytes.size} bytes; it must be between 1 and $MAX_BYTES" }
    }

    companion object {
        /** Zitadel refuses a logo above this size. */
        const val MAX_BYTES = 524_288

        private val types = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "svg" to "image/svg+xml")

        /** The file at [path]: a PNG, a JPEG or an SVG, up to [MAX_BYTES]. */
        fun fromFile(path: Path): TenantLogo {
            val extension = path.fileName.toString().substringAfterLast('.', "").lowercase()
            val type = types[extension] ?: throw IllegalArgumentException("--logo \"$path\" is not a .png, .jpg or .svg file")
            require(Files.isRegularFile(path)) { "--logo \"$path\" is not a file" }
            return TenantLogo(path.fileName.toString(), type, Files.readAllBytes(path))
        }
    }
}
