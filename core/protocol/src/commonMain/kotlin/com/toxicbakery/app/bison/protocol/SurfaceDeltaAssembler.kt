package com.toxicbakery.app.bison.protocol

/**
 * Result of applying a full surface frame, reuse, scroll, or delta in [SurfaceDeltaAssembler].
 *
 * When a `presentation_effects_fence` epoch (`endpoint.presentation.sync.v1`) was pending and is
 * satisfied by the committed frame, [presentationReadyControl] contains the outbound
 * `endpoint.presentation.ready.v1` control message to send back to the Herdr server.
 */
data class AssembledSurfaceResult(
    val frame: PaneSurfaceFrame,
    val presentationReadyControl: EndpointControlEnvelope? = null,
)

/**
 * Pure KMP stateful decoder/assembler that maintains the committed [PaneSurfaceFrame] baseline
 * per machine, applies [PaneSurfacePatch], `surface_reuse`, `surface_scroll`, and `surface_delta`,
 * and tracks `presentation_effects_fence` epochs (`endpoint.presentation.sync.v1` -> `endpoint.presentation.ready.v1`).
 */
class SurfaceDeltaAssembler {

    private val baselines = mutableMapOf<String, PaneSurfaceFrame>()
    private val pendingPresentationEpochs = mutableMapOf<String, ULong>()

    /**
     * Records a server `endpoint.presentation.sync.v1` fence epoch for [machineId].
     * The next coherent frame committed for [machineId] at or after [epoch] will emit
     * `endpoint.presentation.ready.v1`.
     */
    fun onPresentationSync(machineId: String, epoch: ULong) {
        pendingPresentationEpochs[machineId] = epoch
    }

    /**
     * Returns the last committed [PaneSurfaceFrame] for [machineId], or `null` if none exists.
     */
    fun getCommittedFrame(machineId: String): PaneSurfaceFrame? = baselines[machineId]

    /**
     * Commits a full [PaneSurfaceFrame] as the new baseline for [machineId].
     */
    fun commitFullFrame(machineId: String, frame: PaneSurfaceFrame): AssembledSurfaceResult {
        val width = frame.frame.width.toInt()
        val height = frame.frame.height.toInt()
        val committed = if (frame.frame.cells.size == width * height) {
            frame
        } else {
            val normalizedCells = RowBackedCellList.fromFlatList(width, height, frame.frame.cells)
            frame.copy(frame = frame.frame.copy(cells = normalizedCells))
        }
        baselines[machineId] = committed
        return AssembledSurfaceResult(
            frame = committed,
            presentationReadyControl = consumeReadyFenceIfSatisfied(machineId, committed),
        )
    }

    /**
     * Applies `endpoint.surface-reuse.v1`: retains the baseline cell grid from the previous
     * committed frame while updating pane geometry, splits, cursor, popup, graphics, and revision.
     */
    fun applySurfaceReuse(machineId: String, metadataFrame: PaneSurfaceFrame): AssembledSurfaceResult {
        val previous = baselines[machineId]
        val width = metadataFrame.frame.width.toInt()
        val height = metadataFrame.frame.height.toInt()
        val reusedCells = if (
            previous != null &&
            previous.frame.width == metadataFrame.frame.width &&
            previous.frame.height == metadataFrame.frame.height
        ) {
            previous.frame.cells
        } else if (metadataFrame.frame.cells.size == width * height) {
            metadataFrame.frame.cells
        } else {
            RowBackedCellList.fromFlatList(width, height, metadataFrame.frame.cells)
        }
        val resolvedCursor = metadataFrame.frame.cursor ?: previous?.frame?.cursor
        val committed = if (
            reusedCells === metadataFrame.frame.cells &&
            resolvedCursor == metadataFrame.frame.cursor
        ) {
            metadataFrame
        } else {
            metadataFrame.copy(
                frame = metadataFrame.frame.copy(
                    cells = reusedCells,
                    cursor = resolvedCursor,
                ),
            )
        }
        baselines[machineId] = committed
        return AssembledSurfaceResult(
            frame = committed,
            presentationReadyControl = consumeReadyFenceIfSatisfied(machineId, committed),
        )
    }

    /**
     * Applies an incremental [PaneSurfacePatch] (or `endpoint.surface-delta.v1`) against the
     * baseline frame for [machineId].
     */
    fun applyPatch(machineId: String, patch: PaneSurfacePatch): AssembledSurfaceResult? {
        val previous = baselines[machineId] ?: return null
        val width = patch.width.toInt()
        val height = patch.height.toInt()
        val sameSize = previous.frame.width == patch.width && previous.frame.height == patch.height
        val updatedCells: List<CellData> = if (sameSize) {
            if (patch.rows.isEmpty()) {
                previous.frame.cells
            } else {
                RowBackedCellList.fromFlatList(width, height, previous.frame.cells)
                    .applyPatchRows(patch.rows)
            }
        } else {
            RowBackedCellList.empty(width, height).applyPatchRows(patch.rows)
        }

        val committed = previous.copy(
            bootId = patch.bootId,
            revision = patch.revision,
            frame = FrameData(
                width = patch.width,
                height = patch.height,
                cells = updatedCells,
                cursor = patch.cursor ?: previous.frame.cursor,
            ),
            panes = patch.panes ?: previous.panes,
            splits = patch.splits ?: previous.splits,
            popup = patch.popup ?: previous.popup,
            graphics = patch.graphics ?: previous.graphics,
            presentationEpoch = patch.presentationEpoch ?: previous.presentationEpoch,
        )
        baselines[machineId] = committed
        return AssembledSurfaceResult(
            frame = committed,
            presentationReadyControl = consumeReadyFenceIfSatisfied(machineId, committed),
        )
    }

