package com.example.paycheckandroid;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Менеджер USB-Serial соединения с боксом.
 * Живёт на ApplicationContext, переживает поворот экрана и смену активити.
 * Автоподключается при старте приложения и при физическом подключении кабеля,
 * отслеживает физический разрыв и переподключается автоматически.
 */
public class SerialConnectionManager implements SerialInputOutputManager.Listener {

    public interface Listener {
        void onLog(String msg);
        void onConnectionStateChanged(boolean connected);
        void onDataReceived(byte[] data);
    }

    private static final String ACTION_USB_PERMISSION =
            "com.example.paycheckandroid.USB_PERMISSION";

    /** Скорость по умолчанию */
    public static final int DEFAULT_BAUD = 115200;

    /** Период проверки присутствия устройства / поиска для переподключения */
    private static final long CHECK_INTERVAL_MS = 2000;

    private static volatile SerialConnectionManager instance;

    public static synchronized SerialConnectionManager get(Context context) {
        if (instance == null) {
            instance = new SerialConnectionManager(context.getApplicationContext());
        }
        return instance;
    }

    private final Context appContext;
    private final UsbManager usbManager;
    private PendingIntent permissionIntent;

    private UsbSerialPort serialPort = null;
    private SerialInputOutputManager ioManager = null;

    private volatile boolean connected = false;
    private Listener listener;

    // Что подключать, когда придёт ответ на запрос разрешения
    private UsbDevice pendingDevice = null;
    private int pendingBaud = DEFAULT_BAUD;

    // Watchdog: детекция разрыва + переподключение одним планировщиком
    private ScheduledExecutorService watchdog;
    private ScheduledFuture<?> watchdogTask;
    private volatile boolean autoReconnect = true;

    // Пользователь отказал в доступе — автоповторы запроса отключаем до ручного подключения
    private volatile boolean permissionDenied = false;

