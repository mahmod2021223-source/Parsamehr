package com.hokm.nearby;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.location.LocationManagerCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * پلاگین Capacitor برای بازی حکم (نام در جاوااسکریپت: NearbyHokm)
 *
 * متدها:  askPermissions, startHost({name}), startJoin(), connectToHost({endpointId,name}),
 *         sendData({endpointId,data}), stopAll(), disconnect({endpointId})
 * رویدادها: hostFound{endpointId,name}, hostLost{endpointId},
 *           connectionResult{endpointId,connected,name,status},
 *           dataReceived{endpointId,data}, disconnected{endpointId}
 *
 * هر پیام بازی یک رشتهٔ JSON کامل است. برای پیام‌های بزرگ‌تر از سقف Nearby (۳۲ کیلوبایت)
 * پیام به تکه‌های ۳۰ کیلوبایتی تقسیم می‌شود و در مقصد خودکار دوباره چسبانده می‌شود.
 * بایت اول هر تکه: 'M' = ادامه دارد، 'L' = تکهٔ آخر.
 */
@CapacitorPlugin(
    name = "NearbyHokm",
    permissions = {
        @Permission(alias = "hokmLocation", strings = { Manifest.permission.ACCESS_FINE_LOCATION }),
        @Permission(alias = "hokmBluetooth", strings = {
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT
        }),
        @Permission(alias = "hokmWifi", strings = { Manifest.permission.NEARBY_WIFI_DEVICES })
    }
)
public class NearbyHokmPlugin extends Plugin {

    private static final String SERVICE_ID = "com.hokm.nearby.v1";
    private static final Strategy STRATEGY = Strategy.P2P_STAR;
    private static final int CHUNK = 30000;

    private final Set<String> connected = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Map<String, String> names = new ConcurrentHashMap<>();
    private final Map<String, ByteArrayOutputStream> partial = new ConcurrentHashMap<>();
    private volatile boolean advertising = false;
    private volatile boolean discovering = false;

    private ConnectionsClient client() {
        return Nearby.getConnectionsClient(getContext());
    }

    private void emit(String event, JSObject data) {
        notifyListeners(event, data);
    }

    private void rejectWith(PluginCall call, Exception e) {
        int code = (e instanceof ApiException) ? ((ApiException) e).getStatusCode() : -1;
        String msg = code >= 0
            ? "Nearby " + code + " " + ConnectionsStatusCodes.getStatusCodeString(code)
            : String.valueOf(e.getMessage());
        call.reject(msg, String.valueOf(code));
    }

    private static int statusOf(Exception e) {
        return (e instanceof ApiException) ? ((ApiException) e).getStatusCode() : -1;
    }

    /* ---------------- مجوزها ---------------- */

