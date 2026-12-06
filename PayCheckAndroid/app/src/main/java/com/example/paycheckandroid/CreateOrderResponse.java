package com.example.paycheckandroid;

import com.google.gson.annotations.SerializedName;

public class CreateOrderResponse {
    @SerializedName("publicId")
    public String publicId;

    @SerializedName("link")
    public String link;   // пока не используем — QR захардкожен, но поле пусть будет
}