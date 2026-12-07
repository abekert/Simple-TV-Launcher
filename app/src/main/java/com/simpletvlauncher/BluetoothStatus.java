package com.simpletvlauncher;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;

import android.content.pm.PackageManager;
import android.os.Build;

import android.view.InputDevice;

/** Подключённая аудиотехника и игровые контроллеры. Пульты и просто сопряжённые устройства не считаем. */
final class BluetoothStatus {
    private static final String CONNECT = "android.permission.BLUETOOTH_CONNECT";
    private final Activity activity;
    private BluetoothProfile hid;
    private boolean started;
    private final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();

    private final Runnable changed;
    BluetoothStatus(Activity activity, Runnable changed) { this.activity = activity; this.changed = changed; }

    private boolean allowed() {
        return Build.VERSION.SDK_INT < 31 || activity.checkSelfPermission(CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    void start() {
        if (started || adapter == null || !allowed()) return;
        started = true;
        // HID_HOST = 4: Android не экспортирует константу в SDK; на прошивках без proxy используем InputDevice.
        try {
            adapter.getProfileProxy(activity, new BluetoothProfile.ServiceListener() {
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (started) { hid = proxy; if (panel != null) panel.seedHid(hid); }
                    else adapter.closeProfileProxy(profile, proxy);
                }
                public void onServiceDisconnected(int profile) { hid = null; if (panel != null) panel.seedHid(null); }
            }, 4);
        } catch (RuntimeException ignored) {}
    }

    void stop() {
        started = false;
        if (panel != null) panel.pause();
        try { if (hid != null) adapter.closeProfileProxy(4, hid); } catch (RuntimeException ignored) {}
        hid = null;
    }

    boolean connected() {
        if (adapter == null || !allowed()) return false;
        start();
        try {
            if (!adapter.isEnabled()) return false;
            if (adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED
                    || adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED) return true;
            android.media.AudioManager audio = (android.media.AudioManager) activity.getSystemService(Activity.AUDIO_SERVICE);
            for (android.media.AudioDeviceInfo d : audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == 8 || t == 7 || t == 26 || t == 27 || t == 30) return true; // A2DP, SCO, LE headset/speaker/broadcast
            }
            if (hid != null) for (BluetoothDevice d : hid.getConnectedDevices()) {
                BluetoothClass c = d.getBluetoothClass();
                if (c != null && gameClass(c.getDeviceClass())) return true;
            }
            // Некоторые OEM не дают HID proxy обычным приложениям. Сверяем живой игровой InputDevice с Bluetooth.
            for (int id : InputDevice.getDeviceIds()) {
                InputDevice input = InputDevice.getDevice(id);
                if (input == null || input.isVirtual() || (!input.supportsSource(InputDevice.SOURCE_GAMEPAD)
                        && !input.supportsSource(InputDevice.SOURCE_JOYSTICK))) continue;
                for (BluetoothDevice d : adapter.getBondedDevices()) {
                    if (input.getName().equals(d.getName())) return true;
                }
            }
        } catch (SecurityException ignored) { // доступ могли отозвать между проверкой и системным вызовом
        } catch (RuntimeException ignored) {}
        return false;
    }

    static boolean gameClass(int c) {
        return (c & 0x1F00) == 0x0500 && ((c & 0x3C) == 0x04 || (c & 0x3C) == 0x08);
    }

    private BluetoothPanel panel;

    void openPanel() {
        closePanel();
        panel = new BluetoothPanel(activity, changed);
        panel.seedHid(hid);
        panel.show();
    }

    void closePanel() { if (panel != null) { panel.close(); panel = null; } }
    boolean panelShown() { return panel != null && panel.isShowing(); }
    boolean back() { return panel != null && panel.back(); }
    void resumePanel() { if (panel != null) panel.resume(); }
    void searchResult() { if (panel != null) panel.searchResult(); }
}
