package com.orin.acoustic;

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
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    private WebView orinWebView;
    private static final UUID ORIN_SERVICE_UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b");
    private static final UUID ORIN_RX_UUID      = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8");
    private static final UUID ORIN_TX_UUID      = UUID.fromString("beb5483f-36e1-4688-b7f5-ea07361b26a8");
    private static final UUID CCCD_UUID         = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int REQ_BLE_PERMS      = 9012;

    private BluetoothGatt orinGatt;
    private BluetoothGattCharacteristic orinRxChar;
    private BluetoothLeScanner orinScanner;
    private boolean isScanningOrin = false;
    private boolean isOrinVerified = false;
    private final Handler bleHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder rxBuffer = new StringBuilder();

    private class OrinBleBridge {
        @android.webkit.JavascriptInterface
        public void startBleConnect() {
            runOnUiThread(() -> ensurePermissionsAndScan());
        }

        @android.webkit.JavascriptInterface
        public void disconnectBle() {
            runOnUiThread(() -> {
                stopOrinScan();
                isOrinVerified = false;
                if (orinGatt != null) {
                    try { orinGatt.disconnect(); orinGatt.close(); } catch (Exception ignored) {}
                    orinGatt = null;
                }
                notifyWebBleState(false, "Da ngat ket noi mach Orin");
            });
        }

        @android.webkit.JavascriptInterface
        public void sendBleCommand(String cmd) {
            if (isOrinVerified && cmd != null) {
                writeRawToOrin(cmd.endsWith("\n") ? cmd : cmd + "\n");
            }
        }

        @android.webkit.JavascriptInterface
        public boolean isBleConnected() {
            return isOrinVerified;
        }
    }

    private static String escapeJsArg(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') sb.append("\\\\");
            else if (c == '\'') sb.append("\\'");
            else if (c == '\n' || c == '\r') sb.append(' ');
            else sb.append(c);
        }
        return sb.toString();
    }

    private void notifyWebBleState(final boolean connected, final String statusMsg) {
        runOnUiThread(() -> {
            if (orinWebView != null) {
                String safe = escapeJsArg(statusMsg);
                orinWebView.evaluateJavascript("if(window.onOrinBleState) window.onOrinBleState(" + connected + ", '" + safe + "');", null);
            }
        });
    }

    private void notifyWebBlePacket(final String line) {
        runOnUiThread(() -> {
            if (orinWebView != null) {
                String safe = escapeJsArg(line);
                orinWebView.evaluateJavascript("if(window.onOrinBlePacket) window.onOrinBlePacket('" + safe + "');", null);
            }
        });
    }

    private boolean hasBlePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission("android.permission.BLUETOOTH_SCAN") == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED;
        } else if (Build.VERSION.SDK_INT >= 23) {
            return checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void ensurePermissionsAndScan() {
        if (!hasBlePermissions()) {
            if (Build.VERSION.SDK_INT >= 31) {
                requestPermissions(new String[]{
                    "android.permission.BLUETOOTH_SCAN",
                    "android.permission.BLUETOOTH_CONNECT"
                }, REQ_BLE_PERMS);
            } else if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(new String[]{
                    "android.permission.ACCESS_FINE_LOCATION"
                }, REQ_BLE_PERMS);
            }
        } else {
            beginOrinBleScan();
        }
    }

    private void beginOrinBleScan() {
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm != null) ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                notifyWebBleState(false, "Vui long bat Bluetooth de ket noi mach Orin");
                return;
            }
            if (orinGatt != null) {
                try { orinGatt.disconnect(); orinGatt.close(); } catch (Exception ignored) {}
                orinGatt = null;
            }
            isOrinVerified = false;
            orinScanner = adapter.getBluetoothLeScanner();
            if (orinScanner == null) {
                notifyWebBleState(false, "Thiet bi khong ho tro BLE 5.0");
                return;
            }
            List<ScanFilter> filters = new ArrayList<>();
            filters.add(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(ORIN_SERVICE_UUID)).build());
            filters.add(new ScanFilter.Builder().setDeviceName("Orin-Acoustic-DSP").build());
            ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

            isScanningOrin = true;
            notifyWebBleState(false, "Dang tim mach Orin-Acoustic-DSP...");
            orinScanner.startScan(filters, settings, orinScanCallback);

            bleHandler.postDelayed(() -> {
                if (isScanningOrin) {
                    stopOrinScan();
                    if (!isOrinVerified) {
                        notifyWebBleState(false, "Khong tim thay mach Orin ESP32-S3");
                    }
                }
            }, 12000);
        } catch (SecurityException se) {
            notifyWebBleState(false, "Chua cap quyen Bluetooth");
        }
    }

    private void stopOrinScan() {
        if (isScanningOrin && orinScanner != null) {
            try { orinScanner.stopScan(orinScanCallback); } catch (Exception ignored) {}
        }
        isScanningOrin = false;
    }

    private final ScanCallback orinScanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (!isScanningOrin || result == null || result.getDevice() == null) return;
            stopOrinScan();
            BluetoothDevice dev = result.getDevice();
            notifyWebBleState(false, "Dang bat tay xac thuc mach...");
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    orinGatt = dev.connectGatt(MainActivity.this, false, orinGattCallback, BluetoothDevice.TRANSPORT_LE);
                } else {
                    orinGatt = dev.connectGatt(MainActivity.this, false, orinGattCallback);
                }
            } catch (SecurityException se) {
                notifyWebBleState(false, "Loi ket noi GATT");
            }
        }
    };

    @SuppressWarnings("deprecation")
    private final BluetoothGattCallback orinGattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                try {
                    gatt.requestMtu(247);
                    gatt.discoverServices();
                } catch (SecurityException ignored) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isOrinVerified = false;
                orinRxChar = null;
                notifyWebBleState(false, "Mat ket noi voi mach Orin");
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                notifyWebBleState(false, "Loi doc dich vu BLE");
                return;
            }
            BluetoothGattService svc = gatt.getService(ORIN_SERVICE_UUID);
            if (svc == null) {
                try { gatt.disconnect(); } catch (SecurityException ignored) {}
                notifyWebBleState(false, "Thiet bi khong phai mach Orin");
                return;
            }
            orinRxChar = svc.getCharacteristic(ORIN_RX_UUID);
            BluetoothGattCharacteristic txChar = svc.getCharacteristic(ORIN_TX_UUID);
            if (orinRxChar == null || txChar == null) {
                try { gatt.disconnect(); } catch (SecurityException ignored) {}
                notifyWebBleState(false, "Sai cau truc kenh DSP");
                return;
            }
            try {
                gatt.setCharacteristicNotification(txChar, true);
                BluetoothGattDescriptor desc = txChar.getDescriptor(CCCD_UUID);
                if (desc != null) {
                    desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    gatt.writeDescriptor(desc);
                }
            } catch (SecurityException ignored) {}

            bleHandler.postDelayed(() -> writeRawToOrin("ORIN_HELLO\n"), 250);
            bleHandler.postDelayed(() -> {
                if (!isOrinVerified && orinGatt != null) {
                    try { orinGatt.disconnect(); } catch (SecurityException ignored) {}
                    notifyWebBleState(false, "Mach khong phan hoi ma ORIN_OK");
                }
            }, 3500);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            byte[] data = characteristic.getValue();
            if (data == null) return;
            rxBuffer.append(new String(data, StandardCharsets.UTF_8));
            int idx;
            while ((idx = rxBuffer.indexOf("\n")) != -1) {
                String line = rxBuffer.substring(0, idx).trim();
                rxBuffer.delete(0, idx + 1);
                if (line.isEmpty()) continue;
                if (line.startsWith("ORIN_OK")) {
                    isOrinVerified = true;
                    notifyWebBleState(true, "Da dong bo 1-1 voi mach Orin ESP32-S3");
                    bleHandler.postDelayed(() -> writeRawToOrin("SYNC_ALL\n"), 150);
                }
                notifyWebBlePacket(line);
            }
        }
    };

    @SuppressWarnings("deprecation")
    private void writeRawToOrin(String cmd) {
        if (orinGatt == null || orinRxChar == null) return;
        try {
            orinRxChar.setValue(cmd.getBytes(StandardCharsets.UTF_8));
            orinGatt.writeCharacteristic(orinRxChar);
        } catch (Exception ignored) {}
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BLE_PERMS && hasBlePermissions()) {
            beginOrinBleScan();
        }
    }


    private WebView webView;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.setStatusBarColor(Color.parseColor("#07080A"));
        window.setNavigationBarColor(Color.parseColor("#07080A"));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(0);
        }

        requestBlePermissions();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#07080A"));
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.addJavascriptInterface(new OrinBridge(), "OrinAndroid");
        MainActivity.this.orinWebView = webView;
        webView.addJavascriptInterface(new OrinBleBridge(), "OrinBle");
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                request.grant(request.getResources());
            }
        });

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void requestBlePermissions() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), 101);
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null) {
            webView.evaluateJavascript(
                "(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })()",
                value -> {
                    if (!"true".equals(value)) {
                        finish();
                    }
                }
            );
        } else {
            super.onBackPressed();
        }
    }

    public class OrinBridge {
        @JavascriptInterface
        public String getSystemAccentHex() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    int color = getResources().getColor(android.R.color.system_accent1_300, getTheme());
                    return String.format("#%06X", (0xFFFFFF & color));
                } catch (Exception ignored) {}
            }
            return "";
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        v.vibrate(VibrationEffect.createOneShot(Math.max(1, ms), VibrationEffect.DEFAULT_AMPLITUDE));
                    } else {
                        v.vibrate(ms);
                    }
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void copyText(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("OrinLog", text));
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void showToast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }
}
