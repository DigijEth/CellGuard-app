package com.seteclabs.cellguard.model

data class Tower(
    val rat: String,
    val registered: Boolean,
    val mcc: String,
    val mnc: String,
    val ci: Long,
    val pci: Int,
    val tac: Int,
    val earfcn: Int,
    val rsrp: Int?,
    val rsrq: Int?,
    val op: String
)

data class Alert(
    val ts: Long,
    val kind: String,
    val detail: String
)

data class CellGuardState(
    val serving: Tower?,
    val neighbors: List<Tower>,
    val plmn: String,
    val operator: String,
    val rat: String,
    val frames: Long,
    val blockEnabled: Boolean,
    val detectEnabled: Boolean,
    val ratLock: Boolean,
    val suspect: List<String>,
    val alerts: List<Alert>,
    val traveling: Boolean = false,
    val areas: Int = 0,
    val loggedTowers: Int = 0
)
