package com.example.biteflight.data.model

data class CartItem(
    val meal: Meal = Meal(),
    val quantity: Int = 1
)
