package com.example.paycheckandroid;

import retrofit2.Call;
import retrofit2.http.Body;
import retrofit2.http.GET;
import retrofit2.http.POST;
import retrofit2.http.Path;

public interface ApiService {

    // Создание заказа: POST https://paylock.ru/api/orders
    @POST("api/orders")
    Call<CreateOrderResponse> createOrder(@Body CreateOrderRequest body);

    // Опрос статуса: GET https://paylock.ru/api/orders/{publicId}
    @GET("api/orders/{publicId}")
    Call<OrderStatusResponse> getOrderStatus(@Path("publicId") String publicId);

    // Подтверждение открытия: POST https://paylock.ru/api/orders/{publicId}/opened
    @POST("api/orders/{publicId}/opened")
    Call<Void> confirmOpened(@Path("publicId") String publicId);
}