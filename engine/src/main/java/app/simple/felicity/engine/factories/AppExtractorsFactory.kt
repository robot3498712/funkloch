package app.simple.felicity.engine.factories

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import app.simple.felicity.engine.extractors.AiffExtractor
import app.simple.felicity.repository.subsonic.SongUri

@UnstableApi
class AppExtractorsFactory : ExtractorsFactory {

    private val defaultFactory = DefaultExtractorsFactory().apply {
        setConstantBitrateSeekingEnabled(true)
        setConstantBitrateSeekingAlwaysEnabled(true)
    }

    // Estimating seek positions reads many seconds ahead, and a live stream cannot seek anyway.
    private val radioFactory = DefaultExtractorsFactory()

    override fun createExtractors(): Array<Extractor> {
        return defaultFactory.createExtractors() + AiffExtractor()
    }

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val factory = if (SongUri.parse(uri.toString())?.radio == true) radioFactory else defaultFactory
        return factory.createExtractors(uri, responseHeaders) + AiffExtractor()
    }
}