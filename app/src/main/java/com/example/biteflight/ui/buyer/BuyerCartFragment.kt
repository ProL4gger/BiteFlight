package com.example.biteflight.ui.buyer

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.biteflight.R
import com.example.biteflight.data.CartManager
import com.example.biteflight.data.model.CartItem

class BuyerCartFragment : Fragment() {

    private lateinit var adapter: CartAdapter
    private lateinit var tvTotal: TextView
    private lateinit var tvEmptyCart: TextView
    private lateinit var tvCartRestaurant: TextView
    private lateinit var btnCheckout: Button
    private lateinit var btnReturnToMenu: Button
    private lateinit var btnClearCart: Button
    private val displayedItems = mutableListOf<CartItem>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.activity_cart, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.findViewById<View>(R.id.topToolbar)?.visibility = View.GONE

        val recyclerCart = view.findViewById<RecyclerView>(R.id.recyclerCart)
        tvTotal = view.findViewById(R.id.tvTotal)
        tvEmptyCart = view.findViewById(R.id.tvEmptyCart)
        tvCartRestaurant = view.findViewById(R.id.tvCartRestaurant)
        btnCheckout = view.findViewById(R.id.btnCheckout)
        btnReturnToMenu = view.findViewById(R.id.btnReturnToMenu)
        btnClearCart = view.findViewById(R.id.btnClearCart)

        adapter = CartAdapter(
            displayedItems,
            onPlus = { updateQuantity(it, 1) },
            onMinus = { updateQuantity(it, -1) },
            onRemove = { updateQuantity(it, 0) }
        )

        recyclerCart.layoutManager = LinearLayoutManager(requireContext())
        recyclerCart.adapter = adapter

        btnCheckout.setOnClickListener {
            if (CartManager.currentCart?.items.isNullOrEmpty()) {
                return@setOnClickListener
            }
            startActivity(Intent(requireContext(), CheckoutActivity::class.java))
        }

        btnReturnToMenu.setOnClickListener {
            val cart = CartManager.currentCart
            val sellerId = cart?.restaurantId
            val restaurantName = cart?.restaurantName
            if (!sellerId.isNullOrEmpty() && !restaurantName.isNullOrEmpty()) {
                startActivity(Intent(requireContext(), RestaurantMenuActivity::class.java).apply {
                    putExtra("sellerId", sellerId)
                    putExtra("restaurantName", restaurantName)
                })
            }
        }

        btnClearCart.setOnClickListener {
            val cart = CartManager.currentCart ?: return@setOnClickListener
            CartManager.clearCart(cart, ::showResult)
        }

        updateCartInfo(CartManager.State())
        CartManager.updates.observe(viewLifecycleOwner, ::updateCartInfo)
    }

    private fun updateQuantity(position: Int, delta: Int) {
        val item = displayedItems.getOrNull(position) ?: return
        val cart = CartManager.currentCart ?: return
        CartManager.updateQuantity(cart, item.meal.id, delta, ::showResult)
    }

    private fun showResult(result: CartManager.Result) {
        val context = view?.context ?: return
        val message = when (result) {
            CartManager.Result.SUCCESS -> return
            CartManager.Result.CHANGED -> "Your cart changed. Try again."
            CartManager.Result.OUT_OF_STOCK -> "This item is out of stock"
            CartManager.Result.NOT_ENOUGH_STOCK -> "Not enough quantity in stock"
            else -> "Could not update your cart. Try again."
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateCartInfo(state: CartManager.State) {
        val cart = CartManager.currentCart
        displayedItems.clear()
        displayedItems.addAll(cart?.items?.values.orEmpty())
        adapter.notifyDataSetChanged()
        if (cart == null || cart.items.isEmpty()) {
            tvEmptyCart.visibility = View.VISIBLE
            tvEmptyCart.text = when {
                state.loadFailed -> "Could not load your cart. Reopen the app to try again."
                cart == null -> "Loading your cart…"
                else -> "Your cart is empty"
            }
            tvCartRestaurant.text = "Your Cart"
            tvTotal.text = "Total: EGP 0"
            btnCheckout.isEnabled = false
            btnReturnToMenu.isEnabled = false
            btnClearCart.isEnabled = false
        } else {
            tvEmptyCart.visibility = View.GONE
            tvCartRestaurant.text = cart.restaurantName
            tvTotal.text = "Total: EGP ${cart.total}"
            btnCheckout.isEnabled = true
            btnReturnToMenu.isEnabled = true
            btnClearCart.isEnabled = true
        }
    }
}
