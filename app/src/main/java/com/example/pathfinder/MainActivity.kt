
package com.example.pathfinder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.util.LruCache
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doOnTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.*
import com.google.android.gms.maps.*
import com.google.android.gms.maps.model.*
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URL
import java.util.*
import java.util.concurrent.TimeUnit

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URLEncoder

private data class OSMPlace(
    val name: String,
    val latitude: Double,
    val longitude: Double
)

internal class NoFilterArrayAdapter<T>(
    context: android.content.Context,
    resource: Int,
    private val items: List<T>
) : ArrayAdapter<T>(context, resource, items) {

    private val noFilter = object : android.widget.Filter() {
        override fun performFiltering(constraint: CharSequence?): FilterResults {
            val results = FilterResults()
            results.values = items
            results.count = items.size
            return results
        }

        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            notifyDataSetChanged()
        }
    }

    override fun getFilter(): android.widget.Filter {
        return noFilter
    }
}

class MainActivity : AppCompatActivity(), OnMapReadyCallback {

    private lateinit var mapView: MapView
    private lateinit var googleMap: GoogleMap
    private lateinit var tts: TextToSpeech
    private lateinit var txtDestination: MaterialAutoCompleteTextView
    private lateinit var graphHopperService: GraphHopperService

    private var destinationMarker: Marker? = null
    private var youMarker: Marker? = null
    private var currentPolyline: Polyline? = null
    private var destinationLatLng: LatLng? = null
    private var currentLocation: LatLng? = null
    private var hasCenteredMap = false
    private var autocompleteJob: Job? = null
    private var autocompleteResults = emptyList<OSMPlace>()
    private var isSelectingDestination = false
    private var isFindingLandmarks = false

    private val db by lazy {
        FirebaseDatabase.getInstance(
            "https://pathfinder-bdc3e-default-rtdb.asia-southeast1.firebasedatabase.app"
        ).reference
    }
    private var circleCode: String? = null
    private val companionData = mutableMapOf<String, CompanionUser>()
    private val companionMarkers = mutableMapOf<String, Marker>()
    private val memberListeners = mutableMapOf<String, ValueEventListener>()
    private var membersListener: ValueEventListener? = null
    private lateinit var btnCompanion: Button

    companion object {
        private const val LOCATION_PERMISSION_REQUEST = 1000
        private const val ONLINE_THRESHOLD_MS = 5 * 60 * 1000L

        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
        }

