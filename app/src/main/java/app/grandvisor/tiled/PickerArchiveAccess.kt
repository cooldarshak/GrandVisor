package app.grandvisor.tiled

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import app.grandvisor.MediaOriginRecovery
import app.grandvisor.OptionalGroupReceipt
import app.grandvisor.OriginRecoveryPriority
import app.grandvisor.PlanRHttpStatus
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** The preparation may borrow resident data. The same capture can open
 * authorized origin reads only after transfer to the normal foreground path. */
internal class PickerArchiveAccess(
    private val origin: DataSource.Factory,
    previewInputs: Map<FiniteArchiveMetadataReuse.FragmentKey, Int> = emptyMap(),
) : DataSource.Factory {
    private val accepted = AtomicBoolean(false)
    private val remainingInputs = previewInputs.toMutableMap()
    val staging get() = !accepted.get()

    @Synchronized fun activate() {
        check(remainingInputs.isEmpty() && accepted.compareAndSet(false, true))
    }

    @Synchronized fun borrow(key: FiniteArchiveMetadataReuse.FragmentKey, bytes: Int): Boolean {
        if (!staging || remainingInputs[key] != bytes) return false
        remainingInputs.remove(key)
        return true
    }

    @Synchronized fun complete(): Boolean = remainingInputs.isEmpty()

    fun prioritizeProgramme() = (origin as? MediaOriginRecovery.Factory)?.prioritizeProgramme()

    override fun createDataSource(): DataSource = create(speculative = false)

    fun create(speculative: Boolean, receipt: OptionalGroupReceipt? = null,
               priority: OriginRecoveryPriority? = null, programmeSegmentGroup: Boolean = false,
               playbackReadCancelled: (() -> Boolean)? = null): DataSource {
        val source = (origin as? MediaOriginRecovery.Factory)
            ?.create(speculative, receipt, priority, programmeSegmentGroup, playbackReadCancelled) ?: origin.createDataSource()
        return object : DataSource by source, PlanRHttpStatus, ArchiveRequestVariantEvidence {
            override fun boundArchiveVariants() =
                (source as? ArchiveRequestVariantEvidence)?.boundArchiveVariants().orEmpty()

            override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

            override fun open(dataSpec: DataSpec): Long {
                if (staging) throw IOException("Picker archive input is unavailable in the local cache")
                return source.open(dataSpec)
            }

            override fun planRResponseCode(): Int = (source as? PlanRHttpStatus)?.planRResponseCode() ?: -1
        }
    }
}
