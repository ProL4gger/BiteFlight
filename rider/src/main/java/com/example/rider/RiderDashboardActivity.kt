package com.example.rider

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.biteflight.voice.VoiceCallActivity
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.*

class RiderDashboardActivity : AppCompatActivity() {

    private val auth = FirebaseAuth.getInstance()
    private lateinit var tvStatus: TextView
    private lateinit var tvLocation: TextView
    private lateinit var tvOrder: TextView
    private lateinit var btnOnline: Button
    private lateinit var btnRefresh: Button
    private lateinit var btnLogout: Button
    private var assignmentRef: DatabaseReference? = null
    private var assignmentListener: ValueEventListener? = null
    private var assignmentLoaded = false
    private var isBusy = false
    private var startRequested = false
    private var logoutRequested = false
    private var lastError: String? = null
    private var state = RiderTrackingService.TrackingState()
    private lateinit var btnDeliveryStage: Button
    private var jobRef: DatabaseReference? = null
    private var jobListener: ValueEventListener? = null
    private var currentOrderId: String? = null
    private var currentSellerId: String? = null
    private var handoffLocation: String? = null
    private var deliveries: RiderDeliveryRepository? = null
    private var nextStage: String? = null
    private var updatingStage = false
    private val stages = listOf("ASSIGNED", "WAITING_AT_RESTAURANT", "PICKED_UP", "IN_AREA", "DELIVERED")
    private val authListener = FirebaseAuth.AuthStateListener {
        if (it.currentUser == null && !isFinishing && !isDestroyed) openLogin()
    }

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (logoutRequested || auth.currentUser == null) return@registerForActivityResult
        if (result.values.any { it }) requestNotificationAndStart()
        else {
            startRequested = false
            showMessage("Location permission is required to go online")
            updateUI()
        }
    }
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (logoutRequested || auth.currentUser == null) return@registerForActivityResult
        if (!granted) showMessage("Enable notifications in Settings to see your tracking notification")
        startTracking()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uid = auth.currentUser?.uid
        if (uid == null) {
            openLogin()
            return
        }
        setContentView(R.layout.activity_rider_dashboard)
        findViewById<Button>(R.id.btnCallBuyer).setOnClickListener {
            if (logoutRequested || auth.currentUser?.uid != uid) return@setOnClickListener
            val orderId = currentOrderId
            val sellerId = currentSellerId
            if (orderId.isNullOrBlank() || sellerId.isNullOrBlank()) {
                Toast.makeText(this, "No active order assigned", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            FirebaseDatabase.getInstance().getReference("orders").child(sellerId).child(orderId).child("buyerId").get()
                .addOnSuccessListener { snap ->
                    if (logoutRequested || auth.currentUser?.uid != uid || isFinishing) return@addOnSuccessListener
                    val buyerId = snap.getValue(String::class.java)
                    if (!buyerId.isNullOrBlank()) {
                        VoiceCallActivity.startOrderCall(this, sellerId, orderId, buyerId, "Customer")
                    } else {
                        Toast.makeText(this, "Buyer not found in order", Toast.LENGTH_SHORT).show()
                    }
                }
        }
        findViewById<Button>(R.id.btnCallSeller).setOnClickListener {
            if (logoutRequested || auth.currentUser?.uid != uid) return@setOnClickListener
            val orderId = currentOrderId
            val sellerId = currentSellerId
            if (orderId.isNullOrBlank() || sellerId.isNullOrBlank()) {
                Toast.makeText(this, "No active order assigned", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            VoiceCallActivity.startOrderCall(this, sellerId, orderId, sellerId, "Restaurant")
        }
        tvStatus = findViewById(R.id.tvStatus)
        tvLocation = findViewById(R.id.tvLocation)
        tvOrder = findViewById(R.id.tvOrder)
        btnOnline = findViewById(R.id.btnOnline)
        btnRefresh = findViewById(R.id.btnRefreshLocation)
        btnLogout = findViewById(R.id.btnLogout)
        btnDeliveryStage = findViewById(R.id.btnDeliveryStage)
        deliveries = RiderDeliveryRepository(uid) { message ->
            if (!logoutRequested && !isFinishing && !isDestroyed) showMessage(message)
        }
        btnDeliveryStage.setOnClickListener {
            val orderId = currentOrderId ?: return@setOnClickListener
            val target = nextStage ?: return@setOnClickListener
            if (updatingStage) return@setOnClickListener
            if (target == "DELIVERED") {
                AlertDialog.Builder(this).setTitle("Confirm delivery")
                    .setMessage("Have you handed the order to the customer?")
                    .setPositiveButton("Delivered") { _, _ -> advanceDelivery(orderId, target) }
                    .setNegativeButton("Cancel", null).show()
            } else advanceDelivery(orderId, target)
        }
        btnOnline.setOnClickListener {
            if (state.running) sendCommand(RiderTrackingService.ACTION_STOP) else requestOnline()
        }
        btnRefresh.setOnClickListener { sendCommand(RiderTrackingService.ACTION_REFRESH) }
        btnLogout.setOnClickListener { requestLogout() }
        assignmentRef = FirebaseDatabase.getInstance()
            .getReference("delivery/riders").child(uid)
        assignmentListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (logoutRequested || auth.currentUser?.uid != uid) return
                val orderId = snapshot.child("currentOrderId").getValue(String::class.java)
                currentSellerId = snapshot.child("sellerId").getValue(String::class.java)
                val latitude = snapshot.child("handoffLat").value as? Number
                val longitude = snapshot.child("handoffLng").value as? Number
                handoffLocation = if (latitude != null && longitude != null) "$latitude, $longitude" else null
                assignmentLoaded = true
                isBusy = !orderId.isNullOrBlank()
                tvOrder.text = if (isBusy) "Assigned Order: $orderId" else "No orders assigned yet"
                observeDelivery(orderId?.takeIf { it.isNotBlank() })
                updateUI()
            }
            override fun onCancelled(error: DatabaseError) {
                if (logoutRequested || auth.currentUser?.uid != uid) return
                assignmentLoaded = false
                observeDelivery(null)
                tvOrder.text = "Unable to load assignments: ${error.message}"
                updateUI()
            }
        }
        assignmentRef?.addValueEventListener(assignmentListener!!)
        auth.addAuthStateListener(authListener)
        RiderTrackingService.state.observe(this) { next ->
            if (next.uid != null && next.uid != auth.currentUser?.uid) return@observe
            state = next
            if (next.running || next.error != null) startRequested = false
            if (!logoutRequested && next.error != null && next.error != lastError) {
                showMessage(next.error)
            }
            lastError = next.error
            updateUI()
        }
        updateUI()
    }

    private fun requestOnline() {
        if (!assignmentLoaded || startRequested) return
        startRequested = true
        updateUI()
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) {
            locationPermission.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
            ))
        } else requestNotificationAndStart()
    }

    private fun observeDelivery(orderId: String?) {
        jobListener?.let { jobRef?.removeEventListener(it) }
        currentOrderId = orderId
        nextStage = null
        btnDeliveryStage.visibility = if (orderId == null) View.GONE else View.VISIBLE
        btnDeliveryStage.isEnabled = false
        if (orderId == null) return
        val seller = currentSellerId
        if (seller.isNullOrBlank()) {
            tvOrder.text = "Assignment needs a restaurant ID. Ask the project owner to review it."
            return
        }
        tvOrder.text = "Loading delivery $orderId…"
        jobRef = FirebaseDatabase.getInstance().getReference("orders").child(seller).child(orderId)
        jobListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (logoutRequested || currentOrderId != orderId || auth.currentUser == null) return
                if (!snapshot.exists() || snapshot.child("riderId").value != auth.currentUser?.uid) {
                    tvOrder.text = "Delivery details unavailable"
                    nextStage = null
                } else {
                    fun field(name: String) = snapshot.child(name).getValue(String::class.java).orEmpty()
                    val status = field("status")
                    if (status == "DELIVERED") deliveries?.refresh()
                    val index = stages.indexOf(status)
                    nextStage = stages.getOrNull(index + 1).takeIf { index >= 0 }
                    val items = snapshot.child("items").children.joinToString("\n") {
                        "${it.child("name").value ?: "Item"} × ${it.child("quantity").value ?: ""}"
                    }
                    val pickup = handoffLocation?.let { "Handoff location: $it" }
                        ?: "Pickup: ${field("restaurantName")}"
                    tvOrder.text = "Order #${orderId.takeLast(6).uppercase()}\n" +
                        "Status: ${status.replace('_', ' ')}\n\n" +
                        "$pickup\n\n" +
                        "Deliver to: ${field("deliveryAddress")}\n\n$items\n\n" +
                        "Total: EGP ${snapshot.child("total").value ?: "—"}"
                }
                updateDeliveryButton()
            }
            override fun onCancelled(error: DatabaseError) {
                if (logoutRequested || currentOrderId != orderId || auth.currentUser == null) return
                nextStage = null
                tvOrder.text = "Unable to load delivery: ${error.message}"
                updateDeliveryButton()
            }
        }
        jobRef?.addValueEventListener(jobListener!!)
    }

    private fun updateDeliveryButton() {
        btnDeliveryStage.text = if (updatingStage) "Saving…" else when (nextStage) {
            "WAITING_AT_RESTAURANT" -> "Waiting at Restaurant"
            "PICKED_UP" -> "Confirm Pickup"
            "IN_AREA" -> "Arrived in Customer Area"
            "DELIVERED" -> "Confirm Delivered"
            else -> "No next stage available"
        }
        btnDeliveryStage.isEnabled = !logoutRequested && nextStage != null && !updatingStage &&
            state.running && state.online && state.connected && !state.stopping
    }

    private fun advanceDelivery(orderId: String, target: String) {
        if (logoutRequested || auth.currentUser == null) return
        val repository = deliveries ?: return
        updatingStage = true
        updateDeliveryButton()
        val seller = currentSellerId ?: run {
            updatingStage = false
            updateDeliveryButton()
            return
        }
        repository.advance(seller, orderId, target)
            .addOnCompleteListener(this) { task ->
                updatingStage = false
                if (!logoutRequested && !task.isSuccessful) {
                    showMessage(task.exception?.localizedMessage ?: "Could not save stage")
                }
                updateDeliveryButton()
            }
    }

    private fun requestNotificationAndStart() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else startTracking()
    }

    private fun startTracking() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, RiderTrackingService::class.java)
                .setAction(RiderTrackingService.ACTION_START))
        } catch (error: RuntimeException) {
            startRequested = false
            showMessage("Could not start tracking: ${error.localizedMessage}")
            updateUI()
        }
    }

    private fun sendCommand(action: String) {
        if (!state.running) return
        try {
            startService(Intent(this, RiderTrackingService::class.java).setAction(action))
        } catch (error: RuntimeException) {
            showMessage("Could not update tracking: ${error.localizedMessage}")
        }
    }

    private fun updateUI() {
        if (!::tvStatus.isInitialized) return
        tvStatus.text = when {
            logoutRequested -> "SIGNING OUT"
            startRequested -> "STARTING TRACKING"
            state.running && state.stopping -> "GOING OFFLINE"
            state.running && !state.connected -> "NO CONNECTION"
            state.running && state.online && isBusy -> "BUSY"
            state.running -> state.status
            else -> "OFFLINE"
        }
        if (state.latitude != null && state.longitude != null) {
            tvLocation.text = "Latitude: ${state.latitude}\nLongitude: ${state.longitude}"
        }
        btnOnline.text = if (state.running) "Go Offline" else "Go Online"
        val ready = !logoutRequested && assignmentLoaded && !startRequested && !state.stopping
        btnOnline.isEnabled = ready && (!state.running || state.connected)
        btnLogout.isEnabled = !logoutRequested
        btnRefresh.isEnabled = !logoutRequested && state.running && !state.stopping
        deliveries?.setAvailable(!logoutRequested && state.running && state.online && state.connected && !state.stopping,
            state.latitude, state.longitude)
        updateDeliveryButton()
    }

    private fun requestLogout() {
        if (logoutRequested) return
        logoutRequested = true
        deliveries?.stop()
        updateUI()

        val service = Intent(this, RiderTrackingService::class.java).setAction(RiderTrackingService.ACTION_LOGOUT)
        try {
            startService(service)
        } catch (_: RuntimeException) {
            stopService(service)
            auth.signOut()
        }
    }
    private fun openLogin() {
        startActivity(Intent(this, RiderLoginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }
    private fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
    override fun onStart() {
        super.onStart()
        if (!logoutRequested) deliveries?.start()
        if (::tvStatus.isInitialized) updateUI()
    }
    override fun onStop() {
        deliveries?.stop()
        super.onStop()
    }
    override fun onDestroy() {
        auth.removeAuthStateListener(authListener)
        assignmentListener?.let { assignmentRef?.removeEventListener(it) }
        jobListener?.let { jobRef?.removeEventListener(it) }
        // The foreground service survives dashboard destruction.
        super.onDestroy()
    }
}

