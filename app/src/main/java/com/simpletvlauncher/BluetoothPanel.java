package com.simpletvlauncher;

import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.view.InputDevice;
import android.hardware.input.InputManager;
import android.widget.Toast;
import java.util.*;

/** Своё стеклянное меню. Радиопоиск ограничен явным сеансом, прочие обновления читают кэш Android. */
final class BluetoothPanel {
    static final class Entry {
        final BluetoothDevice device;
        String advertised, classic, resolvedName;
        int appearance, kind, battery = -1, requests;
        long nextRequest;
        ParcelUuid[] services;
        int pending;
        boolean pairing, hidLive;
        long deadline;
        Entry(BluetoothDevice d) { device = d; }
    }
    private final Activity a;
    private final Runnable changed;
    private final BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<String, Entry> devices = new LinkedHashMap<>();
    private final Map<Integer, BluetoothProfile> profiles = new HashMap<>();
    private final Set<String> forgotten;
    private final android.content.SharedPreferences prefs;
    private final List<GlassDialog> children = new ArrayList<>();
    private List<Entry> shown = new ArrayList<>();
    private GlassDialog dialog;
    private boolean registered, closed, scanning, redrawPending, pollPending, paused;
    private BluetoothLeScanner le;
    private final Runnable redraw = () -> { redrawPending = false; render(); }, endSearch = this::stopSearch;
    private final Runnable poll = new Runnable() {
        public void run() {
            pollPending = false;
            if (closed) return;
            if (scanning) requestDetails();
            checkCommands();
            if (needsNames()) render(); else scheduleNames();
        }
    };
    private final Runnable inquire = () -> {
        if (closed || !scanning) return;
        try { if (!bt.isDiscovering()) bt.startDiscovery(); } catch (RuntimeException ignored) {}
    };
    private final ScanCallback scan = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult result) {
            if (!scanning || closed) return;
            found(result.getDevice());
            Entry e = remember(result.getDevice());
            ScanRecord record = result.getScanRecord();
            if (e != null && record != null) {
                String n = advertisedName(record.getBytes());
                if (n != null && !n.equals(e.advertised)) {
                    e.advertised = n; e.resolvedName = null;
                }
                int appearance = appearance(record.getBytes());
                if (appearance != 0) e.appearance = appearance;
                List<ParcelUuid> services = record.getServiceUuids();
                if (services != null) e.services = services.toArray(new ParcelUuid[0]);
                e.kind = kind(e);
            }
            refresh();
        }
        @Override public void onScanFailed(int code) { le = null; }
    };
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String action = i.getAction();
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                if (!scanning) return;
                if (d != null) found(d);
            }
            if (d != null && BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)
                    && i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) == BluetoothDevice.BOND_BONDED) found(d);
            if (d != null && BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)
                    && i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) == BluetoothDevice.BOND_NONE
                    && (i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1) == BluetoothDevice.BOND_BONDED
                        || devices.containsKey(d.getAddress()) && devices.get(d.getAddress()).pending == 3)) forget(d.getAddress());
            Entry e = d == null ? null : remember(d);
            if (e != null) {
                if (BluetoothDevice.ACTION_NAME_CHANGED.equals(action) || BluetoothDevice.ACTION_FOUND.equals(action)) {
                    String n = i.getStringExtra(BluetoothDevice.EXTRA_NAME);
                    if (n != null) { e.classic = n; e.resolvedName = null; }
                }
                if ("android.bluetooth.device.action.ALIAS_CHANGED".equals(action)) e.resolvedName = null;
                if ("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED".equals(action)) e.battery = i.getIntExtra("android.bluetooth.device.extra.BATTERY_LEVEL", -1);
                if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) { e.battery = -1; e.hidLive = false; }
                if ("android.bluetooth.input.profile.action.CONNECTION_STATE_CHANGED".equals(action))
                    e.hidLive = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED;
                int bond = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, d.getBondState());
                if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action) && e.pairing
                        && bond != BluetoothDevice.BOND_BONDING) {
                    e.pairing = false;
                    if (bond == BluetoothDevice.BOND_BONDED) operate(e, 1);
                }
            }
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) stopSearch();
            if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action) && scanning && needsNames()) {
                h.removeCallbacks(inquire); h.postDelayed(inquire, 3000);
            }
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) changed.run();
            checkCommands(); refresh();
        }
    };
    private final BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
        public void onServiceConnected(int type, BluetoothProfile p) {
            if (closed) { try { bt.closeProfileProxy(type, p); } catch (RuntimeException ignored) {} }
            else { profiles.put(type, p); if (type == 4) seedHid(p); refresh(); }
        }
        public void onServiceDisconnected(int type) { if (!closed) { profiles.remove(type); if (type == 4) seedHid(null); refresh(); } }
    };

    BluetoothPanel(Activity activity) { this(activity, () -> {}); }
    BluetoothPanel(Activity activity, Runnable changed) {
        a = activity; this.changed = changed;
        prefs = activity.getSharedPreferences("bluetooth", Context.MODE_PRIVATE);
        forgotten = new HashSet<>(prefs.getStringSet("forgotten", Collections.emptySet()));
    }
    private boolean allowed(String permission) { return a.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED; }
    private boolean connectAllowed() { return Build.VERSION.SDK_INT < 31 || allowed("android.permission.BLUETOOTH_CONNECT"); }
    private String scanPermission() { return Build.VERSION.SDK_INT >= 31 ? "android.permission.BLUETOOTH_SCAN" : "android.permission.ACCESS_FINE_LOCATION"; }
    private boolean enabled() { try { return bt != null && connectAllowed() && bt.isEnabled(); } catch (RuntimeException e) { return false; } }
    private void toast(String text) { Toast.makeText(a, L.t(text), Toast.LENGTH_LONG).show(); }
    private void present(GlassDialog d) {
        if (d != dialog) { children.add(d); d.setOnDismissListener(x -> children.remove(d)); }
        d.showIn(a);
        if (a instanceof MainActivity) ((MainActivity) a).hideHomeHighlight();
    }
    void show() {
        dialog = GlassDialog.menuIcons(a, L.t("Bluetooth-устройства"), new String[]{L.t("Найти устройства")}, new int[]{Icons.SEARCH}, i -> {});
        dialog.setOnDismissListener(d -> {
            close();
            if (!a.isFinishing() && !a.isDestroyed()) changed.run();
        });
        if (bt != null && connectAllowed()) {
            IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
            for (String action : new String[]{BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_ACL_CONNECTED,
                    BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothDevice.ACTION_NAME_CHANGED, BluetoothDevice.ACTION_CLASS_CHANGED,
                    BluetoothDevice.ACTION_UUID, "android.bluetooth.device.action.ALIAS_CHANGED", "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED",
                    BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.ACTION_DISCOVERY_FINISHED,
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED, BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                    "android.bluetooth.input.profile.action.CONNECTION_STATE_CHANGED"}) f.addAction(action);
            if (Build.VERSION.SDK_INT >= 33) f.addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED);
            try {
                if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
                else a.registerReceiver(receiver, f);
                registered = true;
                for (int type : new int[]{BluetoothProfile.A2DP, BluetoothProfile.HEADSET, 4}) bt.getProfileProxy(a, listener, type);
                if (Build.VERSION.SDK_INT >= 33) bt.getProfileProxy(a, listener, BluetoothProfile.LE_AUDIO);
                ((InputManager) a.getSystemService(Context.INPUT_SERVICE)).registerInputDeviceListener(inputs, h);
            } catch (RuntimeException ignored) {}
        }
        render(); present(dialog);
    }
    private Entry remember(BluetoothDevice d) {
        if (closed || forgotten.contains(d.getAddress())) return null;
        String address = d.getAddress();
        Entry e = devices.get(address);
        if (e == null) {
            if (devices.size() >= 64) {
                Iterator<Entry> it = devices.values().iterator();
                while (it.hasNext()) if (it.next().kind == 0) { it.remove(); break; }
            }
            if (devices.size() < 64) { e = new Entry(d); devices.put(address, e); }
        }
        return e;
    }
    private Entry bonded(BluetoothDevice d) {
        // A newly established system bond supersedes an earlier Forget, including after restart.
        // Cached discovery/profile objects with BOND_NONE must not resurrect forgotten devices.
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) found(d);
        return remember(d);
    }
    void seedHid(BluetoothProfile p) {
        for (Entry e : devices.values()) e.hidLive = false;
        if (p != null && !closed) try { for (BluetoothDevice d : p.getConnectedDevices()) {
            Entry e = bonded(d); if (e != null) e.hidLive = true;
        } } catch (RuntimeException ignored) {}
        if (dialog != null) refresh();
    }
    private void found(BluetoothDevice d) {
        if (forgotten.remove(d.getAddress())) prefs.edit().putStringSet("forgotten", new HashSet<>(forgotten)).apply();
    }
    private void forget(String address) {
        forgotten.add(address);
        prefs.edit().putStringSet("forgotten", new HashSet<>(forgotten)).apply();
        devices.remove(address);
    }
    private final InputManager.InputDeviceListener inputs = new InputManager.InputDeviceListener() {
        public void onInputDeviceAdded(int id) { refresh(); }
        public void onInputDeviceRemoved(int id) { refresh(); }
        public void onInputDeviceChanged(int id) { refresh(); }
    };
    private void refresh() { if (!closed && !redrawPending) { redrawPending = true; h.postDelayed(redraw, 180); } }
    private static Object read(Object target, String method) {
        try { return target.getClass().getMethod(method).invoke(target); } catch (Exception e) { return null; }
    }
    static String displayName(String alias, String name, String advertised, String address) {
        String fallback = address;
        // TV Settings displays the system alias. Radio advertisements can describe an OTA
        // transport rather than the accessory, so a distinct alias takes precedence.
        for (String s : new String[]{Objects.equals(alias, name) ? null : alias,
                advertised, name, alias}) {
            if (s == null || s.trim().isEmpty() || BluetoothAdapter.checkBluetoothAddress(s.trim().toUpperCase(Locale.ROOT))) continue;
            s = s.trim();
            if (completeName(s)) return s;
            if (fallback.equals(address)) fallback = s;
        }
        return fallback;
    }
    static boolean completeName(String s) {
        if (s == null || s.isEmpty() || BluetoothAdapter.checkBluetoothAddress(s.toUpperCase(Locale.ROOT))) return false;
        String n = s.toLowerCase(Locale.ROOT);
        return !n.startsWith("ota") && !n.startsWith("dfu") && !n.contains("bootloader");
    }
    static String advertisedName(byte[] ad) {
        String shortName = null;
        if (ad != null) for (int i = 0; i < ad.length;) {
            int len = ad[i] & 255;
            if (len == 0 || i + len >= ad.length) break;
            int type = ad[i+1] & 255;
            if (len > 1 && (type == 8 || type == 9)) {
                String n = new String(ad, i + 2, len - 1, java.nio.charset.StandardCharsets.UTF_8).replace("\u0000", "").trim();
                if (!n.isEmpty()) { if (type == 9) return n; shortName = n; }
            }
            i += len + 1;
        }
        return shortName;
    }
    private String name(Entry e) {
        return prefs.getString("label:" + e.device.getAddress(), systemName(e));
    }
    private String systemName(Entry e) {
        BluetoothDevice d = e.device;
        String alias = Build.VERSION.SDK_INT >= 30 ? d.getAlias() : (String) read(d, "getAliasName");
        if (alias == null && Build.VERSION.SDK_INT < 30) alias = (String) read(d, "getAlias");
        String advertised = completeName(e.advertised) || e.classic == null ? e.advertised : e.classic, address = d.getAddress();
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice in = InputDevice.getDevice(id);
            if (in != null && !in.isVirtual() && address.equals(read(in, "getBluetoothAddress")) && completeName(in.getName())) { advertised = in.getName(); break; }
        }
        String n = displayName(alias, d.getName(), advertised, address);
        String key = "name:" + address;
        if (completeName(n)) {
            e.resolvedName = n;
            if (!n.equals(prefs.getString(key, null))) prefs.edit().putString(key, n).apply();
        } else n = prefs.getString(key, n); // keep last real name, but continue polling provisional entries
        return n;
    }
    private boolean profileFor(int type, int icon) {
        return icon == Icons.BT_HEADPHONES || icon == Icons.BT_SPEAKER
                ? type == BluetoothProfile.A2DP || type == BluetoothProfile.HEADSET || type == 22 : type == 4;
    }
    private boolean connected(BluetoothDevice d) {
        if (d.getBondState() != BluetoothDevice.BOND_BONDED) return false;
        Entry e = devices.get(d.getAddress());
        int icon = e == null ? 0 : kind(e);
        if (e != null && e.hidLive) return true;
        for (Map.Entry<Integer, BluetoothProfile> p : profiles.entrySet()) try {
            if (profileFor(p.getKey(), icon) && p.getValue().getConnectionState(d) == BluetoothProfile.STATE_CONNECTED) return true;
        } catch (RuntimeException ignored) {}
        // ACL возникает ещё до сопряжения и не подтверждает готовность аудио/HID.
        return icon != Icons.BT_HEADPHONES && icon != Icons.BT_SPEAKER && (input(d, e) != null
                || icon == Icons.BT_REMOTE && Boolean.TRUE.equals(read(d, "isConnected")));
    }
    static String statusText(String status, int battery) { return status + (battery >= 0 && battery <= 100 ? " · " + battery + " %" : ""); }
    private String status(Entry e, boolean on) {
        Object battery = read(e.device, "getBatteryLevel");
        if (battery instanceof Integer && (Integer) battery >= 0 && (Integer) battery <= 100) e.battery = (Integer) battery;
        int bond = e.device.getBondState();
        return statusText(L.t(e.pending == 3 ? "Удаление…" : bond == BluetoothDevice.BOND_BONDING ? "Сопряжение…"
                : on ? "Подключено" : e.pending == 1 ? "Подключение…" : bond == BluetoothDevice.BOND_BONDED ? "Сопряжено" : "Доступно"), e.battery);
    }
    private void render() {
        if (closed) return;
        String message = bt == null ? "Bluetooth недоступен" : !connectAllowed() ? "Разрешить доступ к Bluetooth" : !enabled() ? "Bluetooth выключен" : null;
        List<String> names = new ArrayList<>(), keys = new ArrayList<>();
        List<Integer> icons = new ArrayList<>();
        String notice = null;
        shown = new ArrayList<>();
        if (message != null) { names.add(L.t(message)); icons.add(Icons.BLUETOOTH); keys.add("@action"); }
        else {
            try {
                for (BluetoothDevice d : bt.getBondedDevices()) bonded(d);
                for (BluetoothProfile p : profiles.values()) try { for (BluetoothDevice d : p.getConnectedDevices()) remember(d); } catch (RuntimeException ignored) {}
                for (int id : InputDevice.getDeviceIds()) {
                    InputDevice in = InputDevice.getDevice(id);
                    Object address = in == null || in.isVirtual() ? null : read(in, "getBluetoothAddress");
                    if (address instanceof String && BluetoothAdapter.checkBluetoothAddress((String) address)) remember(bt.getRemoteDevice((String) address));
                }
                for (Entry e : devices.values()) {
                    try {
                    int icon = e.kind = kind(e);
                    if (icon == 0) continue;
                    shown.add(e);
                    names.add(name(e) + " · " + status(e, connected(e.device)));
                    icons.add(icon); keys.add(e.device.getAddress());
                    } catch (RuntimeException ignored) {} // один неполный OEM-объект не должен скрывать остальные
                }
                if (shown.isEmpty()) notice = L.t(scanning ? "Поиск устройств…" : "Сопряжённых устройств нет");
            } catch (RuntimeException e) {
                shown.clear(); names.clear(); icons.clear(); keys.clear(); notice = L.t("Bluetooth недоступен");
            }
            names.add(L.t(scanning ? "Остановить поиск" : "Найти устройства")); icons.add(Icons.SEARCH); keys.add("@search");
        }
        int[] kinds = new int[icons.size()]; for (int i = 0; i < kinds.length; i++) kinds[i] = icons.get(i);
        dialog.setMenuMessage(notice);
        dialog.updateMenuIcons(names.toArray(new String[0]), kinds, keys.toArray(new String[0]), i -> {
            if (!connectAllowed() && bt != null) a.requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"}, 85);
            else if (!enabled()) toast(bt == null ? "Bluetooth недоступен" : "Включите Bluetooth в настройках устройства");
            else if (i == shown.size()) { if (scanning) stopSearch(); else search(); }
            else if (i < shown.size()) select(shown.get(i));
        });
        scheduleNames();
    }
    private boolean needsNames() {
        for (Entry e : devices.values()) if (e.kind != 0 && e.resolvedName == null) return true;
        return false;
    }
    private void scheduleNames() {
        if (closed || paused) return;
        if (!scanning && !needsNames() && !pending()) { h.removeCallbacks(poll); pollPending = false; }
        else if (!pollPending) { pollPending = true; h.postDelayed(poll, 1000); }
    }
    private void requestDetails() {
        int budget = 3;
        long now = SystemClock.elapsedRealtime();
        for (Entry e : devices.values()) try {
            BluetoothDevice d = e.device;
            int k = kind(e);
            BluetoothClass c = d.getBluetoothClass();
            boolean unknown = e.appearance == 0 && (c == null || c.getDeviceClass() == 0);
            if ((k != 0 && e.resolvedName == null || unknown && d.getUuids() == null)
                    && d.getType() != BluetoothDevice.DEVICE_TYPE_LE && e.requests < 2 && now >= e.nextRequest) {
                e.requests++; e.nextRequest = now + 6000;
                d.fetchUuidsWithSdp();
                if (--budget == 0) break;
            }
        } catch (RuntimeException ignored) {}
    }
    void searchResult() { if (allowed(scanPermission())) search(); else toast("Нет разрешения на поиск устройств"); }
    void search() {
        if (closed || !enabled()) return;
        if (!allowed(scanPermission())) {
            if (Build.VERSION.SDK_INT >= 31) a.requestPermissions(new String[]{scanPermission()}, 86);
            else present(GlassDialog.info(a, L.t("Найти устройства"), L.t("На Android 7–11 поиск Bluetooth требует разрешения «Местоположение». Город погоды остаётся выбранным вручную."), new String[]{L.t("Продолжить"), L.t("Отмена")}, i -> { if (i == 0) a.requestPermissions(new String[]{scanPermission()}, 86); }));
            return;
        }
        boolean classic = false;
        try {
            classic = bt.startDiscovery(); le = bt.getBluetoothLeScanner();
            if (le != null) le.startScan(scan);
            scanning = classic || le != null;
        } catch (RuntimeException e) { scanning = classic; le = null; }
        if (scanning) {
            for (Entry e : devices.values()) { e.requests = 0; e.nextRequest = 0; }
            h.removeCallbacks(endSearch); h.postDelayed(endSearch, 20000);
        } else toast("Не удалось начать поиск. Проверьте Bluetooth и разрешения");
        render();
    }
    void stopSearch() {
        h.removeCallbacks(endSearch); h.removeCallbacks(inquire);
        if (scanning) {
            try { bt.cancelDiscovery(); } catch (RuntimeException ignored) {}
            try { if (le != null) le.stopScan(scan); } catch (RuntimeException ignored) {}
        }
        le = null; scanning = false;
        if (!closed) refresh();
    }
    void pause() { paused = true; stopSearch(); h.removeCallbacks(poll); pollPending = false; }
    void resume() { paused = false; refresh(); scheduleNames(); }
    boolean isShowing() { return dialog != null && dialog.isShowing(); }
    boolean back() {
        if (!isShowing()) return false;
        if (children.isEmpty()) dialog.dismiss(); else children.get(children.size() - 1).dismiss();
        return true;
    }
    private boolean pending() { for (Entry e : devices.values()) if (e.pending != 0) return true; return false; }
    private void checkCommands() {
        long now = SystemClock.elapsedRealtime();
        for (Entry e : new ArrayList<>(devices.values())) {
            if (e.pending == 0) continue;
            if (e.pending == 3 && e.device.getBondState() == BluetoothDevice.BOND_NONE) { forget(e.device.getAddress()); refresh(); continue; }
            boolean on = connected(e.device);
            if (e.pending == 1 && on || e.pending == 2 && !on) { e.pending = 0; refresh(); changed.run(); }
            else if (now >= e.deadline) {
                e.pending = 0; refresh();
                toast("Android не подтвердил выполнение. Проверьте устройство в системных настройках Bluetooth.");
            }
        }
    }
    private void operate(Entry e, int action) {
        if (action != 1 && kind(e) == Icons.BT_REMOTE) return;
        stopSearch();
        String method = action == 1 ? "connect" : action == 2 ? "disconnect" : "removeBond";
        int result = 0;
        if (action != 3) for (Map.Entry<Integer, BluetoothProfile> p : profiles.entrySet())
            if (profileFor(p.getKey(), kind(e))) result |= profileCommand(p.getValue(), method, e.device);
        if ((result & SENT) == 0) result |= command(e.device, method, e.device);
        if ((result & SENT) != 0) {
            e.pending = action; e.deadline = SystemClock.elapsedRealtime() + 15000;
            checkCommands(); render(); scheduleNames();
        } else present(GlassDialog.info(a, name(e), L.t((result & REJECTED) != 0
                ? "Bluetooth не принял запрос. Проверьте устройство и повторите попытку."
                : (result & DENIED) != 0 ? "Android не разрешил выполнить действие. Используйте системные настройки Bluetooth."
                : "Прошивка не предоставляет лаунчеру управление подключением Bluetooth."), new String[]{L.t("Закрыть")}, i -> {}));
    }
    private void select(Entry e) {
        stopSearch(); BluetoothDevice d = e.device;
        if (d.getBondState() == BluetoothDevice.BOND_BONDING) return;
        if (d.getBondState() != BluetoothDevice.BOND_BONDED) {
            try { e.pairing = d.createBond(); if (!e.pairing) toast("Не удалось начать сопряжение"); } catch (RuntimeException ex) { toast("Не удалось начать сопряжение"); }
            refresh(); return;
        }
        present(actions(e, connected(d)));
    }
    private GlassDialog actions(Entry e, boolean on) {
        boolean remote = kind(e) == Icons.BT_REMOTE;
        String[] options = remote && on ? new String[]{L.t("Переименовать"), L.t("Закрыть")}
                : remote ? new String[]{L.t("Переименовать"), L.t("Подключить"), L.t("Отмена")}
                : new String[]{L.t(on ? "Отключить" : "Подключить"), L.t("Переименовать"), L.t("Забыть устройство"), L.t("Отмена")};
        return GlassDialog.menu(a, name(e), options, i -> {
            int action = !remote && i < 2 ? 1 - i : i;
            if (action == 0) rename(e.device.getAddress(), systemName(e));
            else if (action == 1 && !(remote && on)) {
                if (on && kind(e) == Icons.BT_REMOTE) return;
                operate(e, on ? 2 : 1);
            } else if (action == 2 && !remote && kind(e) != Icons.BT_REMOTE) present(GlassDialog.menu(a, L.t("Забыть устройство") + ": " + name(e), new String[]{L.t("Забыть устройство"), L.t("Отмена")}, 1, j -> {
                if (j == 0 && kind(e) != Icons.BT_REMOTE) operate(e, 3);
            }));
        });
    }
    private void rename(String address, String systemName) {
        String key = "label:" + address;
        present(GlassDialog.input(a, L.t("Переименовать"), systemName, prefs.getString(key, systemName), text -> {
            String n = text.trim();
            if (n.isEmpty()) prefs.edit().remove(key).apply(); else prefs.edit().putString(key, n).apply();
            refresh();
        }));
    }
    static final int SENT = 1, DENIED = 2, UNAVAILABLE = 4, REJECTED = 8;

    static int profileCommand(Object target, String method, BluetoothDevice device) {
        int result = command(target, method, device);
        if ("connect".equals(method) && (result & (SENT | DENIED)) == 0) try {
            // Some OEM profiles reject connect while their connection policy is disabled.
            // This is still permission-checked by Android; no private permission is bypassed.
            if (Boolean.TRUE.equals(target.getClass().getMethod("setConnectionPolicy", BluetoothDevice.class, int.class).invoke(target, device, 100))) return SENT;
        } catch (Exception ignored) {}
        return result;
    }

    static int command(Object target, String method, BluetoothDevice device) {
        try {
            Object result = target instanceof BluetoothDevice ? target.getClass().getMethod(method).invoke(target)
                    : target.getClass().getMethod(method, BluetoothDevice.class).invoke(target, device);
            return Boolean.TRUE.equals(result) || result instanceof Integer && (Integer) result == 0 ? SENT : REJECTED;
        } catch (Exception ex) {
            Throwable cause = ex instanceof java.lang.reflect.InvocationTargetException ? ex.getCause() : ex;
            android.util.Log.w("SimpleTV.Bluetooth", method + ": " + cause);
            return cause instanceof SecurityException ? DENIED : cause instanceof ReflectiveOperationException ? UNAVAILABLE : REJECTED;
        }
    }
    static int deviceIcon(int c) {
        int major = c & 0x1F00, minor = c & 0xFC;
        if (major == 0x0400) {
            if (minor == 0x14 || minor == 0x1C || minor == 0x28) return Icons.BT_SPEAKER;
            if (minor == 0x04 || minor == 0x08 || minor == 0x18) return Icons.BT_HEADPHONES;
        }
        if (major == 0x0500) {
            if (BluetoothStatus.gameClass(c)) return Icons.BT_GAMEPAD;
            if ((c & 0x40) != 0) return Icons.BT_KEYBOARD;
            if ((c & 0x80) != 0) return Icons.BT_MOUSE;
            if (minor == 0x0C) return Icons.BT_REMOTE;
        }
        return 0;
    }
    static int appearance(byte[] ad) {
        if (ad != null) for (int i = 0; i < ad.length;) {
            int length = ad[i] & 255;
            if (length == 0 || i + length >= ad.length) break;
            if (length >= 3 && (ad[i+1] & 255) == 0x19) return (ad[i+2] & 255) | (ad[i+3] & 255) << 8;
            i += length + 1;
        }
        return 0;
    }
    static int appearanceIcon(int n) {
        if (n >= 0x0940 && n <= 0x0944) return Icons.BT_HEADPHONES;
        if (n >= 0x0840 && n <= 0x0845) return Icons.BT_SPEAKER;
        switch (n) {
            case 0x0180: case 0x03CA: return Icons.BT_REMOTE;
            case 0x03C1: return Icons.BT_KEYBOARD;
            case 0x03C2: return Icons.BT_MOUSE;
            case 0x03C3: case 0x03C4: return Icons.BT_GAMEPAD;
            default: return 0;
        }
    }
    static int supportedKind(int c, int appearance, ParcelUuid[] services) {
        // Пульт может объявлять HID-класс клавиатуры; явный тип пульта важнее.
        if ((c == 0 || (c & 0x1F00) == 0x0500) && appearanceIcon(appearance) == Icons.BT_REMOTE) return Icons.BT_REMOTE;
        int icon = deviceIcon(c);
        if (icon != 0) return icon;
        if (c != 0 && c != 0x0400 && c != 0x0500) return 0;
        icon = appearanceIcon(appearance);
        if (icon != 0) return icon;
        if (appearance != 0) return 0;
        if (services != null) for (ParcelUuid service : services) {
            UUID u = service.getUuid();
            if (u.getLeastSignificantBits() != 0x800000805F9B34FBL || (u.getMostSignificantBits() & 0xFFFFFFFFL) != 0x1000) continue;
            int id = (int) (u.getMostSignificantBits() >>> 32);
            if (id == 0x110B || id == 0x1108 || id == 0x111E) return Icons.BT_HEADPHONES;
        }
        return 0;
    }
    private int kind(Entry e) {
        BluetoothDevice d = e.device;
        BluetoothClass clazz = d.getBluetoothClass();
        int c = clazz == null ? 0 : clazz.getDeviceClass();
        if (d.getBondState() == BluetoothDevice.BOND_BONDED && ((c & 0x1F00) == 0x0500 || (c & 0x1F00) == 0x1F00 || c == 0)) {
            if (remoteName(systemName(e))) return Icons.BT_REMOTE;
            InputDevice input = input(d, e);
            if (input != null) {
                if (input.supportsSource(InputDevice.SOURCE_GAMEPAD) || input.supportsSource(InputDevice.SOURCE_JOYSTICK)) return Icons.BT_GAMEPAD;
                if (input.supportsSource(InputDevice.SOURCE_DPAD) && input.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC) return Icons.BT_REMOTE;
                if (input.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) return Icons.BT_KEYBOARD;
                if (input.supportsSource(InputDevice.SOURCE_MOUSE)) return Icons.BT_MOUSE;
            }
        }
        int icon = supportedKind(c, e.appearance, d.getUuids());
        return icon != 0 ? icon : supportedKind(c, e.appearance, e.services);
    }
    static boolean remoteName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith("rc-") || n.startsWith("rt-") || n.endsWith(" rc") || n.contains("remote") || n.contains("пульт");
    }
    private InputDevice input(BluetoothDevice d, Entry e) {
        String alias = e == null ? d.getName() : systemName(e), raw = d.getName();
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice in = InputDevice.getDevice(id);
            if (in == null || in.isVirtual()) continue;
            Object address = read(in, "getBluetoothAddress");
            if (d.getAddress().equals(address) || in.getName().equalsIgnoreCase(alias) || raw != null && in.getName().equalsIgnoreCase(raw)) return in;
        }
        return null;
    }
    void close() {
        if (closed) return;
        closed = true; stopSearch(); h.removeCallbacksAndMessages(null);
        if (registered) { try { a.unregisterReceiver(receiver); } catch (RuntimeException ignored) {} registered = false; }
        ((InputManager) a.getSystemService(Context.INPUT_SERVICE)).unregisterInputDeviceListener(inputs);
        Map<Integer, BluetoothProfile> closing = new HashMap<>(profiles);
        profiles.clear();
        for (Map.Entry<Integer, BluetoothProfile> p : closing.entrySet()) try { bt.closeProfileProxy(p.getKey(), p.getValue()); } catch (RuntimeException ignored) {}
        devices.clear(); shown.clear();
        List<GlassDialog> stack = new ArrayList<>(children); Collections.reverse(stack);
        for (GlassDialog child : stack) child.dismiss();
        children.clear();
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
    }
}
