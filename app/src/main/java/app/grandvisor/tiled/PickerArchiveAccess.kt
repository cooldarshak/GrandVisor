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
internal class PickerArchiveAccess(private val origin: DataSource.Factory) : DataSource.Factory {
    private val accepted = AtomicBoolean(false)
    val staging get() = !accepted.get()

    fun activate() { check(accepted.compareAndSet(false, true)) }

    fun prioritizeProgramme() = (origin as? MediaOriginRecovery.Factory)?.prioritizeProgramme()

    override fun createDataSource(): DataSource = create(speculative = false)

    fun create(speculative: Boolean, receipt: OptionalGroupReceipt? = null,
               priority: OriginRecoveryPriority? = null, programmeSegmentGroup: Boolean = false): DataSource {
        val source = (origin as? MediaOriginRecovery.Factory)
            ?.create(speculative, receipt, priority, programmeSegmentGroup) ?: origin.createDataSource()
        return object : DataSource by source, PlanRHttpStatus {
            override fun open(dataSpec: DataSpec): Long {
                if (staging) throw IOException("Picker archive input is unavailable in the local cache")
                return source.open(dataSpec)
            }

            override fun planRResponseCode(): Int = (source as? PlanRHttpStatus)?.planRResponseCode() ?: -1
        }
    }
}
