package br.com.alertaradar.rota

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import br.com.alertaradar.rota.databinding.ActivityMainBinding
import com.google.android.gms.location.*
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.OnMapReadyCallback
import com.google.android.gms.maps.SupportMapFragment
import com.google.android.gms.maps.model.*
import com.google.maps.android.SphericalUtil
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), OnMapReadyCallback, TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private var googleMap: GoogleMap? = null
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var vehicleMarker: Marker? = null
    private var isBoatIcon = false
    private var alertDistanceMeters = 500.0
    private var currentSpeedKmh = 0
    private var currentBearing = 0f
    private var lastLocation: LatLng? = null

    private var isRecordingRoute = false
    private val recordedRoutePoints = mutableListOf<LatLng>()
    private var recordedRoutePolyline: Polyline? = null
    private var routeStartMarker: Marker? = null

    private var isRulerActive = false
    private val rulerPoints = mutableListOf<LatLng>()
    private val rulerMarkers = mutableListOf<Marker>()
    private var rulerPolyline: Polyline? = null

    private val radarList = mutableListOf<RadarPoint>()
    private val radarMarkers = mutableListOf<Marker>()
    private val radarCircles = mutableListOf<Circle>()
    private val alertedRadarIds = mutableSetOf<Long>()

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            startLocationUpdates()
        } else {
            Toast.makeText(this, "Permissão de GPS necessária para navegação.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        tts = TextToSpeech(this, this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        val mapFragment = supportFragmentManager.findFragmentById(R.id.mapFragment) as SupportMapFragment
        mapFragment.getMapAsync(this)

        setupUiListeners()
        loadSavedCustomLocations()
        loadSenatranData()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("pt", "BR"))
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    private fun speakAlert(message: String) {
        if (ttsReady) {
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "RADAR_ALERT")
        }
    }

    override fun onMapReady(map: GoogleMap) {
        googleMap = map
        map.mapType = GoogleMap.MAP_TYPE_HYBRID
        map.uiSettings.isCompassEnabled = true
        map.uiSettings.isMyLocationButtonEnabled = false
        map.uiSettings.isMapToolbarEnabled = false

        val initialPos = LatLng(-19.9885, -44.1325)
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(initialPos, 17f))

        vehicleMarker = map.addMarker(
            MarkerOptions()
                .position(initialPos)
                .icon(createVehicleBitmapDescriptor(isBoatIcon))
                .anchor(0.5f, 0.5f)
                .flat(true)
                .rotation(0f)
                .zIndex(10f)
        )

        renderRadarsOnMap()

        map.setOnMapClickListener { latLng ->
            if (isRulerActive) {
                addRulerPoint(latLng)
            } else {
                showAddLocationDialog(latLng)
            }
        }

        checkAndRequestLocationPermission()
    }

    private fun setupUiListeners() {
        binding.btnOpenMenu.setOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }

        binding.btnDist300.setOnClickListener { setAlertDistance(300.0) }
        binding.btnDist500.setOnClickListener { setAlertDistance(500.0) }
        binding.btnDist1000.setOnClickListener { setAlertDistance(1000.0) }

        binding.menuAtualizarSenatran.setOnClickListener {
            loadSenatranData(fitAllRadars = true)
            speakAlert("Base de dados do Senatran atualizada. Exibindo ${radarList.size} radares no mapa.")
            Toast.makeText(this, "${radarList.size} radares atualizados no mapa!", Toast.LENGTH_SHORT).show()
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }

        binding.menuGravarRota.setOnClickListener {
            isRecordingRoute = !isRecordingRoute
            if (isRecordingRoute) {
                recordedRoutePoints.clear()
                recordedRoutePolyline?.remove()
                recordedRoutePolyline = null
                routeStartMarker?.remove()
                routeStartMarker = null
                lastLocation?.let { startPt ->
                    recordedRoutePoints.add(startPt)
                    routeStartMarker = googleMap?.addMarker(
                        MarkerOptions().position(startPt).title("Início da Rota (Retorno)")
                    )
                }
                binding.menuGravarRota.text = "⏹ Parar Gravação de Rota"
                Toast.makeText(this, "Gravando rota para retorno...", Toast.LENGTH_SHORT).show()
            } else {
                binding.menuGravarRota.text = "⏺ Gravar Rota (Retorno)"
                Toast.makeText(this, "Rota salva no mapa.", Toast.LENGTH_SHORT).show()
            }
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }

        binding.menuSelecionarIcone.setOnClickListener {
            isBoatIcon = !isBoatIcon
            googleMap?.mapType = GoogleMap.MAP_TYPE_HYBRID
            vehicleMarker?.setIcon(createVehicleBitmapDescriptor(isBoatIcon))
            binding.menuSelecionarIcone.text = if (isBoatIcon) {
                "🚤 Ícone: Barco (Trocar Carro)"
            } else {
                "🚘 Ícone: Carro (Trocar Barco)"
            }
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }

        binding.menuRegua.setOnClickListener {
            isRulerActive = !isRulerActive
            binding.bannerRegua.visibility = if (isRulerActive) View.VISIBLE else View.GONE
            if (!isRulerActive) clearRuler()
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }

        binding.btnLimparRegua.setOnClickListener { clearRuler() }
        binding.btnSairRegua.setOnClickListener {
            isRulerActive = false
            clearRuler()
            binding.bannerRegua.visibility = View.GONE
        }
    }

    private fun setAlertDistance(meters: Double) {
        alertDistanceMeters = meters
        binding.btnDist300.setTextColor(if (meters == 300.0) Color.parseColor("#00E676") else Color.parseColor("#E2E8F0"))
        binding.btnDist500.setTextColor(if (meters == 500.0) Color.parseColor("#00E676") else Color.parseColor("#E2E8F0"))
        binding.btnDist1000.setTextColor(if (meters == 1000.0) Color.parseColor("#00E676") else Color.parseColor("#E2E8F0"))
        lastLocation?.let { checkNearbyRadars(it) }
    }

    private fun checkAndRequestLocationPermission() {
        val fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            startLocationUpdates()
        } else {
            locationPermissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                val newPos = LatLng(loc.latitude, loc.longitude)
                currentSpeedKmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt() else 0

                val prev = lastLocation
                if (loc.hasBearing() && loc.bearing != 0f) {
                    currentBearing = loc.bearing
                } else if (prev != null && SphericalUtil.computeDistanceBetween(prev, newPos) > 1.0) {
                    currentBearing = SphericalUtil.computeHeading(prev, newPos).toFloat()
                }

                lastLocation = newPos
                updateMapPosition(newPos, currentSpeedKmh, currentBearing)
            }
        }

        fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
    }

    private fun updateMapPosition(pos: LatLng, speedKmh: Int, bearing: Float) {
        binding.txtVelocidadeAtual.text = speedKmh.toString()

        vehicleMarker?.position = pos
        vehicleMarker?.rotation = bearing

        googleMap?.animateCamera(CameraUpdateFactory.newLatLng(pos), 450, null)

        if (isRecordingRoute) {
            val lastRecorded = recordedRoutePoints.lastOrNull()
            if (lastRecorded == null || SphericalUtil.computeDistanceBetween(lastRecorded, pos) >= 4.0) {
                recordedRoutePoints.add(pos)
                if (recordedRoutePoints.size == 1 && routeStartMarker == null) {
                    routeStartMarker = googleMap?.addMarker(
                        MarkerOptions().position(pos).title("Início da Rota (Retorno)")
                    )
                }
                if (recordedRoutePolyline == null) {
                    recordedRoutePolyline = googleMap?.addPolyline(
                        PolylineOptions()
                            .addAll(recordedRoutePoints)
                            .color(Color.parseColor("#00E676"))
                            .width(10f)
                    )
                } else {
                    recordedRoutePolyline?.points = recordedRoutePoints
                }
            }
        }

        checkNearbyRadars(pos)
    }

    private fun checkNearbyRadars(currentPos: LatLng) {
        var nearestRadar: RadarPoint? = null
        var minDist = Double.MAX_VALUE

        for (radar in radarList) {
            val radarPos = LatLng(radar.latitude, radar.longitude)
            val dist = SphericalUtil.computeDistanceBetween(currentPos, radarPos)

            if (dist <= alertDistanceMeters) {
                if (dist < minDist) {
                    minDist = dist
                    nearestRadar = radar
                }
                if (!alertedRadarIds.contains(radar.id)) {
                    alertedRadarIds.add(radar.id)
                    val msg = if (radar.speedLimitKmh > 0) {
                        "Atenção, radar a ${alertDistanceMeters.toInt()} metros. Limite de ${radar.speedLimitKmh} quilômetros por hora."
                    } else {
                        "Atenção, ${radar.name} a ${alertDistanceMeters.toInt()} metros."
                    }
                    speakAlert(msg)
                }
            } else if (dist > alertDistanceMeters + 150.0) {
                alertedRadarIds.remove(radar.id)
            }
        }

        if (nearestRadar != null) {
            binding.txtVelocidadeVia.text = if (nearestRadar.speedLimitKmh > 0) {
                nearestRadar.speedLimitKmh.toString()
            } else {
                "!"
            }

            if (nearestRadar.speedLimitKmh > 0 && currentSpeedKmh > nearestRadar.speedLimitKmh) {
                binding.cardVelocidadeAtual.setBackgroundColor(Color.parseColor("#B91C1C"))
            } else {
                binding.cardVelocidadeAtual.setBackgroundColor(Color.parseColor("#EB0F172A"))
            }
        } else {
            binding.txtVelocidadeVia.text = "--"
            binding.cardVelocidadeAtual.setBackgroundColor(Color.parseColor("#EB0F172A"))
        }
    }

    private fun addRulerPoint(pt: LatLng) {
        rulerPoints.add(pt)
        googleMap?.addMarker(
            MarkerOptions()
                .position(pt)
                .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_YELLOW))
        )?.let { rulerMarkers.add(it) }

        if (rulerPolyline == null) {
            rulerPolyline = googleMap?.addPolyline(
                PolylineOptions().addAll(rulerPoints).color(Color.parseColor("#FACC15")).width(8f)
            )
        } else {
            rulerPolyline?.points = rulerPoints
        }

        val meters = SphericalUtil.computeLength(rulerPoints)
        val formatted = if (meters >= 1000.0) {
            String.format(Locale("pt", "BR"), "%.2f km", meters / 1000.0)
        } else {
            "${meters.toInt()} m"
        }
        binding.txtInfoRegua.text = "📏 Régua: $formatted (${rulerPoints.size} pontos)"
    }

    private fun clearRuler() {
        rulerPoints.clear()
        rulerMarkers.forEach { it.remove() }
        rulerMarkers.clear()
        rulerPolyline?.remove()
        rulerPolyline = null
        binding.txtInfoRegua.text = "📏 Régua: 0 m (0 pontos)"
    }

    private fun showAddLocationDialog(latLng: LatLng) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val inputName = EditText(this).apply {
            hint = "Nome (ex: Radar Fixo / Ponto de Pesca)"
        }
        val inputSpeed = EditText(this).apply {
            hint = "Limite km/h (0 para aviso simples)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("60")
        }
        layout.addView(inputName)
        layout.addView(inputSpeed)

        AlertDialog.Builder(this)
            .setTitle("Adicionar Local no Mapa")
            .setView(layout)
            .setPositiveButton("Salvar") { _, _ ->
                val name = inputName.text.toString().trim().ifEmpty { "Local Marcado" }
                val limit = inputSpeed.text.toString().toIntOrNull() ?: 0
                val newPoint = RadarPoint(
                    id = System.currentTimeMillis(),
                    latitude = latLng.latitude,
                    longitude = latLng.longitude,
                    speedLimitKmh = limit,
                    name = name,
                    source = "USUARIO"
                )
                radarList.add(newPoint)
                saveCustomLocations()
                renderRadarsOnMap()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun loadSenatranData(fitAllRadars: Boolean = false) {
        radarList.removeAll { it.source == "SENATRAN" }
        radarList.add(RadarPoint(1L, -19.9862, -44.1305, 60, "Radar Av. Principal", "SENATRAN"))
        radarList.add(RadarPoint(2L, -19.9838, -44.1282, 50, "Radar Centro", "SENATRAN"))
        radarList.add(RadarPoint(3L, -19.9810, -44.1255, 80, "Radar Rodovia", "SENATRAN"))
        radarList.add(RadarPoint(4L, -19.9940, -44.1420, 60, "Radar BR-381 / Acesso", "SENATRAN"))
        radarList.add(RadarPoint(5L, -19.9720, -44.1180, 70, "Radar Via Expressa", "SENATRAN"))
        renderRadarsOnMap(fitAllRadars = fitAllRadars)
    }

    private fun saveCustomLocations() {
        val prefs = getSharedPreferences("alerta_radar_prefs", Context.MODE_PRIVATE)
        val arr = JSONArray()
        radarList.filter { it.source == "USUARIO" }.forEach { r ->
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("lat", r.latitude)
                put("lng", r.longitude)
                put("limit", r.speedLimitKmh)
                put("name", r.name)
            })
        }
        prefs.edit().putString("custom_radars", arr.toString()).apply()
    }

    private fun loadSavedCustomLocations() {
        val prefs = getSharedPreferences("alerta_radar_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("custom_radars", null) ?: return
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            radarList.add(
                RadarPoint(
                    id = obj.getLong("id"),
                    latitude = obj.getDouble("lat"),
                    longitude = obj.getDouble("lng"),
                    speedLimitKmh = obj.getInt("limit"),
                    name = obj.getString("name"),
                    source = "USUARIO"
                )
            )
        }
    }

    private fun renderRadarsOnMap(fitAllRadars: Boolean = false) {
        val map = googleMap ?: return
        radarMarkers.forEach { it.remove() }
        radarMarkers.clear()
        radarCircles.forEach { it.remove() }
        radarCircles.clear()

        if (radarList.isEmpty()) return

        val boundsBuilder = LatLngBounds.Builder()
        var hasValidPoint = false

        for (r in radarList) {
            val pos = LatLng(r.latitude, r.longitude)
            boundsBuilder.include(pos)
            hasValidPoint = true

            val circle = map.addCircle(
                CircleOptions()
                    .center(pos)
                    .radius(120.0)
                    .strokeColor(Color.parseColor("#DC2626"))
                    .strokeWidth(4f)
                    .fillColor(Color.argb(45, 220, 38, 38))
                    .zIndex(5f)
            )
            radarCircles.add(circle)

            val marker = map.addMarker(
                MarkerOptions()
                    .position(pos)
                    .title("${r.name} (${if (r.speedLimitKmh > 0) "${r.speedLimitKmh} km/h" else "Aviso"})")
                    .snippet("Fonte: ${r.source}")
                    .icon(createRadarSignBitmapDescriptor(r.speedLimitKmh))
                    .anchor(0.5f, 0.5f)
                    .zIndex(8f)
            )
            if (marker != null) radarMarkers.add(marker)
        }

        if (fitAllRadars && hasValidPoint) {
            lastLocation?.let { boundsBuilder.include(it) }
            try {
                map.animateCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), 140))
            } catch (_: Exception) {
                map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(radarList.first().latitude, radarList.first().longitude), 13f))
            }
        }
    }

    private fun createVehicleBitmapDescriptor(boat: Boolean): BitmapDescriptor {
        val size = 120
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        paint.color = if (boat) Color.parseColor("#38BDF8") else Color.parseColor("#00E676")
        val arrow = Path().apply {
            moveTo(size / 2f, 6f)
            lineTo(size / 2f + 16f, 28f)
            lineTo(size / 2f - 16f, 28f)
            close()
        }
        canvas.drawPath(arrow, paint)

        paint.color = if (boat) Color.parseColor("#0D9488") else Color.parseColor("#0284C7")
        canvas.drawCircle(size / 2f, size / 2f, 38f, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 6f
        paint.color = Color.WHITE
        canvas.drawCircle(size / 2f, size / 2f, 38f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        if (boat) {
            val hull = Path().apply {
                moveTo(size / 2f, 36f)
                lineTo(size / 2f + 18f, 72f)
                lineTo(size / 2f - 18f, 72f)
                close()
            }
            canvas.drawPath(hull, paint)
        } else {
            canvas.drawRect(size / 2f - 14f, size / 2f - 16f, size / 2f + 14f, size / 2f + 18f, paint)
        }

        return BitmapDescriptorFactory.fromBitmap(bmp)
    }

    private fun createRadarSignBitmapDescriptor(limit: Int): BitmapDescriptor {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        paint.color = Color.WHITE
        canvas.drawCircle(size / 2f, size / 2f, 40f, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 9f
        paint.color = Color.parseColor("#DC2626")
        canvas.drawCircle(size / 2f, size / 2f, 40f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#0F172A")
        paint.textSize = 30f
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        val label = if (limit > 0) limit.toString() else "!"
        canvas.drawText(label, size / 2f, size / 2f + 10f, paint)

        return BitmapDescriptorFactory.fromBitmap(bmp)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::locationCallback.isInitialized) {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        }
        tts?.stop()
        tts?.shutdown()
    }
}
