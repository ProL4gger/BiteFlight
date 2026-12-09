package com.example.biteflight.data

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.example.biteflight.data.model.CartItem
import com.example.biteflight.data.model.Meal
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.Exclude
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.MutableData
import com.google.firebase.database.Transaction
import com.google.firebase.database.ValueEventListener
import java.util.UUID

object CartManager {
    data class Cart(
        val restaurantId: String = "",
        val restaurantName: String = "",
        val revision: String = "",
        val items: Map<String, CartItem> = emptyMap()
    ) {
        @get:Exclude
        val total: Double
            get() = items.values.sumOf { it.meal.price * it.quantity }
    }

    data class State(val cart: Cart? = null, val loadFailed: Boolean = false)

    enum class Result {
        SUCCESS, OUT_OF_STOCK, NOT_ENOUGH_STOCK, DIFFERENT_RESTAURANT, CHANGED, UNAVAILABLE
    }

    private val auth = FirebaseAuth.getInstance()
    private val state = MutableLiveData(State())
    val updates: LiveData<State> = state

    private var buyerId: String? = null
    private var reference: DatabaseReference? = null
    private var listener: ValueEventListener? = null

    init {
        auth.addAuthStateListener {
            if (it.currentUser?.uid != buyerId) stop()
        }
    }

    val currentCart: Cart?
        get() = state.value?.cart?.takeIf { buyerId != null && buyerId == auth.currentUser?.uid }

    fun start() {
        val uid = auth.currentUser?.uid ?: return
        if (buyerId == uid && listener != null) return
        stop()
        buyerId = uid
        val cartRef = FirebaseDatabase.getInstance().getReference("buyerCarts").child(uid)
        reference = cartRef
        val observer = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (listener !== this || auth.currentUser?.uid != uid) return
                state.value = State(snapshot.getValue(Cart::class.java) ?: Cart())
            }

            override fun onCancelled(error: DatabaseError) {
                if (listener !== this || auth.currentUser?.uid != uid) return
                listener = null
                state.value = State(loadFailed = true)
            }
        }
        listener = observer
        cartRef.addValueEventListener(observer)
    }

    fun stop() {
        listener?.let { reference?.removeEventListener(it) }
        listener = null
        reference = null
        buyerId = null
        state.value = State()
    }

    fun addItem(
        meal: Meal,
        sellerId: String,
        restaurantName: String,
        replaceRevision: String? = null,
        onResult: (Result) -> Unit
    ) = change(onResult) { cart ->
        when {
            meal.stockQuantity <= 0 -> Result.OUT_OF_STOCK to cart
            replaceRevision != null && replaceRevision != cart.revision -> Result.CHANGED to cart
            replaceRevision == null && cart.items.isNotEmpty() && cart.restaurantId != sellerId ->
                Result.DIFFERENT_RESTAURANT to cart
            else -> {
                val items = if (replaceRevision == null) cart.items else emptyMap()
                val quantity = items[meal.id]?.quantity ?: 0
                if (quantity >= meal.stockQuantity) {
                    Result.NOT_ENOUGH_STOCK to cart
                } else {
                    Result.SUCCESS to Cart(
                        restaurantId = sellerId,
                        restaurantName = restaurantName,
                        items = items + (meal.id to CartItem(meal.copy(sellerId = sellerId), quantity + 1))
                    )
                }
            }
        }
    }

    fun updateQuantity(cart: Cart, mealId: String, delta: Int, onResult: (Result) -> Unit) {
        val cartRef = reference
        val item = cart.items[mealId] ?: return
        if (delta > 0) {
            FirebaseDatabase.getInstance().getReference("menuItems")
                .child(cart.restaurantId).child(mealId).get()
                .addOnSuccessListener { snapshot ->
                    if (reference !== cartRef || currentCart == null) return@addOnSuccessListener
                    val meal = snapshot.getValue(Meal::class.java)
                    if (meal == null || meal.stockQuantity <= 0) {
                        onResult(Result.OUT_OF_STOCK)
                    } else {
                        updateItem(cart, mealId, item.copy(meal = meal.copy(id = mealId, sellerId = cart.restaurantId)),
                            delta, onResult)
                    }
                }
                .addOnFailureListener {
                    if (reference === cartRef && currentCart != null) onResult(Result.UNAVAILABLE)
                }
        } else {
            updateItem(cart, mealId, item, delta, onResult)
        }
    }

    private fun updateItem(
        expected: Cart,
        mealId: String,
        item: CartItem,
        delta: Int,
        onResult: (Result) -> Unit
    ) = change(onResult) { cart ->
        when {
            cart.revision != expected.revision -> Result.CHANGED to cart
            delta > 0 && item.quantity >= item.meal.stockQuantity -> Result.NOT_ENOUGH_STOCK to cart
            else -> {
                val quantity = if (delta == 0) 0 else item.quantity + delta
                val items = if (quantity <= 0) cart.items - mealId
                    else cart.items + (mealId to item.copy(quantity = quantity))
                Result.SUCCESS to if (items.isEmpty()) Cart() else cart.copy(items = items)
            }
        }
    }

    fun clearCart(expected: Cart, onResult: (Result) -> Unit) = change(onResult) { cart ->
        if (cart.revision == expected.revision) Result.SUCCESS to Cart()
        else Result.CHANGED to cart
    }

    private fun change(onResult: (Result) -> Unit, update: (Cart) -> Pair<Result, Cart>) {
        val cartRef = reference
        if (cartRef == null || currentCart == null) {
            onResult(Result.UNAVAILABLE)
            return
        }
        val revision = UUID.randomUUID().toString()
        var result = Result.UNAVAILABLE
        cartRef.runTransaction(object : Transaction.Handler {
            override fun doTransaction(data: MutableData): Transaction.Result {
                val cart = data.getValue(Cart::class.java) ?: Cart()
                val (outcome, nextCart) = update(cart)
                result = outcome
                if (outcome == Result.SUCCESS) {
                    data.value = nextCart.takeIf { it.items.isNotEmpty() }?.copy(revision = revision)
                }
                // Let the server check the version even if the local snapshot is empty or stale.
                return Transaction.success(data)
            }

            override fun onComplete(error: DatabaseError?, committed: Boolean, snapshot: DataSnapshot?) {
                if (reference !== cartRef || auth.currentUser?.uid != cartRef.key) return
                onResult(if (error == null && committed) result else Result.UNAVAILABLE)
            }
        }, false)
    }
}
