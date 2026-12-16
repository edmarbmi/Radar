package br.com.alertaradar.rota

data class RadarPoint(
    val id: Long,
    val latitude: Double,
    val longitude: Double,
    val speedLimitKmh: Int,
    val name: String,
    val source: String
)