    /**
     * Alias for [applyPatch] used for `endpoint.surface-delta.v1` payloads decoded to [PaneSurfacePatch].
     */
    fun applySurfaceDelta(machineId: String, patch: PaneSurfacePatch): AssembledSurfaceResult? =
        applyPatch(machineId, patch)

    /**
     * Applies `endpoint.surface-scroll.v1`: shifts rows inside [region] by [deltaRows]
     * (positive = scroll content up / new lines at bottom; negative = scroll content down / new lines at top),
     * clears vacated rows with blank cells, and optionally applies a trailing [patch] for the newly exposed rows.
     */
    fun applySurfaceScroll(
        machineId: String,
        region: SurfaceRect,
        deltaRows: Int,
        patch: PaneSurfacePatch? = null,
    ): AssembledSurfaceResult? {
        val previous = baselines[machineId] ?: return null
        val committed = if (patch != null) {
            val patchWidth = patch.width.toInt()
            val patchHeight = patch.height.toInt()
            val targetCells: List<CellData> = if (
                previous.frame.width == patch.width &&
                previous.frame.height == patch.height
            ) {
                val noScroll = deltaRows == 0 ||
                    region.width == 0u.toUShort() ||
                    region.height == 0u.toUShort()
                if (noScroll && patch.rows.isEmpty()) {
                    previous.frame.cells
                } else {
                    RowBackedCellList.fromFlatList(patchWidth, patchHeight, previous.frame.cells)
                        .scrollAndPatch(region, deltaRows, patch.rows)
                }
            } else {
                RowBackedCellList.empty(patchWidth, patchHeight).applyPatchRows(patch.rows)
            }
            previous.copy(
                bootId = patch.bootId,
                revision = patch.revision,
                frame = FrameData(
                    width = patch.width,
                    height = patch.height,
                    cells = targetCells,
                    cursor = patch.cursor ?: previous.frame.cursor,
                ),
                panes = patch.panes ?: previous.panes,
                splits = patch.splits ?: previous.splits,
                popup = patch.popup ?: previous.popup,
                graphics = patch.graphics ?: previous.graphics,
                presentationEpoch = patch.presentationEpoch ?: previous.presentationEpoch,
            )
        } else {
            val gridWidth = previous.frame.width.toInt()
            val gridHeight = previous.frame.height.toInt()
            val rx = region.x.toInt().coerceIn(0, gridWidth)
            val ry = region.y.toInt().coerceIn(0, gridHeight)
            val rw = region.width.toInt().coerceAtMost(gridWidth - rx)
            val rh = region.height.toInt().coerceAtMost(gridHeight - ry)
            if (rw <= 0 || rh <= 0 || deltaRows == 0) {
                previous
            } else {
                val scrolledCells = RowBackedCellList.fromFlatList(gridWidth, gridHeight, previous.frame.cells)
                    .scrollAndPatch(region, deltaRows, null)
                previous.copy(
                    frame = previous.frame.copy(cells = scrolledCells),
                )
            }
        }

        baselines[machineId] = committed
        return AssembledSurfaceResult(
            frame = committed,
            presentationReadyControl = consumeReadyFenceIfSatisfied(machineId, committed),
        )
    }

    fun clear(machineId: String) {
        baselines.remove(machineId)
        pendingPresentationEpochs.remove(machineId)
    }

    private fun consumeReadyFenceIfSatisfied(
        machineId: String,
        frame: PaneSurfaceFrame,
    ): EndpointControlEnvelope? {
        if (pendingPresentationEpochs.isEmpty()) return null
        val pendingEpoch = pendingPresentationEpochs[machineId] ?: return null
        val frameEpoch = frame.presentationEpoch
        if (frameEpoch == null || frameEpoch >= pendingEpoch) {
            pendingPresentationEpochs.remove(machineId)
            val resolvedEpoch = frameEpoch ?: pendingEpoch
            return EndpointControlEnvelope(
                kind = KIND_PRESENTATION_READY,
                dataJson = """{"epoch":$resolvedEpoch}""",
            )
        }
        return null
    }

    companion object {
        const val KIND_PRESENTATION_SYNC: String = "endpoint.presentation.sync.v1"
        const val KIND_PRESENTATION_READY: String = "endpoint.presentation.ready.v1"
    }
}
