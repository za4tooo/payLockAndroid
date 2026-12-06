package com.example.paycheckandroid;

import com.google.gson.annotations.SerializedName;

public class OrderStatusResponse {
    @SerializedName("publicId")
    public String publicId;

    @SerializedName("status")
    public int status;    // 0 = AwaitingPayment, 1 = Paid, 2 = Open
}