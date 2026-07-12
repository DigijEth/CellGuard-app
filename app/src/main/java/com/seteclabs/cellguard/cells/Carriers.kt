package com.seteclabs.cellguard.cells

/** Best-effort PLMN (MCC+MNC) -> carrier name for US networks. */
object Carriers {
    private val PLMN = mapOf(
        // Verizon (Xfinity Mobile, Visible, Spectrum all ride Verizon)
        "311480" to "Verizon", "310590" to "Verizon", "311270" to "Verizon",
        "311280" to "Verizon", "310890" to "Verizon",
        // T-Mobile (+ Metro, Mint, ex-Sprint)
        "310260" to "T-Mobile", "310160" to "T-Mobile", "310200" to "T-Mobile",
        "310210" to "T-Mobile", "310230" to "T-Mobile", "311882" to "T-Mobile",
        "312530" to "T-Mobile", "310120" to "T-Mobile (Sprint)",
        // AT&T (+ Cricket, FirstNet)
        "310410" to "AT&T", "310150" to "AT&T", "311180" to "AT&T",
        "310170" to "AT&T", "313100" to "FirstNet", "312770" to "FirstNet",
        // US Cellular / Dish
        "311580" to "US Cellular", "313340" to "Dish",
    )

    fun name(mcc: String, mnc: String): String? {
        if (mcc.isBlank() || mnc.isBlank()) return null
        return PLMN["$mcc$mnc"]
    }
}
