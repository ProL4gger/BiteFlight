package com.example.biteflight.ui.buyer

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.biteflight.MainActivity
import com.example.biteflight.R
import com.example.biteflight.data.CartManager
import com.example.biteflight.data.model.Order
import com.example.biteflight.data.model.OrderItem
import com.example.biteflight.data.model.User
import com.example.biteflight.utils.DeliveryCalculator
import com.example.biteflight.utils.RestaurantGate
import com.google.android.material.appbar.MaterialToolbar
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.MutableData
import com.google.firebase.database.Transaction

class CheckoutActivity : AppCompatActivity() {

    private lateinit var etDeliveryAddress: EditText
    private lateinit var btnConfirmOrder: Button
    private lateinit var tvDeliveryFee: TextView
    private lateinit var tvTotal: TextView

    private var placingOrder = false

    // Loaded from Firebase in loadCoordinatesAndPrice()
    private var restaurantLat = 0.0
    private var restaurantLng = 0.0
    private var buyerLat = 0.0
    private var buyerLng = 0.0
    private var deliveryFee = 0.0
    private var distanceKm = 0.0

    private data class RequestedItem(
        val mealId: String,
        val sellerId: String,
        val quantity: Int,
        val name: String,
        val price: Double
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_checkout)
        BuyerNavigation.attach(this, R.id.buyerCart)

        val toolbar = findViewById<MaterialToolbar>(R.id.topToolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.title = "Checkout"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val cart = CartManager.currentCart
        if (cart == null || cart.items.isEmpty()) {
            showMessage("Your cart is empty")
            finish()
            return
        }

        val tvRestaurant = findViewById<TextView>(R.id.tvCheckoutRestaurant)
        val tvOrderSummary = findViewById<TextView>(R.id.tvOrderSummary)
        tvTotal = findViewById(R.id.tvCheckoutTotal)
        tvDeliveryFee = findViewById(R.id.tvDeliveryFee) // Ensure you have this TextView ID in your activity_checkout.xml layout
        etDeliveryAddress = findViewById(R.id.etDeliveryAddress)
        btnConfirmOrder = findViewById(R.id.btnConfirmOrder)

        tvRestaurant.text = cart.restaurantName

        btnConfirmOrder.isEnabled = false   // enabled once the fee is known
        tvDeliveryFee.text = "Delivery Fee: calculating…"
        loadCoordinatesAndPrice(cart)

        val summary = StringBuilder()
        for (cartItem in cart.items.values) {
            summary.append("${cartItem.meal.name} x${cartItem.quantity}")
            summary.append(" - EGP ${cartItem.meal.price * cartItem.quantity}")
            summary.append("\n")
        }
        tvOrderSummary.text = summary.toString()

        loadBuyerAddress()

        btnConfirmOrder.setOnClickListener {

            if (placingOrder) {
                return@setOnClickListener
            }

            val address = etDeliveryAddress.text.toString().trim()
            if (address.isEmpty()) {
                etDeliveryAddress.error = "Enter delivery address"
                return@setOnClickListener
            }

            if (CartManager.currentCart?.revision != cart.revision) {
                showMessage("Your cart changed. Open checkout again to review it.")
                finish()
                return@setOnClickListener
            }
            val sellerId = cart.restaurantId

            val buyer = FirebaseAuth.getInstance().currentUser
            if (buyer == null) {
                showMessage("You are not logged in")
                return@setOnClickListener
            }

            val requestedItems = cart.items.values.map { cartItem ->
                RequestedItem(
                    mealId = cartItem.meal.id,
                    sellerId = cartItem.meal.sellerId,
                    quantity = cartItem.quantity,
                    name = cartItem.meal.name,
                    price = cartItem.meal.price
                )
            }

            if (requestedItems.isEmpty() ||
                requestedItems.any { it.mealId.isBlank() || it.sellerId != sellerId || it.quantity <= 0 } ||
                requestedItems.map { it.mealId }.distinct().size != requestedItems.size
            ) {
                showMessage("Invalid cart items")
                return@setOnClickListener
            }

            placingOrder = true
            btnConfirmOrder.isEnabled = false

            RestaurantGate.check(sellerId) { error ->
                if (error != null) {
                    finishWithError(error)
                } else {
                    reserveStockAndPlaceOrder(
                        requestedItems = requestedItems,
                        cart = cart,
                        sellerId = sellerId,
                        buyerId = buyer.uid,
                        deliveryAddress = address,
                        deliveryFee = deliveryFee,
                        distanceKm = distanceKm
                    )
                }
            }
        }
    }

