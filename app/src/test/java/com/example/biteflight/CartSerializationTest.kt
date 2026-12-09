package com.example.biteflight

import com.example.biteflight.data.CartManager
import com.example.biteflight.data.model.CartItem
import com.example.biteflight.data.model.Meal
import com.google.firebase.database.core.utilities.encoding.CustomClassMapper
import org.junit.Assert.assertEquals
import org.junit.Test

class CartSerializationTest {
    @Test
    fun firebaseCanReadACartWithSavedItems() {
        val meal = Meal(id = "meal1", name = "Lunch", price = 75.0, sellerId = "seller1")
        val cart = CartManager.Cart(
            restaurantId = "seller1",
            restaurantName = "Restaurant",
            revision = "8ac63444-761a-4aa0-9145-bf719cf0f9b4",
            items = mapOf(meal.id to CartItem(meal, quantity = 2))
        )

        val savedValue = CustomClassMapper.convertToPlainJavaTypes(cart)
        val loadedCart = CustomClassMapper.convertToCustomClass(savedValue, CartManager.Cart::class.java)

        assertEquals(cart, loadedCart)
    }
}
