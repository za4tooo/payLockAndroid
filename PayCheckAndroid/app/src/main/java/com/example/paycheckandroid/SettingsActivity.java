package com.example.paycheckandroid;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;

import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.tabs.TabLayout;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
public class SettingsActivity extends AppCompatActivity {

    private Spinner spinnerDevices, spinnerBaud;
    private Button btnConnect, btnDisconnect;
    private TextView tvLog;

    private List<UsbSerialDriver> driverList = new ArrayList<>();
    private SerialConnectionManager manager;

    private Spinner spinnerTariff;
    private final String[] tariffNames = {"Базовый", "Стандартный", "Расширенный"};
    private final String[] tariffCodes = {"SET_BASIC", "SET_STANDARD", "SET_PREMIUM"};

    private TabLayout tabLayout;
    private LinearLayout tabConnection, tabTariff, tabApiKey;
    private ApiKeyStorage apiKeyStorage;

    private final SerialConnectionManager.Listener connectionListener =
            new SerialConnectionManager.Listener() {
                @Override
                public void onLog(String msg) {
                    runOnUiThread(() -> tvLog.append(msg + "\n"));
                }
                @Override
                public void onConnectionStateChanged(boolean connected) {
                    runOnUiThread(() -> {
                        btnConnect.setEnabled(!connected);
                        btnDisconnect.setEnabled(connected);
                    });
                }
                @Override
                public void onDataReceived(byte[] data) {
                    runOnUiThread(() -> tvLog.append(
                            "Получено: " + manager.bytesToHex(data) + "\n"));
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        manager = SerialConnectionManager.get(this);

        spinnerDevices = findViewById(R.id.spinnerDevices);
        spinnerBaud = findViewById(R.id.spinnerBaud);
        btnConnect = findViewById(R.id.btnConnect);
        btnDisconnect = findViewById(R.id.btnDisconnect);
        tvLog = findViewById(R.id.tvLog);

        btnConnect.setOnClickListener(v -> connect());
        btnDisconnect.setOnClickListener(v -> manager.disconnect());

        // Скорости: 115200 по умолчанию
        List<String> bauds = Arrays.asList("9600", "19200", "38400", "57600", "115200");
        ArrayAdapter<String> adapterBaud = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, bauds);
        spinnerBaud.setAdapter(adapterBaud);
        spinnerBaud.setSelection(4);

        // Синхронизируем кнопки с текущим реальным состоянием
        btnConnect.setEnabled(!manager.isConnected());
        btnDisconnect.setEnabled(manager.isConnected());

        refreshDeviceList();

        // --- дальше без изменений: тариф, вкладки, ключ ---
        spinnerTariff = findViewById(R.id.spinnerTariff);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, tariffNames);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerTariff.setAdapter(adapter);

        SharedPreferences prefs = getSharedPreferences("AppSettings", MODE_PRIVATE);
        String savedTariff = prefs.getString("selectedTariff", "SET_BASIC");
        int savedPosition = 0;
        for (int i = 0; i < tariffCodes.length; i++) {
            if (tariffCodes[i].equals(savedTariff)) { savedPosition = i; break; }
        }
        spinnerTariff.setSelection(savedPosition);
        spinnerTariff.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                prefs.edit().putString("selectedTariff", tariffCodes[position]).apply();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) { }
        });

        tabLayout = findViewById(R.id.tabLayout);
        tabConnection = findViewById(R.id.tabConnection);
        tabTariff = findViewById(R.id.tabTariff);
        tabApiKey = findViewById(R.id.tabApiKey);

        tabLayout.addTab(tabLayout.newTab().setText("Подключение"));
        tabLayout.addTab(tabLayout.newTab().setText("Товар"));
        tabLayout.addTab(tabLayout.newTab().setText("Ключ"));
        tabLayout.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) { showTab(tab.getPosition()); }
            @Override public void onTabUnselected(TabLayout.Tab tab) { }
            @Override public void onTabReselected(TabLayout.Tab tab) { }
        });

        apiKeyStorage = new ApiKeyStorage(this);
        EditText etApiKey = findViewById(R.id.etApiKey);
        Button btnSaveApiKey = findViewById(R.id.btnSaveApiKey);
        TextView tvKeyStatus = findViewById(R.id.tvKeyStatus);

        String currentKey = apiKeyStorage.get();
        tvKeyStatus.setText(currentKey != null
                ? "Ключ задан: " + maskKey(currentKey)
                : "Ключ не задан — запросы к серверу будут отклоняться (401)");

        btnSaveApiKey.setOnClickListener(v -> {
            String key = etApiKey.getText().toString().trim();
            if (key.isEmpty()) {
                Toast.makeText(this, "Введите ключ", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                apiKeyStorage.save(key);
                tvKeyStatus.setText("Ключ задан: " + maskKey(key));
                etApiKey.setText("");
                Toast.makeText(this, "Ключ сохранён", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Ошибка сохранения: " + e.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        manager.setListener(connectionListener);
        // на случай, если подключение уже произошло в фоне
        btnConnect.setEnabled(!manager.isConnected());
        btnDisconnect.setEnabled(manager.isConnected());
    }

    @Override
    protected void onStop() {
        super.onStop();
        manager.setListener(null); // не держим ссылку на умершую активити
    }

    private void showTab(int position) {
        tabConnection.setVisibility(position == 0 ? View.VISIBLE : View.GONE);
        tabTariff.setVisibility(position == 1 ? View.VISIBLE : View.GONE);
        tabApiKey.setVisibility(position == 2 ? View.VISIBLE : View.GONE);
    }

    private String maskKey(String key) {
        if (key.length() <= 8) return "****";
        return key.substring(0, 4) + "..." + key.substring(key.length() - 4);
    }

    private void refreshDeviceList() {
        driverList = manager.getDriverList();
        List<String> names = new ArrayList<>();
        for (UsbSerialDriver driver : driverList) {
            UsbDevice dev = driver.getDevice();
            names.add(String.format("VID:%04X PID:%04X (%s)",
                    dev.getVendorId(), dev.getProductId(),
                    driver.getClass().getSimpleName()));
        }
        ArrayAdapter<String> adapter;
        if (names.isEmpty()) {
            adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                    new String[]{"Устройства не найдены"});
        } else {
            adapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_dropdown_item, names);
        }
        spinnerDevices.setAdapter(adapter);
    }

    private void connect() {
        if (driverList.isEmpty()) {
            manager.setListener(connectionListener); // чтобы лог увидел
            tvLog.append("Нет доступных USB-Serial устройств\n");
            return;
        }
        int position = spinnerDevices.getSelectedItemPosition();
        if (position < 0 || position >= driverList.size()) return;

        int baud = Integer.parseInt(spinnerBaud.getSelectedItem().toString());
        manager.connect(driverList.get(position), baud);
    }
}