package app.simple.felicity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ServerAssetsTest {
    @Test
    fun webPlayerUsesOnlyLocalAssets() {
        val assets = File("src/main/assets/server")
        assertTrue(assets.resolve("index.html").isFile)
        val remote = Regex("""(?i)https?://|//[a-z0-9-]+\.""")
        assets.walkTopDown().filter { it.isFile }.forEach { file ->
            val text = file.readText().replace("http://www.w3.org/2000/svg", "")
            assertFalse("External URL in $file", remote.containsMatchIn(text))
        }
    }
}