    private fun reserveStockAndPlaceOrder(
        requestedItems: List<RequestedItem>,
        cart: CartManager.Cart,
        sellerId: String,
        buyerId: String,
        deliveryAddress: String,
        deliveryFee: Double,
        distanceKm: Double
    ) {
        val database = FirebaseDatabase.getInstance()
        val menuReference = database.getReference("menuItems").child(sellerId)
        val ordersReference = database.getReference("orders").child(sellerId)
        val orderId = ordersReference.push().key

        if (orderId == null) {
            finishWithError("Could not create order")
            return
        }

        val orderItems = requestedItems.map {
            OrderItem(
                mealId = it.mealId,
                name = it.name,
                price = it.price,
                quantity = it.quantity
            )
        }

        val itemsTotal = requestedItems.sumOf { it.price * it.quantity }
        val grandTotal = itemsTotal + deliveryFee

        val order = Order(
            id = orderId,
            buyerId = buyerId,
            sellerId = sellerId,
            restaurantName = cart.restaurantName,
            deliveryAddress = deliveryAddress,
            items = orderItems,
            total = grandTotal,
            status = "PLACED",
            createdAt = System.currentTimeMillis()
        )

        var stockFailure = "Not enough quantity in stock"
        var stockReserved = false

        menuReference.runTransaction(
            object : Transaction.Handler {
                override fun doTransaction(currentData: MutableData): Transaction.Result {
                    stockReserved = false
                    if (currentData.value == null) {
                        stockFailure = "The restaurant menu is unavailable"
                        return Transaction.success(currentData)
                    }
                    val quantities = mutableMapOf<String, Long>()

                    for (item in requestedItems) {
                        val mealData = currentData.child(item.mealId)
                        val storedSellerId = mealData.child("sellerId").value as? String
                        val stock = (mealData.child("stockQuantity").value as? Number)?.toLong() ?: 99L

                        val price = (mealData.child("price").value as? Number)?.toDouble()
                        if (price == null || (!storedSellerId.isNullOrBlank() && storedSellerId != item.sellerId)) {
                            stockFailure = "Item is no longer available"
                            return Transaction.abort()
                        }
                        if (price != item.price) {
                            stockFailure = "The price of ${item.name} changed. Remove it and add it again."
                            return Transaction.abort()
                        }
                        if (stock <= 0L) {
                            stockFailure = "${item.name} is Out of Stock"
                            return Transaction.abort()
                        }
                        if (stock < item.quantity.toLong()) {
                            stockFailure = "Not enough quantity in stock for ${item.name}"
                            return Transaction.abort()
                        }
                        quantities[item.mealId] = stock
                    }

                    for (item in requestedItems) {
                        val existingStock = quantities[item.mealId] ?: return Transaction.abort()
                        currentData.child(item.mealId).child("stockQuantity").value = existingStock - item.quantity.toLong()
                    }

                    stockReserved = true
                    return Transaction.success(currentData)
                }

                override fun onComplete(error: DatabaseError?, committed: Boolean, currentData: DataSnapshot?) {
                    if (error != null) {
                        finishWithError("Could not update stock: ${error.message}")
                        return
                    }
                    if (!committed || !stockReserved) {
                        finishWithError(stockFailure)
                        return
                    }

                    // 1. Save the order in Realtime Database
                    database.reference.updateChildren(mapOf(
                        "orders/$sellerId/$orderId" to order,
                        "buyerOrders/$buyerId/$orderId" to sellerId,
                        "deliveryQueue/$orderId" to mapOf(
                            "sellerId" to sellerId,
                            "buyerId" to buyerId,
                            "pickupLat" to restaurantLat,
                            "pickupLng" to restaurantLng,
                            "createdAt" to com.google.firebase.database.ServerValue.TIMESTAMP
                        )
                    ))
                        .addOnSuccessListener {
                            if (FirebaseAuth.getInstance().currentUser?.uid != buyerId) return@addOnSuccessListener
                            CartManager.clearCart(cart) { result ->
                                placingOrder = false
                                if (!isFinishing && !isDestroyed) {
                                    showMessage(when (result) {
                                        CartManager.Result.SUCCESS -> "Order placed successfully!"
                                        CartManager.Result.CHANGED -> "Order placed. Your cart has newer changes."
                                        else -> "Order placed. Could not clear the cart."
                                    })
                                    val intent = Intent(this@CheckoutActivity, MainActivity::class.java).apply {
                                        putExtra("targetTab", 2)
                                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    }
                                    startActivity(intent)
                                    finish()
                                }
                            }
                        }
                        .addOnFailureListener { saveError ->
                            restoreStock(menuReference, requestedItems) { restored ->
                                val message = if (restored) {
                                    "Order failed: ${saveError.message}"
                                } else {
                                    "Order save failed and stock recovery needs administrator review"
                                }
                                finishWithError(message)
                            }
                        }
                }
            },
            false
        )
    }