        private val searchCache = LruCache<String, List<OSMPlace>>(50)
    }

    // ═════════ Lifecycle ══════════════════════════════════════════════════

    override fun onCreate(savedInstanceState: Bundle?) {
        val isDark = getSharedPreferences("pathfinder_prefs", MODE_PRIVATE).getBoolean("dark_mode", false)
        AppCompatDelegate.setDefaultNightMode(
            if (isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )

        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        graphHopperService = GraphHopperService(getString(R.string.graph_api_key))

        mapView = findViewById(R.id.mapView)
        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync(this)

        txtDestination = findViewById(R.id.txtDestination)
        setupDestinationAutocomplete()

        val btnClearSearch = findViewById<ImageButton>(R.id.btnClearSearch)
        txtDestination.doOnTextChanged { text, _, _, _ ->
            btnClearSearch.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        btnClearSearch.setOnClickListener {
            txtDestination.text?.clear()
            destinationLatLng = null
            destinationMarker?.remove()
            destinationMarker = null
            currentPolyline?.remove()
            currentPolyline = null
        }

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale.US
                tts.setSpeechRate(0.9f)
            }
        }

        val bottomSheet = findViewById<LinearLayout>(R.id.bottomSheet)
        BottomSheetBehavior.from(bottomSheet).apply {
            state = BottomSheetBehavior.STATE_COLLAPSED
            isDraggable = true
            isFitToContents = true
            isHideable = false
        }

        ViewCompat.setOnApplyWindowInsetsListener(bottomSheet) { view, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                navBar.bottom + resources.getDimensionPixelSize(R.dimen.bottom_sheet_padding)
            )
            insets
        }

        btnCompanion = findViewById(R.id.btnCompanion)

        val btnThemeToggle = findViewById<ImageButton>(R.id.btnThemeToggle)
        updateThemeToggleIcon()
        btnThemeToggle.setOnClickListener {
            toggleDarkMode()
        }

        findViewById<Button>(R.id.btnWhereAmI).setOnClickListener {
            val current = currentLocation ?: run {
                Toast.makeText(
                    this,
                    "Waiting for your location...",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            if (isFindingLandmarks) return@setOnClickListener
            isFindingLandmarks = true

            googleMap.animateCamera(
                CameraUpdateFactory.newLatLngZoom(current, 17f)
            )

            youMarker?.remove()
            youMarker = googleMap.addMarker(
                MarkerOptions().position(current).title("You")
            )

            // Show the bottom sheet immediately.
            val locationSheet = showLandmarksBottomSheetProgressive(this)

            // Initial information while requests are running.
            locationSheet.updateStreetName("Your current location")
            locationSheet.updateLandmarks(
                listOf("Searching nearby landmarks...")
            )

            lifecycleScope.launch {
                try {
                    // Fetch the street name.
                    val streetName = withContext(Dispatchers.IO) {
                        fetchStreetName(current)
                    }

                    // Update the bottom sheet as soon as the street name is available.
                    locationSheet.updateStreetName(streetName)

                    // Fetch nearby landmarks with one retry for temporary server errors.
                    val landmarks = try {
                        fetchNearbyLandmarksWithRetry(current)
                    } catch (e: Exception) {
                        e.printStackTrace()
                        emptyList()
                    }

                    val landmarkNames = ArrayList<String>()

                    landmarks.forEach { place ->
                        val position = LatLng(
                            place.latitude,
                            place.longitude
                        )

                        val distance = FloatArray(1)

                        Location.distanceBetween(
                            current.latitude,
                            current.longitude,
                            place.latitude,
                            place.longitude,
                            distance
                        )

                        googleMap.addMarker(
                            MarkerOptions()
                                .position(position)
                                .title(place.name)
                                .icon(
                                    BitmapDescriptorFactory.defaultMarker(
                                        BitmapDescriptorFactory.HUE_AZURE
                                    )
                                )
                        )

                        landmarkNames.add(
                            "${distance[0].toInt()} m — ${place.name}"
                        )
                    }

                    // Update the bottom sheet when landmarks finish loading.
                    if (landmarkNames.isNotEmpty()) {
                        locationSheet.updateLandmarks(landmarkNames)

                        // Preserve the original voice announcement.
                        if (::tts.isInitialized) {
                            val speechText = landmarkNames.joinToString(
                                ", ",
                                prefix = "You are on $streetName. Nearby landmarks are "
                            )

                            tts.speak(
                                speechText,
                                TextToSpeech.QUEUE_FLUSH,
                                null,
                                "LANDMARKS"
                            )
                        }
                    } else {
                        locationSheet.updateLandmarks(
                            listOf(
                                "Nearby landmarks are temporarily unavailable. Please try again later."
                            )
                        )
                    }

                } catch (e: Exception) {
                    e.printStackTrace()

                    locationSheet.updateLandmarks(
                        listOf("Unable to find landmarks: ${e.message}")
                    )

                } finally {
                    isFindingLandmarks = false
                }
            }
        }

        findViewById<Button>(R.id.btnSOS).setOnClickListener {
            startActivity(Intent(this, SosActivity::class.java))
        }

        btnCompanion.setOnClickListener {
            val code = circleCode
            if (code.isNullOrEmpty()) createCircle()
            else showCircleDialog(code)
        }

        findViewById<Button>(R.id.btnLogout).setOnClickListener {
            FirebaseAuth.getInstance().signOut()
            startActivity(Intent(this, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
            finish()
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            val dest = destinationLatLng ?: run {
                Toast.makeText(
                    this,
                    "Please select a destination first.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            startActivity(Intent(this, NavigationActivity::class.java).apply {
                putExtra("dest_lat", dest.latitude)
                putExtra("dest_lng", dest.longitude)
            })
        }
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        loadCircleAndListen()
    }

    override fun onPause() {
        super.onPause()
        mapView.onPause()
        detachAllListeners()
    }

    override fun onDestroy() {
        detachAllListeners()
        mapView.onDestroy()
        if (::tts.isInitialized) tts.shutdown()
        super.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    // ═════════ Map ════════════════════════════════════════════════════════

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_PERMISSION_REQUEST &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            if (::googleMap.isInitialized &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                googleMap.isMyLocationEnabled = true
            }
            startService(Intent(this, LocationSharingService::class.java))
        }
    }

    private fun fetchStreetName(current: LatLng): String {
        val url = URL(
            "https://nominatim.openstreetmap.org/reverse" +
                    "?lat=${current.latitude}" +
                    "&lon=${current.longitude}" +
                    "&format=jsonv2"
        )

        val connection = url.openConnection() as HttpURLConnection

        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty(
                "User-Agent",
                "PathfinderAndroid/1.0"
            )

            val responseCode = connection.responseCode

            if (responseCode != HttpURLConnection.HTTP_OK) {
                val errorBody = connection.errorStream?.bufferedReader()?.use {
                    it.readText()
                }

                throw Exception("HTTP $responseCode: ${errorBody ?: "No details"}")
            }

            val response = connection.inputStream.bufferedReader().use {
                it.readText()
            }

            val json = JSONObject(response)
            val address = json.optJSONObject("address")

            return address?.optString("road")?.takeIf { it.isNotBlank() }
                ?: address?.optString("pedestrian")?.takeIf { it.isNotBlank() }
                ?: address?.optString("footway")?.takeIf { it.isNotBlank() }
                ?: json.optString("display_name", "your current location")

        } finally {
            connection.disconnect()
        }
    }

    private fun fetchNearbyLandmarks(current: LatLng): List<OSMPlace> {
        val lat = current.latitude
        val lon = current.longitude

        // Search immediate 200m radius first (places actually near user)
        val query = """
            [out:json][timeout:5];
            (
              node(around:200,$lat,$lon)["name"]["amenity"];
              node(around:200,$lat,$lon)["name"]["shop"];
              node(around:200,$lat,$lon)["name"]["tourism"];
              node(around:200,$lat,$lon)["name"]["historic"];
              node(around:200,$lat,$lon)["name"]["leisure"];
              way(around:200,$lat,$lon)["name"]["amenity"];
              way(around:200,$lat,$lon)["name"]["shop"];
              way(around:200,$lat,$lon)["name"]["tourism"];
              node(around:200,$lat,$lon)["name"];
            );
            out center 15;
        """.trimIndent()

        val endpoints = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://lz4.overpass-api.de/api/interpreter"
        )

        for (endpoint in endpoints) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(endpoint)
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.setRequestProperty("User-Agent", "PathfinderAndroid/1.0")
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")

                val requestBody = "data=" + URLEncoder.encode(query, "UTF-8")
                connection.outputStream.use {
                    it.write(requestBody.toByteArray(Charsets.UTF_8))
                }

                if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    val elements = JSONObject(response).optJSONArray("elements") ?: JSONArray()
                    val places = mutableListOf<OSMPlace>()

                    for (i in 0 until elements.length()) {
                        val item = elements.getJSONObject(i)
                        val tags = item.optJSONObject("tags") ?: continue
                        val name = tags.optString("name").takeIf { it.isNotBlank() } ?: continue

                        if (name.equals("point of interest", ignoreCase = true)) continue

                        val pLat = if (item.has("lat")) item.getDouble("lat") else item.optJSONObject("center")?.optDouble("lat") ?: 0.0
                        val pLon = if (item.has("lon")) item.getDouble("lon") else item.optJSONObject("center")?.optDouble("lon") ?: 0.0

                        if (pLat != 0.0 && pLon != 0.0) {
                            val distance = FloatArray(1)
                            Location.distanceBetween(lat, lon, pLat, pLon, distance)
                            // Strict cutoff: only keep places within 300m max
                            if (distance[0] <= 300f) {
                                places.add(OSMPlace(name, pLat, pLon))
                            }
                        }
                    }

                    if (places.isNotEmpty()) {
                        return places
                            .distinctBy { it.name }
                            .sortedBy { place ->
                                val distance = FloatArray(1)
                                Location.distanceBetween(lat, lon, place.latitude, place.longitude, distance)
                                distance[0]
                            }
                            .take(5)
                    }
                }
            } catch (e: Exception) {
                // Try next endpoint
            } finally {
                connection?.disconnect()
            }
        }

        // Nominatim Bounded Viewbox Search fallback (within ~500m of user)
        var connection: HttpURLConnection? = null
        try {
            val viewboxDelta = 0.005 // ~500m bounding box
            val minLon = lon - viewboxDelta
            val maxLon = lon + viewboxDelta
            val minLat = lat - viewboxDelta
            val maxLat = lat + viewboxDelta

            val categories = listOf("restaurant", "fast_food", "cafe", "store", "bank", "school", "park", "pharmacy")
            val places = mutableListOf<OSMPlace>()

            for (cat in categories) {
                val nominatimUrl = "https://nominatim.openstreetmap.org/search" +
                        "?format=jsonv2&limit=5&bounded=1" +
                        "&viewbox=$minLon,$maxLat,$maxLon,$minLat" +
                        "&q=$cat"

                try {
                    val url = URL(nominatimUrl)
                    val conn = url.openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 3000
                    conn.readTimeout = 3000
                    conn.setRequestProperty("User-Agent", "PathfinderAndroid/1.0")

                    if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                        val response = conn.inputStream.bufferedReader().use { it.readText() }
                        val jsonArray = JSONArray(response)

                        for (i in 0 until jsonArray.length()) {
                            val item = jsonArray.getJSONObject(i)
                            val name = item.optString("name").takeIf { it.isNotBlank() }
                                ?: item.optString("display_name").split(",").firstOrNull()?.trim()
                                ?: continue

                            if (name.equals("point of interest", ignoreCase = true)) continue

                            val pLat = item.optDouble("lat", 0.0)
                            val pLon = item.optDouble("lon", 0.0)

                            if (pLat != 0.0 && pLon != 0.0) {
                                val distance = FloatArray(1)
                                Location.distanceBetween(lat, lon, pLat, pLon, distance)
                                if (distance[0] <= 1000f) {
                                    places.add(OSMPlace(name, pLat, pLon))
                                }
                            }
                        }
                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    // Try next category
                }

                if (places.size >= 5) break
            }

            if (places.isNotEmpty()) {
                return places
                    .distinctBy { it.name }
                    .sortedBy { place ->
                        val distance = FloatArray(1)
                        Location.distanceBetween(lat, lon, place.latitude, place.longitude, distance)
                        distance[0]
                    }
                    .take(5)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            connection?.disconnect()
        }

        return emptyList()
    }

    // Retry the landmark request once if Overpass returns a temporary server error.
    private suspend fun fetchNearbyLandmarksWithRetry(
        current: LatLng
    ): List<OSMPlace> {
        return try {
            withContext(Dispatchers.IO) {
                fetchNearbyLandmarks(current)
            }
        } catch (e: Exception) {
            val isTemporaryServerError =
                e.message?.contains("502") == true ||
                        e.message?.contains("503") == true ||
                        e.message?.contains("504") == true

            if (!isTemporaryServerError) {
                throw e
            }

            // Wait 2 seconds before retrying.
            delay(2000)

            // Retry the original request once.
            withContext(Dispatchers.IO) {
                fetchNearbyLandmarks(current)
            }
        }
    }

    private fun isDarkModeActive(): Boolean {
        val prefs = getSharedPreferences("pathfinder_prefs", MODE_PRIVATE)
        return prefs.getBoolean("dark_mode", false)
    }

    private fun updateThemeToggleIcon() {
        val btnThemeToggle = findViewById<ImageButton>(R.id.btnThemeToggle) ?: return
        if (isDarkModeActive()) {
            btnThemeToggle.setImageResource(R.drawable.ic_light_mode)
        } else {
            btnThemeToggle.setImageResource(R.drawable.ic_dark_mode)
        }
    }

    private fun toggleDarkMode() {
        val newMode = !isDarkModeActive()
        getSharedPreferences("pathfinder_prefs", MODE_PRIVATE)
            .edit()
            .putBoolean("dark_mode", newMode)
            .apply()

        val mode = if (newMode) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    private fun updateMapStyle() {
        if (!::googleMap.isInitialized) return
        if (isDarkModeActive()) {
            try {
                googleMap.setMapStyle(
                    MapStyleOptions.loadRawResourceStyle(this, R.raw.map_style_dark)
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        } else {
            googleMap.setMapStyle(null)
        }
    }

    override fun onMapReady(map: GoogleMap) {
        googleMap = map
        updateMapStyle()

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            googleMap.isMyLocationEnabled = true
            startService(Intent(this, LocationSharingService::class.java))

            val fusedClient = LocationServices.getFusedLocationProviderClient(this)
            val locationRequest = LocationRequest.Builder(
                Priority.PRIORITY_HIGH_ACCURACY,
                10_000L
            )
                .setMinUpdateIntervalMillis(5_000L)
                .setMinUpdateDistanceMeters(5f)
                .build()

            fusedClient.requestLocationUpdates(
                locationRequest,
                object : LocationCallback() {
                    override fun onLocationResult(result: LocationResult) {
                        val loc = result.lastLocation ?: return

                        // Ignore inaccurate fixes — cell tower / WiFi positions can be 100m+ off.
                        if (loc.hasAccuracy() && loc.accuracy > 50f) return

                        val latLng = LatLng(loc.latitude, loc.longitude)
                        currentLocation = latLng

                        if (!hasCenteredMap) {
                            googleMap.moveCamera(
                                CameraUpdateFactory.newLatLngZoom(latLng, 17f)
                            )
                            hasCenteredMap = true
                            youMarker?.remove()
                            youMarker = googleMap.addMarker(
                                MarkerOptions().position(latLng).title("You")
                            )
                        }
                    }
                },
                Looper.getMainLooper()
            )
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                LOCATION_PERMISSION_REQUEST
            )
        }
    }

    // ═════════ Route preview ══════════════════════════════════════════════

    private fun drawRoute(origin: LatLng, destination: LatLng) {
        lifecycleScope.launch(Dispatchers.IO) {
            val route = graphHopperService.getRoute(
                origin.latitude,
                origin.longitude,
                destination.latitude,
                destination.longitude
            )
            withContext(Dispatchers.Main) {
                if (route != null && route.points.isNotEmpty()) {
                    currentPolyline?.remove()
                    currentPolyline = googleMap.addPolyline(
                        PolylineOptions()
                            .addAll(route.points)
                            .color(Color.BLUE)
                            .width(10f)
                    )
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Route not found",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    // ═════════ Circle ═════════════════════════════════════════════════════

    private fun loadCircleAndListen() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        db.child("users").child(uid).child("circleCode")
            .addListenerForSingleValueEvent(object : ValueEventListener {
                override fun onDataChange(snap: DataSnapshot) {
                    val code = snap.getValue(String::class.java)
                    if (!code.isNullOrEmpty()) {
                        circleCode = code
                        listenToCircleMembers(code)
                    }
                    updateCompanionButton()
                }

                override fun onCancelled(error: DatabaseError) {}
            })
    }

    private fun createCircle() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val code = generateCircleCode()

        db.child("circles").child(code).updateChildren(
            mapOf("createdBy" to uid, "members/$uid" to true)
        ).addOnSuccessListener {
            db.child("users").child(uid).child("circleCode").setValue(code)
                .addOnSuccessListener {
                    circleCode = code
                    listenToCircleMembers(code)
                    updateCompanionButton()
                    showCircleDialog(code)
                }
                .addOnFailureListener { e ->
                    Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
        }.addOnFailureListener { e ->
            Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun leaveCircle() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val code = circleCode ?: return

        detachAllListeners()
        db.child("circles").child(code).child("members").child(uid).removeValue()
        db.child("users").child(uid).child("circleCode").setValue("")

        circleCode = null
        companionData.clear()
        companionMarkers.values.forEach { it.remove() }
        companionMarkers.clear()
        updateCompanionButton()

        Toast.makeText(this, "Left circle", Toast.LENGTH_SHORT).show()
    }

    private fun updateCompanionButton() {
        val code = circleCode
        if (code.isNullOrEmpty()) {
            btnCompanion.text = "Companion"
            return
        }

        val onlineCount = companionData.values.count { isOnline(it) }
        val total = companionData.size

        btnCompanion.text = if (total == 0) "Companion (0)"
        else "Companion ($onlineCount/$total)"
    }

    private fun isOnline(user: CompanionUser): Boolean {
        // lastUpdated == 0 means they just joined and haven't sent location yet.
        // Treat as online (pending) so they don't show as offline immediately.
        if (user.location.lastUpdated == 0L) return true
        return (System.currentTimeMillis() - user.location.lastUpdated) < ONLINE_THRESHOLD_MS
    }

    private fun showCircleDialog(code: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 16)
        }

        container.addView(TextView(this).apply {
            text = code
            textSize = 38f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0073E6"))
            typeface = android.graphics.Typeface.MONOSPACE
            letterSpacing = 0.3f
            setPadding(0, 0, 0, 24)
        })

        container.addView(TextView(this).apply {
            text = "Circle members"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#888888"))
            setPadding(0, 0, 0, 16)
        })

        fun addRow(name: String, dotColor: String, statusTxt: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 8, 0, 8)
            }

            row.addView(TextView(this).apply {
                text = "●"
                textSize = 14f
                setTextColor(Color.parseColor(dotColor))
                setPadding(0, 0, 16, 0)
            })

            row.addView(TextView(this).apply {
                text = name
                textSize = 16f
                setTextColor(Color.BLACK)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            })

            row.addView(TextView(this).apply {
                text = statusTxt
                textSize = 13f
                setTextColor(Color.parseColor(dotColor))
            })

            container.addView(row)
        }

        if (uid != null) {
            db.child("users").child(uid)
                .addListenerForSingleValueEvent(object : ValueEventListener {
                    override fun onDataChange(snap: DataSnapshot) {
                        val self = snap.getValue(CompanionUser::class.java)

                        if (self != null) {
                            // Navigator is always online — they just opened this dialog.
                            addRow(
                                name = self.name,
                                dotColor = "#0073E6",
                                statusTxt = "You · Online"
                            )
                        }

                        if (companionData.isEmpty()) {
                            container.addView(TextView(this@MainActivity).apply {
                                text = "No companions have joined yet"
                                textSize = 13f
                                gravity = Gravity.CENTER
                                setTextColor(Color.parseColor("#AAAAAA"))
                                setPadding(0, 8, 0, 0)
                            })
                        } else {
                            companionData.values.forEach { user ->
                                val online = isOnline(user)
                                val pending = user.location.lastUpdated == 0L

                                addRow(
                                    name = user.name.ifBlank { "Companion" },
                                    dotColor = when {
                                        pending -> "#F59E0B"
                                        online -> "#4CAF50"
                                        else -> "#AAAAAA"
                                    },
                                    statusTxt = when {
                                        pending -> "Joining…"
                                        online -> "Online"
                                        else -> "Offline"
                                    }
                                )
                            }
                        }
                    }

                    override fun onCancelled(error: DatabaseError) {}
                })
        }

        AlertDialog.Builder(this)
            .setTitle("Your Circle")
            .setView(container)
            .setPositiveButton("Share Code") { _, _ ->
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "Join my Pathfinder circle! Code: $code")
                }
                startActivity(Intent.createChooser(intent, "Share circle code"))
            }
            .setNegativeButton("Leave Circle") { _, _ -> leaveCircle() }
            .setNeutralButton("Close", null)
            .show()
    }

    // ═════════ Real-time tracking ═════════════════════════════════════════

    private fun listenToCircleMembers(code: String) {
        val currentUid = FirebaseAuth.getInstance().currentUser?.uid ?: return

        val listener = object : ValueEventListener {
            override fun onDataChange(snap: DataSnapshot) {
                val activeUids = snap.children.mapNotNull { it.key }.toSet()

                (memberListeners.keys - activeUids).forEach { uid ->
                    memberListeners.remove(uid)?.let { l ->
                        db.child("users").child(uid).removeEventListener(l)
                    }
                    companionMarkers.remove(uid)?.remove()
                    companionData.remove(uid)
                }

                activeUids.forEach { uid ->
                    if (uid != currentUid && uid !in memberListeners) {
                        listenToMemberLocation(uid)
                    }
                }

                updateCompanionButton()
            }

            override fun onCancelled(error: DatabaseError) {}
        }

        membersListener = listener
        db.child("circles").child(code).child("members").addValueEventListener(listener)
    }

    private fun listenToMemberLocation(uid: String) {
        val listener = object : ValueEventListener {
            override fun onDataChange(snap: DataSnapshot) {
                val user = snap.getValue(CompanionUser::class.java) ?: return
                companionData[uid] = user

                if (::googleMap.isInitialized && user.location.lat != 0.0) {
                    val pos = LatLng(user.location.lat, user.location.lng)
                    val title = "👥 ${user.name}"
                    val snippet = "🔋 ${user.location.battery}%"
                    val existing = companionMarkers[uid]

                    if (existing != null) {
                        existing.position = pos
                        existing.title = title
                        existing.snippet = snippet
                    } else {
                        val marker = googleMap.addMarker(
                            MarkerOptions()
                                .position(pos)
                                .title(title)
                                .snippet(snippet)
                                .icon(
                                    BitmapDescriptorFactory.defaultMarker(
                                        BitmapDescriptorFactory.HUE_VIOLET
                                    )
                                )
                        )
                        if (marker != null) companionMarkers[uid] = marker
                    }
                }

                updateCompanionButton()
            }

            override fun onCancelled(error: DatabaseError) {}
        }

        memberListeners[uid] = listener
        db.child("users").child(uid).addValueEventListener(listener)
    }

    private fun detachAllListeners() {
        val code = circleCode

        if (code != null) {
            membersListener?.let {
                db.child("circles").child(code).child("members").removeEventListener(it)
                membersListener = null
            }
        }

        memberListeners.forEach { (uid, l) ->
            db.child("users").child(uid).removeEventListener(l)
        }

        memberListeners.clear()
    }

    private fun generateCircleCode(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return (1..6).map { chars.random() }.joinToString("")
    }

    // ═════════ Autocomplete ═══════════════════════════════════════════════

    private fun formatPlaceDisplayName(item: JSONObject): String {
        val name = item.optString("name").takeIf { it.isNotBlank() }
        val displayName = item.optString("display_name")
        val address = item.optJSONObject("address")

        if (address != null) {
            val houseNumber = address.optString("house_number").takeIf { it.isNotBlank() }
            val road = address.optString("road").takeIf { it.isNotBlank() }
                ?: address.optString("pedestrian").takeIf { it.isNotBlank() }
            val suburb = address.optString("suburb").takeIf { it.isNotBlank() }
                ?: address.optString("neighbourhood").takeIf { it.isNotBlank() }
                ?: address.optString("quarter").takeIf { it.isNotBlank() }
            val city = address.optString("city").takeIf { it.isNotBlank() }
                ?: address.optString("town").takeIf { it.isNotBlank() }
                ?: address.optString("municipality").takeIf { it.isNotBlank() }

            val mainTitle = name ?: displayName.split(",").firstOrNull()?.trim() ?: "Place"

            val locationParts = listOfNotNull(
                houseNumber?.let { "#$it" },
                road,
                suburb,
                city
            ).filter { it.isNotBlank() }

            val locationSubtitle = locationParts.distinct().joinToString(", ")

            if (locationSubtitle.isNotBlank() && !mainTitle.contains(locationSubtitle, ignoreCase = true)) {
                return "$mainTitle — $locationSubtitle"
            }
            return mainTitle
        }

        val parts = displayName.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (parts.size >= 3) {
            return "${parts[0]} — ${parts[1]}, ${parts[2]}"
        } else if (parts.size == 2) {
            return "${parts[0]} — ${parts[1]}"
        }
        return displayName
    }

    private fun fetchOverpassPOIs(query: String, lat: Double, lon: Double): List<OSMPlace> {
        try {
            val safeQuery = query.replace("[^a-zA-Z0-9 ]".toRegex(), "").trim()
            if (safeQuery.length < 2) return emptyList()

            val overpassQuery = """
                [out:json][timeout:3];
                (
                  node(around:15000,$lat,$lon)["name"~"$safeQuery",i];
                  way(around:15000,$lat,$lon)["name"~"$safeQuery",i];
                );
                out center 10;
            """.trimIndent()

            val endpoints = listOf(
                "https://overpass-api.de/api/interpreter",
                "https://overpass.kumi.systems/api/interpreter"
            )

            for (endpoint in endpoints) {
                try {
                    val formBody = FormBody.Builder()
                        .add("data", overpassQuery)
                        .build()

                    val request = Request.Builder()
                        .url(endpoint)
                        .header("User-Agent", "PathfinderAndroid/1.0")
                        .post(formBody)
                        .build()

                    val places = sharedHttpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val bodyString = response.body?.string() ?: ""
                            val elements = JSONObject(bodyString).optJSONArray("elements") ?: JSONArray()
                            val itemsList = mutableListOf<OSMPlace>()

                            for (i in 0 until elements.length()) {
                                val item = elements.getJSONObject(i)
                                val tags = item.optJSONObject("tags") ?: continue
                                val name = tags.optString("name").takeIf { it.isNotBlank() } ?: continue

                                val pLat = if (item.has("lat")) item.getDouble("lat") else item.optJSONObject("center")?.optDouble("lat") ?: 0.0
                                val pLon = if (item.has("lon")) item.getDouble("lon") else item.optJSONObject("center")?.optDouble("lon") ?: 0.0

                                if (pLat != 0.0 && pLon != 0.0) {
                                    val road = tags.optString("addr:street").takeIf { it.isNotBlank() }
                                    val suburb = tags.optString("addr:suburb").takeIf { it.isNotBlank() }
                                    val city = tags.optString("addr:city").takeIf { it.isNotBlank() }

                                    val locationDetails = listOfNotNull(road, suburb, city).distinct().joinToString(", ")
                                    val formattedName = if (locationDetails.isNotBlank()) "$name — $locationDetails" else name

                                    itemsList.add(OSMPlace(formattedName, pLat, pLon))
                                }
                            }
                            itemsList
                        } else emptyList()
                    }

                    if (places.isNotEmpty()) return places
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Try next endpoint
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return emptyList()
    }

    private fun setupDestinationAutocomplete() {
        txtDestination.doOnTextChanged { text, _, _, _ ->
            if (isSelectingDestination) return@doOnTextChanged

            // Invalidate the previous destination when the user edits the search.
            destinationLatLng = null
            destinationMarker?.remove()
            destinationMarker = null
            currentPolyline?.remove()
            currentPolyline = null

            val query = text.toString().trim()

            if (query.length >= 2) {
                fetchAutocomplete(query)
            } else {
                autocompleteJob?.cancel()
                autocompleteResults = emptyList()

                txtDestination.setAdapter(
                    NoFilterArrayAdapter(this, R.layout.item_autocomplete, emptyList<String>())
                )
                txtDestination.dismissDropDown()
            }
        }

        txtDestination.setOnItemClickListener { _, _, position, _ ->
            autocompleteResults.getOrNull(position)?.let {
                selectAutocomplete(it)
            }
        }

        txtDestination.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                autocompleteResults.firstOrNull()?.let {
                    selectAutocomplete(it)
                }
            }
            true
        }
    }

    private fun fetchAutocomplete(query: String) {
        autocompleteJob?.cancel()

        val cacheKey = query.trim().lowercase()

        // 1. Check in-memory LruCache FIRST (0ms delay!)
        val cached = searchCache.get(cacheKey)
        if (cached != null) {
            autocompleteResults = cached
            txtDestination.setAdapter(
                NoFilterArrayAdapter(
                    this@MainActivity,
                    R.layout.item_autocomplete,
                    cached.map { it.name }
                )
            )
            if (cached.isNotEmpty()) {
                txtDestination.showDropDown()
            }
            return
        }

        // 2. Perform network search with OkHttpClient keep-alive pool
        autocompleteJob = lifecycleScope.launch {
            delay(250)

            try {
                var userLat = 0.0
                var userLon = 0.0

                currentLocation?.let { loc ->
                    userLat = loc.latitude
                    userLon = loc.longitude
                }

                val encodedQuery = withContext(Dispatchers.IO) {
                    URLEncoder.encode(query.trim(), "UTF-8")
                }

                var locationBias = ""
                if (userLat != 0.0 && userLon != 0.0) {
                    val viewbox = "${userLon - 0.5},${userLat + 0.5},${userLon + 0.5},${userLat - 0.5}"
                    locationBias = "&lat=$userLat&lon=$userLon&viewbox=$viewbox"
                }

                // Step 1: Fetch Nominatim addresses and show immediately
                val nominatimPlaces = withContext(Dispatchers.IO) {
                    try {
                        val urlString = "https://nominatim.openstreetmap.org/search" +
                                "?q=$encodedQuery&format=jsonv2&limit=10&addressdetails=1&extratags=1&dedupe=1$locationBias"

                        val request = Request.Builder()
                            .url(urlString)
                            .header("User-Agent", "PathfinderAndroid/1.0")
                            .build()

                        sharedHttpClient.newCall(request).execute().use { response ->
                            if (response.isSuccessful) {
                                val bodyString = response.body?.string() ?: ""
                                val jsonArray = JSONArray(bodyString)

                                (0 until jsonArray.length()).mapNotNull { index ->
                                    val item = jsonArray.getJSONObject(index)
                                    val formattedName = formatPlaceDisplayName(item)
                                    val lat = item.optDouble("lat", 0.0)
                                    val lon = item.optDouble("lon", 0.0)

                                    if (lat != 0.0 && lon != 0.0) {
                                        OSMPlace(formattedName, lat, lon)
                                    } else null
                                }
                            } else emptyList()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emptyList()
                    }
                }

                // Show Nominatim places immediately if available!
                if (txtDestination.text.toString().trim().equals(query.trim(), ignoreCase = true)) {
                    if (nominatimPlaces.isNotEmpty()) {
                        autocompleteResults = nominatimPlaces
                        txtDestination.setAdapter(
                            NoFilterArrayAdapter(
                                this@MainActivity,
                                R.layout.item_autocomplete,
                                nominatimPlaces.map { it.name }
                            )
                        )
                        txtDestination.showDropDown()
                    }
                }

                // Step 2: Fetch Overpass POIs and merge
                if (userLat != 0.0 && userLon != 0.0) {
                    val overpassPlaces = withContext(Dispatchers.IO) {
                        fetchOverpassPOIs(query, userLat, userLon)
                    }

                    if (overpassPlaces.isNotEmpty() && txtDestination.text.toString().trim().equals(query.trim(), ignoreCase = true)) {
                        val combined = (nominatimPlaces + overpassPlaces).distinctBy { it.name }
                        val sorted = combined.sortedBy { place ->
                            val distance = FloatArray(1)
                            Location.distanceBetween(userLat, userLon, place.latitude, place.longitude, distance)
                            distance[0]
                        }

                        searchCache.put(cacheKey, sorted)
                        autocompleteResults = sorted

                        txtDestination.setAdapter(
                            NoFilterArrayAdapter(
                                this@MainActivity,
                                R.layout.item_autocomplete,
                                sorted.map { it.name }
                            )
                        )
                        txtDestination.showDropDown()
                    } else if (nominatimPlaces.isNotEmpty()) {
                        searchCache.put(cacheKey, nominatimPlaces)
                    }
                } else if (nominatimPlaces.isNotEmpty()) {
                    searchCache.put(cacheKey, nominatimPlaces)
                }

            } catch (e: CancellationException) {
                // Ignore coroutine cancellation when user continues typing
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun selectAutocomplete(place: OSMPlace) {
        val name = place.name
        val latLng = LatLng(place.latitude, place.longitude)

        isSelectingDestination = true
        txtDestination.setText(name, false)
        isSelectingDestination = false

        destinationLatLng = latLng

        currentPolyline?.remove()
        currentPolyline = null

        destinationMarker?.remove()
        destinationMarker = googleMap.addMarker(
            MarkerOptions()
                .position(latLng)
                .title(name)
                .icon(
                    BitmapDescriptorFactory.defaultMarker(
                        BitmapDescriptorFactory.HUE_RED
                    )
                )
        )

        currentLocation?.let {
            drawRoute(it, latLng)

            val bounds = LatLngBounds.builder()
                .include(it)
                .include(latLng)
                .build()

            googleMap.animateCamera(
                CameraUpdateFactory.newLatLngBounds(bounds, 150)
            )
        } ?: run {
            googleMap.animateCamera(
                CameraUpdateFactory.newLatLngZoom(latLng, 16f)
            )
        }

        if (::tts.isInitialized) {
            tts.speak(
                "Navigating to $name",
                TextToSpeech.QUEUE_FLUSH,
                null,
                "DESTINATION"
            )
        }
    }
}
