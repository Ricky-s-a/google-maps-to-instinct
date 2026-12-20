package com.ricky.mapsinstinct

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Bundle
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var status: TextView
    private val sender: GarminRouteSender = StubGarminRouteSender()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 18f; setPadding(48, 48, 48, 48) }
        setContentView(status)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val shared = intent?.getStringExtra(Intent.EXTRA_TEXT)
        if (shared.isNullOrBlank()) {
            status.text = "Share a destination from Google Maps to this app."
            return
        }
        status.text = "Resolving destination..."
        thread {
            try {
                val destination = resolveDestination(shared)
                    ?: error("No coordinates found in shared text")
                val origin = currentLocation() ?: error("Current location unavailable")
                val route = OsrmRouter().fetchRoute(origin, destination)
                val simplified = PolylineSimplifier.simplify(route.points)
                runOnUiThread { sender.send(route, simplified) { status.text = it } }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Error: ${e.message}" }
            }
        }
    }

    private fun resolveDestination(shared: String): GeoPoint? {
        DestinationExtractor.extract(shared)?.let { return it }
        val shortLink = DestinationExtractor.findShortLink(shared) ?: return null
        // Follow the redirect manually; the resolved URL carries coordinates.
        val conn = URL(shortLink).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            val location = conn.getHeaderField("Location") ?: return null
            return DestinationExtractor.extract(location)
        } finally {
            conn.disconnect()
        }
    }

    private fun currentLocation(): GeoPoint? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
            return null
        }
        val manager = getSystemService(LocationManager::class.java)
        val location = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            ?: return null
        return GeoPoint(location.latitude, location.longitude)
    }
}