    private SerialConnectionManager(Context ctx) {
        appContext = ctx.getApplicationContext();
        usbManager = (UsbManager) appContext.getSystemService(Context.USB_SERVICE);
        registerReceivers();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public boolean isConnected() {
        return connected;
    }

    public void setAutoReconnect(boolean enabled) {
        this.autoReconnect = enabled;
    }

    private void log(String msg) {
        Log.d("SerialConn", msg);
        Listener l = listener;
        if (l != null) l.onLog(msg);
    }

    private void setState(boolean connected) {
        this.connected = connected;
        MainActivity.isConnected = connected; // для совместимости
        Listener l = listener;
        if (l != null) l.onConnectionStateChanged(connected);
    }

    // ------------------------------------------------------------------
    // Броадкасты
    // ------------------------------------------------------------------

    private void registerReceivers() {
        // Ресивер 1: только ответ на запрос разрешения. Этот броадкаст
        // отправляется через НАШ PendingIntent, NOT_EXPORTED его пропускает.
        BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && device != null && device.equals(pendingDevice)) {
                    log("Разрешение получено");
                    UsbDevice dev = pendingDevice;
                    int baud = pendingBaud;
                    pendingDevice = null;
                    openDevice(dev, baud);
                } else {
                    pendingDevice = null;
                    permissionDenied = true;
                    log("В доступе отказано — автоподключение приостановлено");
                }
            }
        };

        // Ресивер 2: системные события USB. ATTACHED/DETACHED — защищённые
        // системные броадкасты, подделать их нельзя, поэтому EXPORTED безопасен.
        BroadcastReceiver usbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);

                if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                    UsbSerialPort port = serialPort;
                    if (device != null && port != null
                            && device.getDeviceId() == port.getDriver().getDevice().getDeviceId()) {
                        log("Броадкаст: устройство отсоединено");
                        failConnection();
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                    if (device == null) return;
                    if (connected) {
                        log("Устройство подключено, но соединение уже установлено");
                        return;
                    }
                    UsbSerialDriver driver = UsbSerialProber.getDefaultProber()
                            .probeDevice(device);
                    if (driver == null) {
                        log("Подключено неизвестное USB-устройство — драйвер не найден");
                        return;
                    }
                    log("Броадкаст: обнаружено USB-Serial устройство — автоподключение");
                    openWithPermission(device, DEFAULT_BAUD);
                }
            }
        };

        // Система записывает в этот intent экстру EXTRA_PERMISSION_GRANTED,
        // поэтому он должен быть MUTABLE
        int flags = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                ? PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT : 0;
        permissionIntent = PendingIntent.getBroadcast(
                appContext, 0, new Intent(ACTION_USB_PERMISSION), flags);

        ContextCompat.registerReceiver(
                appContext, permissionReceiver,
                new IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED);

        IntentFilter usbFilter = new IntentFilter();
        usbFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        usbFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        ContextCompat.registerReceiver(
                appContext, usbReceiver, usbFilter,
                ContextCompat.RECEIVER_EXPORTED);
    }

    // ------------------------------------------------------------------
    // Подключение
    // ------------------------------------------------------------------

    /** Список найденных USB-Serial устройств (для настроек) */
    public List<UsbSerialDriver> getDriverList() {
        return UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
    }

    /**
     * Автоподключение при старте приложения: берём первое найденное
     * устройство. Если разрешение уже выдавалось — подключится молча,
     * иначе покажет системный диалог (один раз).
     */
    public void autoConnect() {
        autoConnect(DEFAULT_BAUD);
    }

    public void autoConnect(int baud) {
        permissionDenied = false;
        if (connected) {
            log("Уже подключено");
            return;
        }
        List<UsbSerialDriver> drivers = getDriverList();
        if (drivers.isEmpty()) {
            log("USB-Serial устройства не найдены");
            return;
        }
        openWithPermission(drivers.get(0).getDevice(), baud);
    }

    /** Ручное подключение конкретного устройства из настроек */
    public void connect(UsbSerialDriver driver, int baud) {
        permissionDenied = false;
        if (connected) {
            log("Уже подключено");
            return;
        }
        openWithPermission(driver.getDevice(), baud);
    }

    private void openWithPermission(UsbDevice device, int baud) {
        pendingDevice = device;
        pendingBaud = baud;
        if (usbManager.hasPermission(device)) {
            openDevice(device, baud);
        } else {
            log("Запрошено разрешение");
            usbManager.requestPermission(device, permissionIntent);
        }
    }

    private void openDevice(UsbDevice device, int baud) {
        try {
            var connection = usbManager.openDevice(device);
            if (connection == null) {
                log("Не удалось открыть устройство");
                return;
            }

            UsbSerialDriver driver = UsbSerialProber.getDefaultProber()
                    .probeDevice(device);
            if (driver == null) {
                log("Драйвер для устройства не найден");
                return;
            }

            serialPort = driver.getPorts().get(0);
            serialPort.open(connection);
            serialPort.setParameters(baud,
                    UsbSerialPort.DATABITS_8,
                    UsbSerialPort.STOPBITS_1,
                    UsbSerialPort.PARITY_NONE);

            ioManager = new SerialInputOutputManager(serialPort, this);
            new Thread(ioManager).start();

            setState(true);
            log("Подключено (baud: " + baud + ")");

            startWatchdog();
        } catch (Exception e) {
            log("Ошибка подключения: " + e.getMessage());
            failConnection();
        }
    }

    // ------------------------------------------------------------------
    // Отключение и переподключение
    // ------------------------------------------------------------------

    public synchronized void disconnect() {
        stopWatchdog();
        try { if (ioManager != null) ioManager.stop(); } catch (Exception ignored) {}
        ioManager = null;
        try { if (serialPort != null) serialPort.close(); } catch (Exception ignored) {}
        serialPort = null;
        pendingDevice = null;
        setState(false);
        log("Отключено");
    }

    /**
     * Разрыв, обнаруженный броадкастом, watchdog'ом или ошибкой обмена.
     * Чистит порт и возвращает watchdog в режим переподключения: тики
     * будут сами искать устройство, пока кабель не вернётся.
     */
    private void failConnection() {
        disconnect();
        if (autoReconnect) {
            log("Watchdog: включён режим переподключения");
            startWatchdog();
        }
    }

    // ------------------------------------------------------------------
    // Watchdog: детекция разрыва + переподключение
    // ------------------------------------------------------------------

    private void startWatchdog() {
        stopWatchdog();
        watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "serial-watchdog");
            t.setDaemon(true);
            return t;
        });
        watchdogTask = watchdog.scheduleWithFixedDelay(this::watchdogTick,
                CHECK_INTERVAL_MS, CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopWatchdog() {
        if (watchdogTask != null) { watchdogTask.cancel(false); watchdogTask = null; }
        if (watchdog != null) { watchdog.shutdownNow(); watchdog = null; }
    }

    /**
     * Один тик решает обе задачи: пока подключены — проверяем физическое
     * присутствие; пока отключены — ищем устройство и подключаемся.
     * try/catch обязателен: любое необработанное исключение навсегда
     * убивает расписание scheduleWithFixedDelay.
     */
    private void watchdogTick() {
        try {
            UsbSerialPort port = serialPort;
            if (connected && port != null) {
                UsbDevice dev = port.getDriver().getDevice();
                if (usbManager.getDeviceList().get(dev.getDeviceName()) == null) {
                    log("Watchdog: устройство физически отсоединено");
                    failConnection();
                }
            } else if (!connected && autoReconnect
                    && !permissionDenied && pendingDevice == null) {
                List<UsbSerialDriver> drivers = getDriverList();
                if (!drivers.isEmpty()) {
                    log("Watchdog: устройство появилось — переподключение");
                    openWithPermission(drivers.get(0).getDevice(), DEFAULT_BAUD);
                }
            }
        } catch (Throwable t) {
            log("Watchdog: ошибка тика: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Обмен данными
    // ------------------------------------------------------------------

    public boolean sendHexMessage(String hexText) {
        UsbSerialPort port = serialPort;
        if (port == null) {
            log("Порт не открыт");
            return false;
        }
        String clean = hexText.replaceAll("[^0-9A-Fa-f]", "");
        if (clean.length() % 2 != 0) {
            log("Некорректный hex (нечётное количество символов)");
            return false;
        }
        byte[] bytes = new byte[clean.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        try {
            port.write(bytes, 1000);
            log("Отправлено: " + bytesToHex(bytes));
            return true;
        } catch (Exception e) {
            log("Ошибка отправки: " + e.getMessage());
            failConnection(); // порт мёртв — не оставляем ложное «подключено»
            return false;
        }
    }

    public String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", bytes[i]));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // SerialInputOutputManager.Listener
    // ------------------------------------------------------------------

    @Override
    public void onNewData(byte[] data) {
        Listener l = listener;
        if (l != null) l.onDataReceived(data);
    }

    @Override
    public void onRunError(Exception e) {
        log("Ошибка порта: " + e.getMessage());
        failConnection();
    }
}