    private fun restoreStock(
        menuReference: DatabaseReference,
        requestedItems: List<RequestedItem>,
        onComplete: (Boolean) -> Unit
    ) {
        menuReference.runTransaction(
            object : Transaction.Handler {
                override fun doTransaction(currentData: MutableData): Transaction.Result {
                    for (item in requestedItems) {
                        val mealData = currentData.child(item.mealId)
                        val currentStock = (mealData.child("stockQuantity").value as? Number)?.toLong() ?: return Transaction.abort()
                        val currentSellerId = mealData.child("sellerId").value as? String

                        if (currentSellerId != item.sellerId) {
                            return Transaction.abort()
                        }
                    }

                    for (item in requestedItems) {
                        val mealData = currentData.child(item.mealId)
                        val currentStock = (mealData.child("stockQuantity").value as Number).toLong()
                        mealData.child("stockQuantity").value = currentStock + item.quantity.toLong()
                    }

                    return Transaction.success(currentData)
                }

                override fun onComplete(error: DatabaseError?, committed: Boolean, currentData: DataSnapshot?) {
                    onComplete(error == null && committed)
                }
            },
            false
        )
    }

    /** Loads the restaurant's and buyer's saved coordinates, then computes the delivery fee. */
    private fun loadCoordinatesAndPrice(cart: CartManager.Cart) {
        val buyerUid = FirebaseAuth.getInstance().currentUser?.uid
        val sellerId = cart.restaurantId
        if (buyerUid == null || sellerId.isNullOrBlank()) {
            tvDeliveryFee.text = "Could not determine delivery locations"
            return
        }
        val database = FirebaseDatabase.getInstance()

        database.getReference("restaurants").child(sellerId).get().addOnSuccessListener { sellerSnap ->
            database.getReference("users/buyers").child(buyerUid).get().addOnSuccessListener { buyerSnap ->
                if (isFinishing || isDestroyed) return@addOnSuccessListener

                val seller = sellerSnap.getValue(User::class.java)
                val buyer = buyerSnap.getValue(User::class.java)
                restaurantLat = seller?.lat ?: 0.0
                restaurantLng = seller?.lng ?: 0.0
                buyerLat = buyer?.deliveryAddressDetails?.lat ?: 0.0
                buyerLng = buyer?.deliveryAddressDetails?.lng ?: 0.0

                if (restaurantLat == 0.0 && restaurantLng == 0.0) {
                    tvDeliveryFee.text = "This restaurant hasn't set its location yet"
                    return@addOnSuccessListener
                }
                if (buyerLat == 0.0 && buyerLng == 0.0) {
                    tvDeliveryFee.text = "Set your delivery location in your Profile to see the fee"
                    return@addOnSuccessListener
                }

                val straightKm = DeliveryCalculator.calculateDistanceKm(
                    restaurantLat, restaurantLng, buyerLat, buyerLng
                )
                distanceKm = DeliveryCalculator.roadDistanceKm(straightKm)

                if (!DeliveryCalculator.isInRange(distanceKm)) {
                    tvDeliveryFee.text = "Sorry, this restaurant is too far (${String.format("%.1f", distanceKm)} km)"
                    return@addOnSuccessListener
                }

                deliveryFee = DeliveryCalculator.calculateFee(distanceKm)
                val itemsTotal = cart.total
                tvDeliveryFee.text = "Delivery Fee: EGP $deliveryFee (${String.format("%.1f", distanceKm)} km)"
                tvTotal.text = "Total: EGP ${itemsTotal + deliveryFee} (Items: $itemsTotal + Delivery: $deliveryFee)"
                btnConfirmOrder.isEnabled = true
            }.addOnFailureListener {
                tvDeliveryFee.text = "Could not load your location"
            }
        }.addOnFailureListener {
            tvDeliveryFee.text = "Could not load restaurant location"
        }
    }

    private fun loadBuyerAddress() {
        val user = FirebaseAuth.getInstance().currentUser ?: return
        FirebaseDatabase.getInstance()
            .getReference("users/buyers")
            .child(user.uid)
            .child("address")
            .get()
            .addOnSuccessListener { snapshot ->
                val address = snapshot.getValue(String::class.java)
                if (!address.isNullOrEmpty()) {
                    etDeliveryAddress.setText(address)
                }
            }
    }

    private fun finishWithError(message: String) {
        placingOrder = false
        if (!isFinishing && !isDestroyed) {
            btnConfirmOrder.isEnabled = true
            showMessage(message)
        }
    }

    private fun showMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (placingOrder) {
            showMessage("Order is being processed")
            return true
        }
        finish()
        return true
    }
}