    private String[] neededPermissions() {
        List<String> p = new ArrayList<>();
        p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            p.add(Manifest.permission.BLUETOOTH_SCAN);
            p.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            p.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            p.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        }
        return p.toArray(new String[0]);
    }

    private String[] neededAliases() {
        List<String> a = new ArrayList<>();
        a.add("hokmLocation");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) a.add("hokmBluetooth");
        if (Build.VERSION.SDK_INT >= 33) a.add("hokmWifi");
        return a.toArray(new String[0]);
    }

    private List<String> missingPermissions() {
        List<String> miss = new ArrayList<>();
        for (String p : neededPermissions()) {
            if (ContextCompat.checkSelfPermission(getContext(), p) != PackageManager.PERMISSION_GRANTED) {
                miss.add(p);
            }
        }
        return miss;
    }

    private boolean hasAllPermissions() {
        return missingPermissions().isEmpty();
    }

    private void resolvePermissions(PluginCall call) {
        List<String> miss = missingPermissions();
        JSArray missing = new JSArray();
        for (String m : miss) missing.put(m);
        boolean locationOn = true;
        try {
            LocationManager lm = (LocationManager) getContext().getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) locationOn = LocationManagerCompat.isLocationEnabled(lm);
        } catch (Exception ignored) { }
        JSObject ret = new JSObject();
        ret.put("granted", miss.isEmpty());
        ret.put("ok", miss.isEmpty());
        ret.put("allGranted", miss.isEmpty());
        ret.put("missing", missing);
        ret.put("locationEnabled", locationOn);
        call.resolve(ret);
    }

    @PluginMethod
    public void askPermissions(PluginCall call) {
        if (hasAllPermissions()) {
            resolvePermissions(call);
            return;
        }
        requestPermissionForAliases(neededAliases(), call, "permissionsCallback");
    }

    @PermissionCallback
    private void permissionsCallback(PluginCall call) {
        resolvePermissions(call);
    }

    /* ---------------- کال‌بک‌های Nearby ---------------- */

    private final PayloadCallback payloadCallback = new PayloadCallback() {
        @Override
        public void onPayloadReceived(@NonNull String endpointId, @NonNull Payload payload) {
            if (payload.getType() != Payload.Type.BYTES) return;
            byte[] b = payload.asBytes();
            if (b == null || b.length == 0) return;
            ByteArrayOutputStream buf = partial.get(endpointId);
            if (buf == null) {
                buf = new ByteArrayOutputStream();
                partial.put(endpointId, buf);
            }
            buf.write(b, 1, b.length - 1);
            if (b[0] == (byte) 'L') {
                String s = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                partial.remove(endpointId);
                JSObject o = new JSObject();
                o.put("endpointId", endpointId);
                o.put("data", s);
                emit("dataReceived", o);
            }
        }

        @Override
        public void onPayloadTransferUpdate(@NonNull String endpointId, @NonNull PayloadTransferUpdate update) {
            /* برای پیام‌های بایتی نیازی به پیگیری نیست */
        }
    };

    private final ConnectionLifecycleCallback lifecycle = new ConnectionLifecycleCallback() {
        @Override
        public void onConnectionInitiated(@NonNull final String endpointId, @NonNull ConnectionInfo info) {
            names.put(endpointId, info.getEndpointName());
            client().acceptConnection(endpointId, payloadCallback)
                .addOnFailureListener(e -> {
                    JSObject o = new JSObject();
                    o.put("endpointId", endpointId);
                    o.put("connected", false);
                    o.put("status", statusOf(e));
                    emit("connectionResult", o);
                });
        }

        @Override
        public void onConnectionResult(@NonNull String endpointId, @NonNull ConnectionResolution result) {
            int code = result.getStatus().getStatusCode();
            boolean ok = code == ConnectionsStatusCodes.STATUS_OK;
            if (ok) {
                connected.add(endpointId);
                if (discovering) {
                    discovering = false;
                    try { client().stopDiscovery(); } catch (Exception ignored) { }
                }
            } else {
                names.remove(endpointId);
            }
            JSObject o = new JSObject();
            o.put("endpointId", endpointId);
            o.put("connected", ok);
            o.put("status", code);
            String n = names.get(endpointId);
            if (n != null) o.put("name", n);
            emit("connectionResult", o);
        }

        @Override
        public void onDisconnected(@NonNull String endpointId) {
            partial.remove(endpointId);
            names.remove(endpointId);
            if (connected.remove(endpointId)) {
                JSObject o = new JSObject();
                o.put("endpointId", endpointId);
                emit("disconnected", o);
            }
        }
    };

    private final EndpointDiscoveryCallback discoveryCallback = new EndpointDiscoveryCallback() {
        @Override
        public void onEndpointFound(@NonNull String endpointId, @NonNull DiscoveredEndpointInfo info) {
            JSObject o = new JSObject();
            o.put("endpointId", endpointId);
            o.put("name", info.getEndpointName());
            emit("hostFound", o);
        }

        @Override
        public void onEndpointLost(@NonNull String endpointId) {
            JSObject o = new JSObject();
            o.put("endpointId", endpointId);
            emit("hostLost", o);
        }
    };

    /* ---------------- متدهای قابل‌فراخوانی از جاوااسکریپت ---------------- */

    /** میزبان: شروع تبلیغ (Advertising) */
    @PluginMethod
    public void startHost(final PluginCall call) {
        if (!hasAllPermissions()) {
            call.reject("permissions not granted");
            return;
        }
        String name = call.getString("name", "Hokm");
        AdvertisingOptions opts = new AdvertisingOptions.Builder().setStrategy(STRATEGY).build();
        client().startAdvertising(name, SERVICE_ID, lifecycle, opts)
            .addOnSuccessListener(v -> {
                advertising = true;
                call.resolve();
            })
            .addOnFailureListener(e -> {
                if (statusOf(e) == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING) {
                    advertising = true;
                    call.resolve();
                } else {
                    rejectWith(call, e);
                }
            });
    }

    /** مهمان: شروع جستجوی میزبان‌ها (Discovery) */
    @PluginMethod
    public void startJoin(final PluginCall call) {
        if (!hasAllPermissions()) {
            call.reject("permissions not granted");
            return;
        }
        DiscoveryOptions opts = new DiscoveryOptions.Builder().setStrategy(STRATEGY).build();
        client().startDiscovery(SERVICE_ID, discoveryCallback, opts)
            .addOnSuccessListener(v -> {
                discovering = true;
                call.resolve();
            })
            .addOnFailureListener(e -> {
                if (statusOf(e) == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING) {
                    discovering = true;
                    call.resolve();
                } else {
                    rejectWith(call, e);
                }
            });
    }

    /** مهمان: درخواست اتصال به میزبان پیداشده */
    @PluginMethod
    public void connectToHost(final PluginCall call) {
        final String id = call.getString("endpointId");
        if (id == null || id.isEmpty()) {
            call.reject("endpointId is required");
            return;
        }
        String name = call.getString("name", "Guest");
        if (connected.contains(id)) {
            JSObject o = new JSObject();
            o.put("endpointId", id);
            o.put("connected", true);
            o.put("status", ConnectionsStatusCodes.STATUS_OK);
            emit("connectionResult", o);
            call.resolve();
            return;
        }
        client().requestConnection(name, id, lifecycle)
            .addOnSuccessListener(v -> call.resolve())
            .addOnFailureListener(e -> {
                if (statusOf(e) == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
                    connected.add(id);
                    JSObject o = new JSObject();
                    o.put("endpointId", id);
                    o.put("connected", true);
                    o.put("status", ConnectionsStatusCodes.STATUS_OK);
                    emit("connectionResult", o);
                    call.resolve();
                } else {
                    rejectWith(call, e);
                }
            });
    }

    /** ارسال یک پیام JSON (رشته) به یک دستگاه؛ بدون endpointId به همهٔ متصل‌ها */
    @PluginMethod
    public void sendData(final PluginCall call) {
        final String data = call.getString("data");
        if (data == null) {
            call.reject("data is required");
            return;
        }
        String id = call.getString("endpointId");
        List<String> targets = new ArrayList<>();
        if (id != null && !id.isEmpty()) {
            if (!connected.contains(id)) {
                call.reject("endpoint not connected: " + id);
                return;
            }
            targets.add(id);
        } else {
            targets.addAll(connected);
        }
        if (targets.isEmpty()) {
            call.reject("no connected endpoints");
            return;
        }
        List<byte[]> frames = frame(data);
        List<Task<Void>> tasks = new ArrayList<>();
        try {
            for (String t : targets) {
                for (byte[] f : frames) {
                    tasks.add(client().sendPayload(t, Payload.fromBytes(f)));
                }
            }
        } catch (Exception e) {
            rejectWith(call, e);
            return;
        }
        Tasks.whenAll(tasks)
            .addOnSuccessListener(v -> call.resolve())
            .addOnFailureListener(e -> rejectWith(call, e));
    }

    /** قطع اتصال یک دستگاه مشخص (اختیاری) */
    @PluginMethod
    public void disconnect(PluginCall call) {
        String id = call.getString("endpointId");
        if (id != null && !id.isEmpty()) {
            try { client().disconnectFromEndpoint(id); } catch (Exception ignored) { }
            connected.remove(id);
            names.remove(id);
            partial.remove(id);
        }
        call.resolve();
    }

    /** توقف همه‌چیز: تبلیغ، جستجو و همهٔ اتصال‌ها */
    @PluginMethod
    public void stopAll(PluginCall call) {
        stopAllInternal();
        call.resolve();
    }

    @Override
    protected void handleOnDestroy() {
        stopAllInternal();
        super.handleOnDestroy();
    }

    private void stopAllInternal() {
        advertising = false;
        discovering = false;
        connected.clear();
        names.clear();
        partial.clear();
        try {
            ConnectionsClient c = client();
            c.stopAdvertising();
            c.stopDiscovery();
            c.stopAllEndpoints();
        } catch (Exception ignored) { }
    }

    /* ---------------- تکه‌تکه‌کردن پیام‌های بزرگ ---------------- */

    private static List<byte[]> frame(String s) {
        byte[] all = s.getBytes(StandardCharsets.UTF_8);
        List<byte[]> out = new ArrayList<>();
        int off = 0;
        do {
            int n = Math.min(CHUNK, all.length - off);
            byte[] f = new byte[n + 1];
            boolean last = off + n >= all.length;
            f[0] = (byte) (last ? 'L' : 'M');
            System.arraycopy(all, off, f, 1, n);
            out.add(f);
            off += n;
        } while (off < all.length);
        return out;
    }
}
