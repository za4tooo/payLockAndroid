package com.example.paycheckandroid;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import android.widget.EditText;

import android.text.InputType;
import androidx.appcompat.app.AppCompatActivity;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.journeyapps.barcodescanner.BarcodeEncoder;

import java.io.IOException;

import okhttp3.OkHttpClient;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";

    // Параметры демо-логики
    private static final long POLL_START_DELAY_MS   = 5000;   // первый опрос через 5 секунд
    private static final long POLL_INTERVAL_MS      = 3000;   // опрос каждые 3 секунды
    private static final long POLL_TIMEOUT_MS       = 100000; // максимум 5 минут
    private static final int  STATUS_PAID           = 1;      // сверить с реальными значениями!
    private static final String DEMO_QR_LINK        = "https://google.com";

    private TextView tvStatus;
    private Button btnGetLink;
    private ImageButton btnSettings;
    private ApiService apiService;
    private ApiKeyStorage apiKeyStorage;
    public static boolean isConnected = false;

    // Состояние сценария «оплата → открытие»
    private AlertDialog qrDialog;
    private final Handler pollHandler = new Handler(Looper.getMainLooper());
    private Runnable pollRunnable;
    private String currentPublicId;
    private long pollDeadline;
    private SerialConnectionManager manager;

    private final SerialConnectionManager.Listener connectionListener =
            new SerialConnectionManager.Listener() {
                @Override
                public void onLog(String msg) { }

                @Override
                public void onConnectionStateChanged(boolean connected) {
                    runOnUiThread(() -> updateStatus(connected));
                }

                @Override
                public void onDataReceived(byte[] data) { }
            };
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tvStatus);
        manager = SerialConnectionManager.get(this); //Пытаемся подключиться автоматически при открытии приложения

        manager.autoConnect();
        updateStatus(manager.isConnected()); // стартовое состояние без гонок

        btnGetLink = findViewById(R.id.btnGetLink);

        if (!initApiKeyStorage()) {
            Toast.makeText(this,
                    "Критическая ошибка хранилища ключей. Приложение будет закрыто.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    okhttp3.Request original = chain.request();
                    okhttp3.Request.Builder builder = original.newBuilder();
                    String apiKey = null;
                    try {
                        apiKey = apiKeyStorage.get();
                    } catch (Exception e) {
                        Log.e(TAG, "Не удалось прочитать ApiKey из хранилища", e);
                    }
                    if (apiKey != null && !apiKey.isEmpty()) {
                        builder.header("X-Api-Key", apiKey);
                    }
                    return chain.proceed(builder.build());
                })
                .build();

        String baseUrl = "https://paylock.ru/";

        Retrofit retrofit;
        try {
            retrofit = new Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .client(client)
                    .addConverterFactory(GsonConverterFactory.create())
                    .build();
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "Некорректный baseUrl: " + baseUrl, e);
            Toast.makeText(this, "Ошибка конфигурации адреса сервера", Toast.LENGTH_LONG).show();
            return;
        }

        apiService = retrofit.create(ApiService.class);

        // Кнопка «Оплатить открытие» — запускает весь сценарий
        btnGetLink.setOnClickListener(v -> startPaymentFlow());
        btnSettings = findViewById(R.id.btnSettings);

        updateUI();

        btnSettings.setOnClickListener(v -> {
            EditText passwordInput = new EditText(MainActivity.this);
            passwordInput.setInputType(
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            passwordInput.setHint("Введите пароль");

            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("Доступ ограничен! Введите пароль.")
                    .setView(passwordInput)
                    .setPositiveButton("Войти", (dialog, which) -> {
                        String password = passwordInput.getText().toString();
                        if (password.equals("123")) {
                            startActivity(new Intent(MainActivity.this, SettingsActivity.class));
                        } else {
                            Toast.makeText(MainActivity.this, "Неверный пароль",
                                    Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton("Отмена", null)
                    .show();
        });
    }

    private boolean initApiKeyStorage() {
        apiKeyStorage = new ApiKeyStorage(MainActivity.this);
        return apiKeyStorage.isValid();
    }

    // ======== ШАГ 1: создание заказа ========

    private void startPaymentFlow() {
        if (!apiKeyStorage.has()) {
            Toast.makeText(this,
                    "Ключ не задан. Откройте настройки → вкладка «Ключ».",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!isConnected) {
            Toast.makeText(this,
                    "Отсутствует подключение к боксу. Оплата невозможна!",
                    Toast.LENGTH_LONG).show();
            return;
        }

        btnGetLink.setEnabled(false);
        tvStatus.setText("Статус: создание заказа...");

        SharedPreferences prefs = getSharedPreferences("AppSettings", MODE_PRIVATE);
        String tariffCode = prefs.getString("selectedTariff", "SET_BASIC");
        CreateOrderRequest request = new CreateOrderRequest(tariffCode);

        try {
            apiService.createOrder(request).enqueue(new Callback<CreateOrderResponse>() {
                @Override
                public void onResponse(Call<CreateOrderResponse> call,
                                       Response<CreateOrderResponse> response) {
                    btnGetLink.setEnabled(true);
                    if (response.isSuccessful() && response.body() != null
                            && response.body().publicId != null) {
                        currentPublicId = response.body().publicId;
                        Log.d(TAG, "Заказ создан, publicId: " + currentPublicId);

                        // ШАГ 2: показываем QR и планируем опрос
                        showQrPopupForPayment();
                        pollHandler.postDelayed(
                                MainActivity.this::startStatusPolling,
                                POLL_START_DELAY_MS);
                    } else {
                        int code = response.code();
                        String body = readErrorBody(response);
                        Log.e(TAG, "Ошибка создания заказа: " + code + ", " + body);

                        if (code == 401) {
                            tvStatus.setText("Статус: ошибка авторизации");
                            Toast.makeText(MainActivity.this,
                                    "Неверный ключ — проверьте вкладку «Ключ»",
                                    Toast.LENGTH_LONG).show();
                        } else if (code == 409) {
                            tvStatus.setText("Статус: терминал занят");
                            Toast.makeText(MainActivity.this,
                                    "Терминал занят: есть незакрытый заказ",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            tvStatus.setText("Статус: ошибка создания заказа");
                            Toast.makeText(MainActivity.this,
                                    "Ошибка создания заказа: " + code, Toast.LENGTH_SHORT).show();
                        }
                    }
                }

                @Override
                public void onFailure(Call<CreateOrderResponse> call, Throwable t) {
                    btnGetLink.setEnabled(true);
                    tvStatus.setText("Статус: сеть недоступна");
                    Log.e(TAG, "Сбой сети при создании заказа", t);
                    Toast.makeText(MainActivity.this,
                            "Ошибка сети: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        } catch (Exception e) {
            btnGetLink.setEnabled(true);
            tvStatus.setText("Статус: ошибка");
            Log.e(TAG, "Неожиданная ошибка при создании заказа", e);
            Toast.makeText(this, "Неожиданная ошибка: " + e.getMessage(),
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ======== ШАГ 2: QR-код на экране ========

    private void showQrPopupForPayment() {
        try {
            BarcodeEncoder encoder = new BarcodeEncoder();
            Bitmap bitmap = encoder.encodeBitmap(
                    DEMO_QR_LINK, BarcodeFormat.QR_CODE, 400, 400);

            ImageView imageView = new ImageView(this);
            imageView.setImageBitmap(bitmap);
            imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);

            tvStatus.setText("Статус: ожидание оплаты...");

            qrDialog = new AlertDialog.Builder(this)
                    .setTitle("Отсканируйте QR для оплаты")
                    .setView(imageView)
                    // Без кнопки «OK»: диалог закроется автоматически после оплаты
                    .setCancelable(true)
                    .setOnCancelListener(dialog -> {
                        // Пользователь отменил — останавливаем опрос
                        stopStatusPolling();
                        tvStatus.setText("Статус: ожидание оплаты отменено");
                    })
                    .show();
        } catch (WriterException e) {
            Log.e(TAG, "Ошибка генерации QR-кода", e);
            tvStatus.setText("Статус: ошибка QR");
            Toast.makeText(this, "Не удалось создать QR-код", Toast.LENGTH_SHORT).show();
        }
    }

    // ======== ШАГ 3: опрос статуса ========

    private void startStatusPolling() {
        if (currentPublicId == null || qrDialog == null || !qrDialog.isShowing()) {
            return; // диалог уже закрыт — опрос не нужен
        }
        pollDeadline = System.currentTimeMillis() + POLL_TIMEOUT_MS;
        pollStatusOnce();
    }

    private void pollStatusOnce() {
        if (currentPublicId == null) return;
        if (System.currentTimeMillis() > pollDeadline) {
            stopStatusPolling();
            if (qrDialog != null && qrDialog.isShowing()) qrDialog.dismiss();
            tvStatus.setText("Статус: время оплаты истекло");
            return;
        }

        apiService.getOrderStatus(currentPublicId)
                .enqueue(new Callback<OrderStatusResponse>() {
                    @Override
                    public void onResponse(Call<OrderStatusResponse> call,
                                           Response<OrderStatusResponse> response) {
                        if (response.isSuccessful() && response.body() != null) {
                            int status = response.body().status;
                            Log.d(TAG, "Статус заказа " + currentPublicId + ": " + status);

                            if (status == STATUS_PAID) {
                                onOrderPaid();
                                return; // опрос завершён
                            }
                        } else {
                            Log.e(TAG, "Ошибка опроса статуса: " + response.code());
                        }
                        scheduleNextPoll();
                    }

                    @Override
                    public void onFailure(Call<OrderStatusResponse> call, Throwable t) {
                        Log.e(TAG, "Сбой сети при опросе статуса", t);
                        // Единичный сбой сети не отменяет опрос — пробуем дальше
                        scheduleNextPoll();
                    }
                });
    }

    private void scheduleNextPoll() {
        if (qrDialog == null || !qrDialog.isShowing()) return;
        pollRunnable = this::pollStatusOnce;
        pollHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
    }

    private void stopStatusPolling() {
        pollHandler.removeCallbacksAndMessages(null);
        pollRunnable = null;
    }

    // ======== ШАГ 4: оплачен → порт → /opened ========

    private void onOrderPaid() {
        Log.d(TAG, "Заказ оплачен: " + currentPublicId);
        stopStatusPolling();

        if (qrDialog != null && qrDialog.isShowing()) {
            qrDialog.dismiss();
        }

        tvStatus.setText("Статус: оплачено, открываю бокс...");

        // Физическое открытие (если порт подключён)
        if (isConnected) {
            SerialConnectionManager.get(this).sendHexMessage("49 B0 05");
            confirmOpened();
        } else {
            Log.w(TAG, "Порт не подключён — бокс не открыт физически");
            Toast.makeText(this,
                    "Порт не подключён: бокс не открыт физически!",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void confirmOpened() {
        if (currentPublicId == null) return;

        apiService.confirmOpened(currentPublicId).enqueue(new Callback<Void>() {
            @Override
            public void onResponse(Call<Void> call, Response<Void> response) {
                if (response.isSuccessful()) {
                    Log.d(TAG, "Подтверждение открытия отправлено");
                    tvStatus.setText("Статус: открыт ✓");
                } else {
                    String body = readErrorBody(response);
                    Log.e(TAG, "Ошибка подтверждения открытия: " + response.code()
                            + ", " + body);
                    tvStatus.setText("Статус: открыт (подтверждение не доставлено)");
                }
                currentPublicId = null;
            }

            @Override
            public void onFailure(Call<Void> call, Throwable t) {
                Log.e(TAG, "Сбой сети при подтверждении открытия", t);
                tvStatus.setText("Статус: подтверждение не доставлено");
                currentPublicId = null;
            }
        });
    }

    private String readErrorBody(Response<?> response) {
        if (response.errorBody() == null) return "";
        try {
            return response.errorBody().string();
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    // ======== Прочее: порт, UI, жизненный цикл ========

    private void sendData() {
        if (!isConnected) {
            tvStatus.setText("Статус: порт не подключён. Откройте настройки и подключитесь.");
            return;
        }
        SerialConnectionManager.get(this).sendHexMessage("49 B0 05");
    }

    public void updateUI() {
        updateStatus(manager.isConnected());
    }

    private void updateStatus(boolean connected) {
        tvStatus.setText(connected ? "Подключено" : "Нет соединения");
        tvStatus.setTextColor(connected ? 0xFF2E7D32 : 0xFFC62828);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateUI();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Чистим за собой: без этого колбэки Runnable переживут активити
        stopStatusPolling();
        if (qrDialog != null && qrDialog.isShowing()) {
            qrDialog.dismiss();
        }
    }
    @Override
    protected void onStart() {
        super.onStart();
        manager.setListener(connectionListener);
        updateStatus(manager.isConnected()); // состояние могло измениться, пока экран был скрыт
    }

    @Override
    protected void onStop() {
        super.onStop();
        manager.setListener(null);
    }

}