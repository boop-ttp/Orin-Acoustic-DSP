package com.orin.acoustic;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class MainActivity extends Activity {
    private static final String TARGET_NAME = "Orin-Acoustic-DSP";
    private static final UUID SERVICE_UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b");
    private static final UUID RX_UUID      = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8");
    private static final UUID TX_UUID      = UUID.fromString("beb5483f-36e1-4688-b7f5-ea07361b26a8");
    private static final UUID CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private WebView webView;
    private BluetoothAdapter btAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic rxChar;
    private BluetoothDevice lastTargetDevice;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder rxBuffer = new StringBuilder();

    private boolean scanning = false;
    private boolean connected = false;
    private boolean handshakeDone = false;
    private int helloAttempt = 0;
    private int gattRetryCount = 0;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("http://192.168.")) {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    return true;
                }
                return false;
            }
        });

        webView.addJavascriptInterface(new OrinBleBridge(), "OrinBle");
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) btAdapter = bm.getAdapter();

        requestBlePermissions();
        webView.loadUrl("file:///android_asset/index.html");
    }

    private boolean hasBlePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestBlePermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.BLUETOOTH_SCAN);
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), 101);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 101 && hasBlePermissions()) {
            startScanAndConnect();
        }
    }

    private void pushStateToJs(boolean isConn, String msg) {
        connected = isConn;
        String safe = msg.replace("\\", "\\\\").replace("'", "\\'");
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                    "if(window.onOrinBleState) window.onOrinBleState(" + isConn + ", '" + safe + "');",
                    null
                );
            }
        });
    }

    private void pushLineToJs(String line) {
        String safe = line.replace("\\", "\\\\").replace("'", "\\'").replace("\r", "").replace("\n", "");
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                    "if(window.onOrinBlePacket) window.onOrinBlePacket('" + safe + "');",
                    null
                );
            }
        });
    }

    private void refreshDeviceCache(BluetoothGatt gatt) {
        try {
            Method refresh = gatt.getClass().getMethod("refresh");
            refresh.invoke(gatt);
        } catch (Exception ignored) {}
    }

    @SuppressLint("MissingPermission")
    private void startScanAndConnect() {
        if (!hasBlePermissions()) {
            requestBlePermissions();
            pushStateToJs(false, "Hãy bấm Cho phép quyền Thiết bị ở gần");
            return;
        }
        if (btAdapter == null || !btAdapter.isEnabled()) {
            pushStateToJs(false, "Hãy bật Bluetooth trên điện thoại");
            return;
        }

        gattRetryCount = 0;
        Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
        if (bonded != null) {
            for (BluetoothDevice dev : bonded) {
                String name = dev.getName();
                if (name != null && name.contains(TARGET_NAME)) {
                    pushStateToJs(false, "Đang nối mạch đã lưu...");
                    connectToDevice(dev);
                    return;
                }
            }
        }

        stopScanOnly();
        bleScanner = btAdapter.getBluetoothLeScanner();
        if (bleScanner == null) {
            pushStateToJs(false, "Bộ quét BLE chưa sẵn sàng");
            return;
        }

        scanning = true;
        pushStateToJs(false, "Đang quét sóng BLE Orin ESP32-S3...");
        ScanSettings settings = new ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build();
        bleScanner.startScan(null, settings, scanCallback);

        mainHandler.postDelayed(() -> {
            if (scanning && !connected && bluetoothGatt == null) {
                stopScanOnly();
                pushStateToJs(false, "Chưa thấy Orin-Acoustic-DSP • Bấm RST trên mạch");
            }
        }, 9000);
    }

    @SuppressLint("MissingPermission")
    private void stopScanOnly() {
        if (scanning && bleScanner != null) {
            try { bleScanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }
        scanning = false;
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (!scanning || result == null || result.getDevice() == null) return;
            BluetoothDevice dev = result.getDevice();
            String name = dev.getName();
            if (name == null && result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            boolean matchUuid = false;
            if (result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
                for (ParcelUuid u : result.getScanRecord().getServiceUuids()) {
                    if (SERVICE_UUID.equals(u.getUuid())) { matchUuid = true; break; }
                }
            }
            if ((name != null && name.contains(TARGET_NAME)) || matchUuid) {
                stopScanOnly();
                pushStateToJs(false, "Đã thấy mạch, đang mở kênh GATT...");
                connectToDevice(dev);
            }
        }
    };

    @SuppressLint("MissingPermission")
    private void connectToDevice(BluetoothDevice device) {
        lastTargetDevice = device;
        if (bluetoothGatt != null) {
            try { bluetoothGatt.close(); } catch (Exception ignored) {}
            bluetoothGatt = null;
        }
        rxChar = null;
        handshakeDone = false;
        helloAttempt = 0;

        if (Build.VERSION.SDK_INT >= 23) {
            bluetoothGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } else {
            bluetoothGatt = device.connectGatt(this, false, gattCallback);
        }
    }

    private void scheduleHelloRetry() {
        mainHandler.postDelayed(() -> {
            if (bluetoothGatt == null || rxChar == null || handshakeDone) return;
            if (helloAttempt >= 5) {
                pushStateToJs(false, "Mạch không phản hồi ORIN_HELLO • Bấm RST trên S3");
                return;
            }
            helloAttempt++;
            pushStateToJs(false, "Đang xác thực ESP32-S3 (lần " + helloAttempt + "/5)...");
            writeRaw("ORIN_HELLO\n", true);
            scheduleHelloRetry();
        }, helloAttempt == 0 ? 250 : 1100);
    }

    private void handleIncomingBytes(byte[] data) {
        if (data == null || data.length == 0) return;
        rxBuffer.append(new String(data, StandardCharsets.UTF_8));
        int nl;
        while ((nl = rxBuffer.indexOf("\n")) != -1) {
            String line = rxBuffer.substring(0, nl).trim();
            rxBuffer.delete(0, nl + 1);
            if (line.isEmpty()) continue;

            if (!handshakeDone && (line.startsWith("ORIN_OK") || line.startsWith("TELE|") || line.startsWith("STATE|"))) {
                handshakeDone = true;
                gattRetryCount = 0;
                pushStateToJs(true, "Đã khóa 1-1: Orin ESP32-S3");
                mainHandler.postDelayed(() -> writeRaw("SYNC_ALL\n", true), 200);
            }
            pushLineToJs(line);
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                refreshDeviceCache(gatt);
                pushStateToJs(false, "Đang tìm dịch vụ DSP trên ESP32-S3...");
                mainHandler.postDelayed(() -> {
                    if (bluetoothGatt != null) gatt.discoverServices();
                }, 350);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                rxChar = null;
                boolean wasHandshake = handshakeDone;
                handshakeDone = false;
                refreshDeviceCache(gatt);
                try { gatt.close(); } catch (Exception ignored) {}
                bluetoothGatt = null;

                if (!wasHandshake && lastTargetDevice != null && gattRetryCount < 2) {
                    gattRetryCount++;
                    pushStateToJs(false, "Kênh BLE bận (mã " + status + "), tự thử lại (" + gattRetryCount + "/2)...");
                    mainHandler.postDelayed(() -> connectToDevice(lastTargetDevice), 650);
                } else {
                    pushStateToJs(false, "Đã ngắt kết nối mạch ESP32-S3");
                }
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                pushStateToJs(false, "Lỗi quét dịch vụ GATT (" + status + ")");
                return;
            }
            BluetoothGattService svc = gatt.getService(SERVICE_UUID);
            if (svc == null) {
                pushStateToJs(false, "Không khớp UUID dịch vụ Orin DSP");
                return;
            }
            rxChar = svc.getCharacteristic(RX_UUID);
            BluetoothGattCharacteristic txChar = svc.getCharacteristic(TX_UUID);
            if (txChar != null) {
                gatt.setCharacteristicNotification(txChar, true);
                BluetoothGattDescriptor desc = txChar.getDescriptor(CCCD_UUID);
                if (desc != null) {
                    desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    gatt.writeDescriptor(desc);
                    return;
                }
            }
            scheduleHelloRetry();
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            gatt.requestMtu(247);
            mainHandler.postDelayed(() -> {
                if (helloAttempt == 0 && !handshakeDone) scheduleHelloRetry();
            }, 500);
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            if (helloAttempt == 0 && !handshakeDone) scheduleHelloRetry();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            handleIncomingBytes(characteristic.getValue());
        }

        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            handleIncomingBytes(value);
        }
    };

    @SuppressLint("MissingPermission")
    private synchronized void writeRaw(String text, boolean withResponse) {
        if (bluetoothGatt == null || rxChar == null) return;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        rxChar.setWriteType(withResponse
            ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        rxChar.setValue(bytes);
        bluetoothGatt.writeCharacteristic(rxChar);
    }

    public class OrinBleBridge {
        @JavascriptInterface
        public void startBleConnect() {
            mainHandler.post(() -> startScanAndConnect());
        }

        @JavascriptInterface
        @SuppressLint("MissingPermission")
        public void disconnectBle() {
            mainHandler.post(() -> {
                stopScanOnly();
                lastTargetDevice = null;
                if (bluetoothGatt != null) {
                    try { bluetoothGatt.disconnect(); bluetoothGatt.close(); } catch (Exception ignored) {}
                    bluetoothGatt = null;
                }
                rxChar = null;
                handshakeDone = false;
                pushStateToJs(false, "Đã ngắt kết nối thủ công");
            });
        }

        @JavascriptInterface
        public void sendBleCommand(String cmd) {
            if (cmd != null && !cmd.isEmpty()) {
                String payload = cmd.endsWith("\n") ? cmd : (cmd + "\n");
                boolean reliable = cmd.startsWith("ORIN_") || cmd.startsWith("SYNC_") || cmd.startsWith("OTA") || cmd.startsWith("CMD:");
                writeRaw(payload, reliable);
            }
        }
    }

    @Override
    protected void onDestroy() {
        stopScanOnly();
        if (bluetoothGatt != null) {
            try { bluetoothGatt.close(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }
}
