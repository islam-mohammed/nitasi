package sa.nitasi.migrate

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Where the sign-in pages' colours and logo come from, with no Zitadel (docs/sign-in.md, P1-02 step 8). */
class BrandColoursTest {

    /** The web app's design tokens, the one place where a colour is written. */
    private val styles: Path = Path.of("..", "web", "src", "styles.css")

    /** A value read from the file by another way than the command's: the first `--color-name` after [from]. */
    private fun valueAfter(text: String, from: Int, name: String): String =
        Regex("--color-$name: *(#[0-9a-fA-F]{6})").find(text, from)!!.groupValues[1].lowercase()

    @Test
    fun `the pages take every colour from the design tokens, light and dark, and none is written in the command`() {
        val text = Files.readString(styles)
        val dark = text.indexOf("@media (prefers-color-scheme: dark)")
        val colours = BrandColours.fromFile(styles)
        BrandColours.TOKENS.forEach { token ->
            assertThat(colours.of(colours.light, token)).describedAs("light $token").isEqualTo(valueAfter(text, 0, token))
            assertThat(colours.of(colours.dark, token)).describedAs("dark $token").isEqualTo(valueAfter(text, dark, token))
        }
        // The light and the dark values differ, so a theme cannot be read twice by mistake.
        assertThat(colours.of(colours.light, "canvas")).isNotEqualTo(colours.of(colours.dark, "canvas"))
    }

    @Test
    fun `the command holds the tokens file itself, so that its colours are the web app's`() {
        val inCommand = BrandColours::class.java.getResourceAsStream("/sign-in/styles.css")!!.use { String(it.readAllBytes(), Charsets.UTF_8) }
        assertThat(inCommand).isEqualTo(Files.readString(styles))
        val colours = BrandColours.fromBuild()
        assertThat(colours.of(colours.light, "primary")).isEqualTo(BrandColours.fromFile(styles).let { it.of(it.light, "primary") })
    }

    @Test
    fun `a tokens file without a dark theme or without a colour the pages need is refused`() {
        assertThatThrownBy { BrandColours.parse("@theme { --color-primary: #112233; }") }.hasMessageContaining("no dark colours")
        val css = Files.readString(styles)
        assertThatThrownBy { BrandColours.parse(css.replace("--color-critical:", "--color-danger:")) }.hasMessageContaining("\"critical\"")
        assertThatThrownBy { BrandColours.parse(css.replace("--color-ink: #e7f0f0", "--color-text: #e7f0f0")) }.hasMessageContaining("dark colour \"ink\"")
    }

    @Test
    fun `a logo is a png, a jpeg or an svg of at most 512 KB, as the file's end says`(@TempDir directory: Path) {
        fun logo(name: String, size: Int = 10) = directory.resolve(name).also { Files.write(it, ByteArray(size) { 1 }) }
        assertThat(TenantLogo.fromFile(logo("a.png")).contentType).isEqualTo("image/png")
        assertThat(TenantLogo.fromFile(logo("a.JPG")).contentType).isEqualTo("image/jpeg")
        assertThat(TenantLogo.fromFile(logo("a.svg")).contentType).isEqualTo("image/svg+xml")
        assertThatThrownBy { TenantLogo.fromFile(logo("a.gif")) }.hasMessageContaining("not a .png, .jpg or .svg")
        assertThatThrownBy { TenantLogo.fromFile(logo("big.png", TenantLogo.MAX_BYTES + 1)) }.hasMessageContaining("must be between")
        assertThatThrownBy { TenantLogo.fromFile(logo("empty.png", 0)) }.hasMessageContaining("must be between")
        assertThatThrownBy { TenantLogo.fromFile(directory.resolve("missing.png")) }.isInstanceOf(Exception::class.java)
    }
}
