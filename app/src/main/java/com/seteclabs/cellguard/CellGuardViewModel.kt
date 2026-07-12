package com.seteclabs.cellguard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.seteclabs.cellguard.model.CellGuardState
import com.seteclabs.cellguard.root.RootBridge
import com.seteclabs.cellguard.service.DetectorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Bridges the Compose UI to the on-device detector.
 *
 * The live [CellGuardState] is produced by [DetectorService], which polls the
 * KSU module (cgctl.sh status/alerts) and decodes /proc/cgcap/frames on-device.
 * The ViewModel simply re-exposes that flow and forwards the two control toggles
 * to the module via [RootBridge]. Toggle writes run on an IO dispatcher; the new
 * state is observed on the next detector poll, so we don't optimistically mutate.
 */
class CellGuardViewModel : ViewModel() {

    /** Live detector state, surfaced by the foreground service. */
    val state: StateFlow<CellGuardState> = DetectorService.state

    /** Block 2G/3G enforcement (ratlock). The detector picks up the new
     *  state on its next poll, which refreshes [state]. */
    fun setBlock(on: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { RootBridge.setBlock(on) }
    }

    /** IMSI-catcher detection daemon. */
    fun setDetect(on: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { RootBridge.setDetect(on) }
    }
}
