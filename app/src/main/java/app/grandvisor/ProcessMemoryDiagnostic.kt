package app.grandvisor

import android.content.Context
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import app.grandvisor.tiled.NativeStitchingDeviceBudget
import app.grandvisor.tiled.NativeStitchingEngine
import app.grandvisor.tiled.SpeculativeMemoryAdmission

/** Opt-in diagnostic only. Platform PSS categories can overlap other metrics. */
internal object ProcessMemoryDiagnostic {
    fun sample(context: Context): String {
        val memory = Debug.MemoryInfo()
        Debug.getMemoryInfo(memory)
        val runtime = Runtime.getRuntime()
        val headroom = NativeStitchingDeviceBudget.sample(context)
        val fragments = NativeStitchingEngine.fragmentMemorySnapshot()
        val rss = runCatching {
            java.io.File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmRSS:") }
                    ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
            }
        }.getOrNull()
        val thermal = context.getSystemService(PowerManager::class.java)?.currentThermalStatus
        val refresh = runCatching { context.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate }.getOrNull()
        val runtimeStats=runCatching{Debug.getRuntimeStats()}.getOrDefault(emptyMap())
        return "GC_PROCESS_MEMORY uptimeMs=${SystemClock.elapsedRealtime()} pid=${android.os.Process.myPid()} " +
            "processCpuMs=${android.os.Process.getElapsedCpuTime()} gcCount=${runtimeStats["art.gc.gc-count"]?:"unavailable"} " +
            "gcTimeMs=${runtimeStats["art.gc.gc-time"]?:"unavailable"} gcAllocatedBytes=${runtimeStats["art.gc.bytes-allocated"]?:"unavailable"} " +
            "pssKiB=${memory.totalPss} rssKiB=${rss ?: -1} " +
            "jvmUsedBytes=${runtime.totalMemory() - runtime.freeMemory()} jvmCommittedBytes=${runtime.totalMemory()} " +
            "nativeHeapAllocatedBytes=${Debug.getNativeHeapAllocatedSize()} nativeHeapSizeBytes=${Debug.getNativeHeapSize()} " +
            "platformGraphicsKiB=${memory.getMemoryStat("summary.graphics") ?: "unavailable"} externalCodecGpu=NOT_MEASURED defaultDisplayHz=${refresh ?: -1f} " +
            "platformNativeHeapKiB=${memory.getMemoryStat("summary.native-heap") ?: "unavailable"} " +
            "platformJavaHeapKiB=${memory.getMemoryStat("summary.java-heap") ?: "unavailable"} " +
            "platformCodeKiB=${memory.getMemoryStat("summary.code") ?: "unavailable"} " +
            "platformStackKiB=${memory.getMemoryStat("summary.stack") ?: "unavailable"} " +
            "platformPrivateOtherKiB=${memory.getMemoryStat("summary.private-other") ?: "unavailable"} " +
            "platformSystemKiB=${memory.getMemoryStat("summary.system") ?: "unavailable"} " +
            "process64Bit=${android.os.Process.is64Bit()} nativeLibraryReady=${NativeStitchingEngine.isLibraryReady()} " +
            "osAvailableBytes=${headroom?.available ?: -1} osThresholdBytes=${headroom?.threshold ?: -1} " +
            "lowRam=${headroom?.lowRam} lowMemory=${headroom?.lowMemory} thermal=${thermal ?: -1} effectivePlaybackThermal=${VideoThermalBudget.effectiveStatus(thermal ?: -1)} " +
            fragmentFields(fragments) + " " + engineFields(NativeStitchingEngine.engineMemorySnapshot()) +
            forecastBudgetFields(SpeculativeMemoryAdmission.process.budgetSnapshot(),headroom,
                app.grandvisor.tiled.MediaPressurePolicy.process.currentConstrained()) + Media3MemoryOwners.snapshot().let { (owners, bytes) ->
                " media3AllocatorOwners=$owners media3InUseBytes=$bytes"
            } + Media3MemoryOwners.ownerFields() + app.grandvisor.scene.SceneGraphicsOwners.process.fields() +
            MediaMemoryAccounting.process.diagnosticFields() + OverlayRasterOwnership.fields() + OverlayGpuAdmission.fields()+HudWorkerAdmission.fields() + " hudRawSurfaceOwners=${HudRawSurfaceAdmission.count()} " +
            compactTimingFields(app.grandvisor.tiled.NativeHotPath.compactTimingSnapshot()) + " " +
            circuitFields(app.grandvisor.tiled.NativeHotPath.circuitOwnerSnapshot()) + " " +
            nativeHudFields(app.grandvisor.tiled.NativeHotPath.hudGlMemorySnapshot()) + " " +
            DmaBufFdInventory.sample().fields() + " " + replayDiskFields(context.cacheDir)
    }

    /** Atomic forecast ledger endpoint. Resident allocations, PSS and GPU
     * reservation scopes remain separate; never sum these projections. */
    internal fun forecastBudgetFields(snapshot:SpeculativeMemoryAdmission.BudgetSnapshot,
        headroom:NativeStitchingDeviceBudget.Headroom?,constrained:Boolean):String {
        val limit=headroom?.let{SpeculativeMemoryAdmission.limit(it)}
        val remaining=limit?.let{snapshot.optionalRemaining(it)}
        return " speculativeForecastBytes=${snapshot.optional} speculativePeakForecastBytes=${snapshot.optionalPeak}" +
            " foregroundForecastBytes=${snapshot.mandatory} foregroundPeakForecastBytes=${snapshot.mandatoryPeak}" +
            " optionalForecastLimitBytes=${limit?:"UNAVAILABLE"} optionalForecastRemainingBytes=${remaining?:"UNAVAILABLE"}" +
            " mediaPressureConstrained=$constrained memoryBudgetScope=FORECAST_NOT_RESIDENT_MANDATORY_NOT_CAPPED" +
            " fragmentAdmissionHeadroomBytes=${headroom?.let{NativeStitchingDeviceBudget.fragmentHeadroom(it)}?:"UNAVAILABLE"} "
    }

    /** Bounded off-frame diagnostic metadata scan. On any access error or
     * unexpectedly large directory, do not claim zero bytes. Disk bytes
     * are separate from heap and PSS; partial counts are not reported. */
    fun replayDiskFields(root:java.io.File):String {
        fun sample(name:String,prefix:String):String {
            val directory=java.io.File(root,name)
            val measured=runCatching {
                var files=0;var bytes=0L
                if(directory.exists()){
                    java.nio.file.Files.newDirectoryStream(directory.toPath()).use { entries ->
                        for(path in entries){
                            check(++files<=256)
                            val attrs=java.nio.file.Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes::class.java,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            check(attrs.isRegularFile)
                            bytes=Math.addExact(bytes,attrs.size())
                        }
                    }
                }
                files to bytes
            }.getOrNull()
            return "${prefix}Files=${measured?.first?:"UNAVAILABLE"} ${prefix}Bytes=${measured?.second?:"UNAVAILABLE"}"
        }
        return sample("replay-timing","replayCoreDisk")+" "+sample("replay-previews","replayPreviewDisk")+" replayDiskScope=FILE_LENGTH_NOT_HEAP"
    }

    /** Packed payload is already included in native heap/PSS. Do not add it
     * again or report it as a measured total process saving. */
    fun compactTimingFields(values: LongArray?): String {
        if(values?.size==20||values?.size==24)return compactTimingSplitFields(values)
        if (values == null || values.size !in setOf(3, 6, 9) || values.any { it < 0 } ||
            values[1] > 64L * 1024 * 1024 || values[0] > values[2] ||
            values[0] > values[1] / 8 || values[2] > values[1] / 4 ||
            values[0] * 8 + values[2] * 4 != values[1]) return "nativeCompactTiming=UNAVAILABLE"
        val positions = if (values.size >= 6) {
            if (values[4] > 64L * 1024 * 1024 - values[1] || values[3] > values[5] ||
                values[5] > values[4] / 4 || values[3] > values[4] / 8 ||
                values[4] - values[5] * 4 < values[3] * 8 ||
                (values[4] - values[5] * 4) % 8 != 0L) return "nativeCompactTiming=UNAVAILABLE"
            " nativeCompactCoordinateOwners=${values[3]} nativeCompactCoordinateBytes=${values[4]} nativeCompactCoordinateSamples=${values[5]}"
        } else " nativeCompactCoordinateBytes=UNAVAILABLE"
        val telemetry = if (values.size == 9) {
            if (values[7] > 64L * 1024 * 1024 - values[1] - values[4] ||
                values[6] > values[8] || values[8] > values[7] * 2 ||
                values[7] > (values[8] * 9 + values[6] * 7) / 8) return "nativeCompactTiming=UNAVAILABLE"
            " nativeCompactTelemetryOwners=${values[6]} nativeCompactTelemetryBytes=${values[7]} nativeCompactTelemetrySamples=${values[8]}"
        } else " nativeCompactTelemetryBytes=UNAVAILABLE"
        return "nativeCompactTimingOwners=${values[0]} nativeCompactTimingBytes=${values[1]} " +
            "nativeCompactTimingSamples=${values[2]} nativeCompactTimingScope=REGISTERED_PAYLOAD" + positions + telemetry
    }

    /** New schema separates shared window indices and snapshot-delta packets.
     * Their bytes cannot satisfy the historical direct-times/9-bit equation.
     * Binding vector capacity is additional logical owner memory, not PSS. */
    private fun compactTimingSplitFields(v:LongArray):String {
        val unavailable="nativeCompactTiming=UNAVAILABLE"
        val cap=64L*1024*1024
        if((0..15).any{v[it]<0} || listOf(1,4,7,10,14).any{v[it]>cap})return unavailable
        val coordinateWindows=if(v.size==24){
            val count=v[20];val bytes=v[21];val samples=v[22];val spans=v[23]
            if(count<0||bytes !in 0L..cap||samples<0||spans<0||count>spans||spans>samples||
                spans>cap/12||(spans==0L&&bytes!=0L)||(spans>0&&bytes!=spans*12&&bytes!=spans*24)||
                (count==0L)!=(spans==0L)||spans>count*1024)return unavailable
            " nativeCompactCoordinateWindowOwners=$count nativeCompactCoordinateWindowIndexBytes=$bytes nativeCompactCoordinateWindowLogicalSamples=$samples nativeCompactCoordinateWindowSpans=$spans"
        }else " nativeCompactCoordinateWindowIndexBytes=UNAVAILABLE"
        val payload=v[1]+v[4]+v[7]+v[10]+v[14]+(if(v.size==24)v[21] else 0L)
        if(payload>cap || v[0]>v[2] || v[0]>v[1]/8 || v[2]>v[1]/4 || v[0]*8+v[2]*4!=v[1])return unavailable
        if(v[3]>v[5] || v[3]>v[4]/8 || v[5]>v[4]/4 || v[4]-v[5]*4<v[3]*8 || (v[4]-v[5]*4)%8!=0L)return unavailable
        if(v[6]>v[8] || v[8]>v[7]*2 || v[7]>v[8]*2 || (v[6]==0L)!=(v[7]==0L))return unavailable
        // Every nonempty window span is one native pointer and two sizes
        // (12 bytes on 32-bit; 24 on 64-bit). Logical alias rows are
        // deliberately not charged as another timestamp payload.
        if(v[9]>v[12]||v[12]>v[11]||v[12]>cap/12 ||
            (v[12]==0L&&v[10]!=0L)||(v[12]>0L&&v[10]!=v[12]*12&&v[10]!=v[12]*24)||
            (v[9]==0L)!=(v[12]==0L)||v[12]>v[9]*1024)return unavailable
        if(v[13]>v[15]||v[15]>v[14]/2||v[14]>v[15]*18||(v[13]==0L)!=(v[14]==0L))return unavailable
        fun binding(index:Int,name:String):String? {
            val count=v[index];val bytes=v[index+1]
            if(count==-1L&&bytes==-1L)return " ${name}Owners=UNAVAILABLE ${name}VectorBytes=UNAVAILABLE"
            if(count !in 0L..64L||bytes !in 0L..cap||(count==0L)!=(bytes==0L))return null
            return " ${name}Owners=$count ${name}VectorBytes=$bytes"
        }
        val positions=binding(16,"nativePositionBinding")?:return unavailable
        val floors=binding(18,"nativeFloorBinding")?:return unavailable
        return "nativeCompactTimingOwners=${v[0]+v[9]} nativeCompactTimingBytes=${v[1]+v[10]} nativeCompactTimingSamples=${v[2]} nativeCompactTimingScope=REGISTERED_PAYLOAD_AND_WINDOW_INDEX " +
            "nativeCompactDirectTimingBytes=${v[1]} nativeCompactWindowOwners=${v[9]} nativeCompactWindowIndexBytes=${v[10]} nativeCompactWindowLogicalSamples=${v[11]} nativeCompactWindowSpans=${v[12]} " +
            "nativeCompactCoordinateOwners=${v[3]} nativeCompactCoordinateBytes=${v[4]} nativeCompactCoordinateSamples=${v[5]} " +
            "nativeCompactTelemetryOwners=${v[6]} nativeCompactTelemetryBytes=${v[7]} nativeCompactTelemetrySamples=${v[8]} " +
            "nativeCompactSnapshotDeltaOwners=${v[13]} nativeCompactSnapshotDeltaBytes=${v[14]} nativeCompactSnapshotDeltaRows=${v[15]} nativeCompactRegistryPayloadBytes=$payload" +
            positions+floors+coordinateWindows+" nativeTimingBindingScope=VECTOR_CAPACITY_NOT_TOTAL_HEAP"
    }

    fun circuitFields(values:LongArray?):String {
        if(values==null||values.size!=2||values[0] !in 0L..32L||values[1] !in 0L..(8L*1024*1024)||
            (values[0]==0L)!=(values[1]==0L)||values[1]<8*values[0])return "nativeCircuitOwner=UNAVAILABLE"
        return "nativeCircuitOwners=${values[0]} nativeCircuitPayloadBytes=${values[1]} nativeCircuitScope=REGISTERED_VERTEX_INDEX_PAYLOAD"
    }
    fun nativeHudFields(values:LongArray?):String {
        if(values==null||values.size!=5||values.any{it<0L}||values[0]>4||values[1]>values[0]*128||
            values[2]>values[0]*4L*1024*1024||values[2]%4!=0L||
            (values[1]==0L)!=(values[2]==0L)||values[3]>values[0]*1024L*1024||
            (values[0]==0L)!=(values[3]==0L)||values[4]!=values[0]*196_608L)return "nativeHudMemory=UNAVAILABLE"
        return "nativeHudOwners=${values[0]} nativeHudResidentTextures=${values[1]} nativeHudTexturePayloadBytes=${values[2]} nativeHudCpuGeometryVectorBytes=${values[3]} nativeHudVboExtentBytes=${values[4]} nativeHudMemoryScope=LOGICAL_REGISTERED_EXTENTS_NOT_GPU_PSS"
    }
    fun engineFields(values: LongArray?): String {
        if (values == null || values.size !in setOf(9, 10, 12) || values.any { it < 0L } ||
            values[2] > values[1] || values[3] > values[1] - values[2] || values[5] < values[2] || values[5] > values[1] ||
            (values.size == 12 && (values[11] !in 0L..1L || values[11] == 0L && values[10] != 0L)))
            return "nativeEngineArena=UNAVAILABLE"
        return "nativeEngineId=${values[0]} nativeEngineReservedBytes=${values[1]} " +
            "nativeEnginePayloadBytes=${values[2]} nativeEngineBridgeBytes=${values[3]} " +
            "nativeEnginePayloadAllocations=${values[4]} nativeEnginePeakPayloadBytes=${values[5]} " +
            "nativeEngineInputCopyBytes=${values[6]} nativeEngineOutputCopyBytes=${values[7]} nativeEngineFutureCommitmentBytes=${values[8]}" +
            (if (values.size >= 10) " nativeEngineOwnedRunning=${values[9]} nativeEnginePayloadLowerBound=${values[9] > 0}" else "") +
            (if (values.size == 12) " nativeWorkspaceKnownCapacityBytes=${if (values[11] == 1L) values[10].toString() else "UNAVAILABLE"}" +
                " nativeWorkspaceScope=PARTIAL_OWNED_CAPACITY" else " nativeWorkspaceKnownCapacityBytes=UNAVAILABLE")
    }

    // A null snapshot means the library was not loaded or the query failed;
    // zero is reserved for a successfully measured empty native arena.
    fun fragmentFields(values: LongArray?): String {
        if (values == null || (values.size !in setOf(5,9,15,21,27,28,32,38)) || values.any { it < 0L } ||
            values[2] > values[1] || values[1] > values[0] ||
            (values.size >= 15 && (values[10] > values[9] || values[10] > values[0] - values[1])) ||
            (values.size >= 21 && (values[15] < values[6] || values[20] < values[0])) ||
            // One outcome per attempt and one distinct bypass per too-small
            // observation; validate using subtraction to avoid Long overflow.
            (values.size >= 27 && (values[23] > values[21] || values[24] > values[23] ||
                values[25] > values[23] - values[24] ||
                values[26] != values[23] - values[24] - values[25])) ||
            (values.size >= 28 && values[27] > values[21] - values[23]) ||
            (values.size >= 32 && (values[19] > values[28] || values[28] > values[29] ||
                values[30] > values[3] || values[31] > values[1] ||
                (values[30] == 0L) != (values[31] == 0L))) ||
            (values.size == 38 && (values[33] > values[32] ||
                (values[3] == 0L && values[32] != 0L) || (values[30] == 0L && values[33] != 0L) ||
                values[35] > values[34] || values[36] > values[37])))
            return "nativeFragmentArena=UNAVAILABLE"
        return "nativeFragmentCapacityBytes=${values[0]} nativeFragmentLiveCapacityBytes=${values[1]} " +
            "nativeFragmentLivePayloadBytes=${values[2]} nativeFragmentFreeCapacityBytes=${values[0] - values[1]} " +
            "nativeFragmentBackings=${values[3]} nativeFragmentAllocations=${values[4]}" +
            (if (values.size >= 9) " nativeOwnedOutputAllocations=${values[5]} nativeOwnedOutputReuses=${values[6]} " +
                "nativeAdoptedFragments=${values[7]} nativeAdoptedBytes=${values[8]}" else "") +
            (if (values.size >= 15) " nativeAtlasIdleLimitBytes=${values[9]} nativeAtlasIdleBytes=${values[10]}" +
                " nativeOwnedMissEmpty=${values[11]} nativeOwnedMissFit=${values[12]}" +
                " nativeOwnedMissCeiling=${values[13]} nativeOwnedAllocFailures=${values[14]}" else "") +
            (if (values.size >= 21) " nativeOwnedEligible=${values[15]} nativeOwnedMissPinned=${values[16]}" +
                " nativeOwnedMissDisabled=${values[17]} nativeAdoptRejected=${values[18]}" +
                " nativeStaleReleases=${values[19]} nativeFragmentPeakCapacityBytes=${values[20]}" else "") +
            (if (values.size >= 27) " nativeAtlasFitTooSmall=${values[21]} nativeAtlasFitTooLarge=${values[22]}" +
                " nativeAtlasResizeAttempts=${values[23]} nativeAtlasResizeSameAddress=${values[24]}" +
                " nativeAtlasResizeMoved=${values[25]} nativeAtlasResizeFailed=${values[26]}" else "") +
            (if (values.size >= 28) " nativeAtlasResizeBypassed=${values[27]}" else "") +
            (if (values.size >= 32) " nativeFragmentReleaseCount=${values[28]} nativeFragmentWipedBytes=${values[29]}" +
                " nativeFragmentPressureRetiredPinnedCount=${values[30]} nativeFragmentPressureRetiredPinnedBytes=${values[31]}" else "") +
            (if (values.size == 38) " nativeFragmentOldestBackingMs=${values[32]} nativeFragmentOldestPressureRetiredMs=${values[33]}" +
                " nativeFragmentReleasedAgeSumMs=${values[34]} nativeFragmentReleasedMaxAgeMs=${values[35]}" +
                " nativeFragmentFallbackCopyCount=${values[36]} nativeFragmentFallbackCopyBytes=${values[37]}" else "")
    }
}
