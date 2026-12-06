package com.example.paycheckandroid;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;

import java.io.IOException;
import java.security.GeneralSecurityException;

public class ApiKeyStorage {

    private static final String TAG = "ApiKeyStorage";
    private static final String KEY_NAME = "api_key";

    private final SharedPreferences prefs;
    private final boolean valid;

    public ApiKeyStorage(Context context) {
        SharedPreferences p = null;
        boolean ok = false;
        try {
            MasterKey masterKey = new MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build();

            p = EncryptedSharedPreferences.create(
                    context,
                    "terminal_secure_prefs",
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            );
            ok = true;
        } catch (GeneralSecurityException | IOException e) {
            // Повреждённый Keystore или сбой шифрования —
            // хранилище неработоспособно, но приложение продолжит работу
            Log.e(TAG, "Ошибка инициализации защищённого хранилища", e);
        }
        prefs = p;
        valid = ok;
    }

    /** true, если хранилище создалось без ошибок */
    public boolean isValid() {
        return valid;
    }

    public void save(String apiKey) {
        if (prefs == null) return;
        prefs.edit().putString(KEY_NAME, apiKey).apply();
    }

    public String get() {
        return prefs == null ? null : prefs.getString(KEY_NAME, null);
    }

    public boolean has() {
        return prefs != null && prefs.contains(KEY_NAME);
    }

    /** Сброс ключа (например, при смене ключа на сервере) */
    public void clear() {
        if (prefs == null) return;
        prefs.edit().remove(KEY_NAME).apply();
    }
}